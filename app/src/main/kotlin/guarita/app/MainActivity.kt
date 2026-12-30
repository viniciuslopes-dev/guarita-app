package guarita.app

import android.Manifest
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.*
import android.view.PixelCopy
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.*
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.compose.LifecycleStartEffect
import guarita.core.*
import kotlinx.coroutines.*
import java.io.File
import java.io.FileOutputStream
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

internal val Night = Color(0xFF10201C); internal val Panel = Color(0xFF1B302A); internal val Lamp = Color(0xFFF2C14E); internal val Mist = Color(0xFFEAF2EE); internal val Moss = Color(0xFF9DB5AC); internal val Alarm = Color(0xFFFF8A73)

sealed interface Screen { data object Home : Screen; data class Edit(val cam: Saved?) : Screen; data class Live(val id: String) : Screen; data class Zones(val id: String) : Screen; data class Clips(val id: String, val moment: Moment? = null) : Screen }

/** Instante de um aviso: a hora e a foto que ja veio na notificacao. */
data class Moment(val at: LocalDateTime, val photo: File?)

class MainActivity : ComponentActivity() {
    private val fromAlert = mutableStateOf<Screen.Clips?>(null)
    private fun target(i: android.content.Intent) = i.getStringExtra("camera")?.let { id -> Screen.Clips(id, i.getStringExtra("quando")?.let { Moment(LocalDateTime.parse(it), i.getStringExtra("foto")?.let(::File)?.takeIf(File::exists)) }) }
    override fun onNewIntent(intent: android.content.Intent) { super.onNewIntent(intent); fromAlert.value = target(intent) }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge(); val store = Store(this)
        if (savedInstanceState == null) { fromAlert.value = target(intent); Thread { Snaps.tidy(this) }.start() }
        setContent {
            MaterialTheme(darkColorScheme(primary = Lamp, onPrimary = Night, background = Night, onBackground = Mist, surface = Night, onSurface = Mist, surfaceVariant = Panel, onSurfaceVariant = Moss, surfaceContainerHigh = Panel, secondaryContainer = Color(0xFF2E4A42), error = Alarm, outline = Moss)) {
                var cams by remember { mutableStateOf(store.load()) }
                var screen by remember { mutableStateOf<Screen>(if (cams.size == 1) Screen.Live(cams[0].id) else Screen.Home) }
                fun save(all: List<Saved>) { store.save(all); cams = all; AlertService.sync(this, all) }
                LaunchedEffect(Unit) { AlertService.sync(this@MainActivity, cams) }
                LaunchedEffect(fromAlert.value) { fromAlert.value?.let { t -> if (cams.any { it.id == t.id }) screen = t; fromAlert.value = null } }
                BackHandler(screen != Screen.Home) { screen = when (val s = screen) { is Screen.Clips -> Screen.Live(s.id); is Screen.Zones -> Screen.Live(s.id); else -> Screen.Home } }
                Surface(Modifier.fillMaxSize(), color = Night) {
                    when (val s = screen) {
                        Screen.Home -> Home(cams, { screen = Screen.Live(it.id) }, { screen = Screen.Edit(it) }, { screen = Screen.Edit(null) })
                        is Screen.Edit -> Edit(s.cam, { screen = Screen.Home }, { c -> save(cams.filter { it.id != c.id } + c); screen = Screen.Live(c.id) }, { c -> save(cams.filter { it.id != c.id }); screen = Screen.Home })
                        is Screen.Live -> cams.find { it.id == s.id }?.let { c -> key(c) { Live(c, { screen = Screen.Home }, { screen = Screen.Clips(c.id) }, { screen = Screen.Edit(c) }, { screen = Screen.Zones(c.id) }) } } ?: run { screen = Screen.Home }
                        is Screen.Zones -> cams.find { it.id == s.id }?.let { c -> AreasScreen(c) { screen = Screen.Live(c.id) } }
                        is Screen.Clips -> cams.find { it.id == s.id }?.let { c -> key(s) { ClipsScreen(c, s.moment) { screen = Screen.Live(c.id) } } }
                    }
                }
            }
        }
    }
}

// ---------- pecas ----------
@Composable internal fun Top(title: String, back: (() -> Unit)?, action: String? = null, onAction: () -> Unit = {}) = Row(Modifier.fillMaxWidth().statusBarsPadding().heightIn(min = 60.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    if (back != null) IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Voltar", tint = Lamp) } else Spacer(Modifier.width(12.dp))
    Text(title, Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
    if (action != null) TextButton(onAction) { Text(action) }
}
@Composable internal fun Chip(text: String, on: Boolean = false, enabled: Boolean = true, modifier: Modifier = Modifier, icon: ImageVector? = null, click: () -> Unit) =
    Surface(click, modifier.heightIn(min = 52.dp), enabled, RoundedCornerShape(16.dp), if (on) Lamp else Panel, if (on) Night else if (enabled) Mist else Moss) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 12.dp), Arrangement.Center, Alignment.CenterVertically) {
            if (icon != null) { Icon(icon, null, Modifier.size(20.dp)); Spacer(Modifier.width(8.dp)) }
            Text(text, fontWeight = FontWeight.Medium, maxLines = 1, fontSize = 15.sp)
        }
    }
internal fun Context.say(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
internal fun Throwable.plain() = (this as? CameraException)?.message ?: "Algo deu errado. Tente de novo"

// Miniatura ao vivo de cada camera, guardada so neste celular.
private fun thumbFile(context: Context, id: String) = File(context.filesDir, "thumb_$id.jpg")
private fun grabThumb(context: Context, id: String, view: SurfaceView, main: Handler) {
    val w = view.width; val h = view.height; if (w <= 0 || h <= 0) return
    val shot = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    runCatching {
        PixelCopy.request(view, shot, { r -> if (r == PixelCopy.SUCCESS) Thread { runCatching {
            val tw = 640; val th = (h * (tw.toFloat() / w)).toInt().coerceAtLeast(1)
            val small = Bitmap.createScaledBitmap(shot, tw, th, true)
            val tmp = File(context.filesDir, "thumb_$id.tmp")
            FileOutputStream(tmp).use { small.compress(Bitmap.CompressFormat.JPEG, 82, it) }
            tmp.renameTo(thumbFile(context, id))
        } }.start() }, main)
    }
}

@Composable private fun Home(cams: List<Saved>, open: (Saved) -> Unit, edit: (Saved) -> Unit, add: () -> Unit) = Column(Modifier.fillMaxSize()) {
    Top("Guarita", null, if (cams.isEmpty()) null else "Adicionar", add)
    if (cams.isEmpty()) Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Image(androidx.compose.ui.res.painterResource(R.drawable.torre), null, Modifier.size(180.dp))
        Text("Nenhuma c\u00e2mera ainda", fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
        Text("Tenha em m\u00e3os o n\u00famero de s\u00e9rie da c\u00e2mera, o usu\u00e1rio e a senha dela.", Modifier.padding(top = 8.dp, bottom = 24.dp), Moss, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        Button(add, Modifier.heightIn(min = 52.dp)) { Text("Adicionar c\u00e2mera") }
    } else LazyColumn(contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        items(cams, { it.id }) { c ->
            val context = LocalContext.current
            val thumbF = thumbFile(context, c.id)
            val thumb = remember(c.id, thumbF.lastModified()) { thumbF.takeIf { it.exists() }?.let { runCatching { BitmapFactory.decodeFile(it.path)?.asImageBitmap() }.getOrNull() } }
            Surface({ open(c) }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp), color = Panel) {
                Box(Modifier.fillMaxWidth().aspectRatio(16f / 9)) {
                    if (thumb != null) Image(thumb, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    else Box(Modifier.fillMaxSize(), Alignment.Center) { Image(androidx.compose.ui.res.painterResource(R.drawable.torre), null, Modifier.size(72.dp), alpha = .3f) }
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(Color.Transparent, Night.copy(alpha = .9f)))))
                    Column(Modifier.align(Alignment.BottomStart).padding(16.dp)) {
                        Text(c.name, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = Mist)
                        Row(Modifier.padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(if (c.alerts) Lamp else Moss))
                            Spacer(Modifier.width(6.dp)); Text(if (c.alerts) "Avisos ligados" else "Toque para ver ao vivo", color = Moss, fontSize = 13.sp)
                        }
                    }
                    Surface({ edit(c) }, Modifier.align(Alignment.TopEnd).padding(10.dp), shape = CircleShape, color = Night.copy(alpha = .5f)) {
                        Box(Modifier.padding(horizontal = 14.dp, vertical = 7.dp)) { Text("Ajustar", color = Mist, fontSize = 13.sp) }
                    }
                }
            }
        }
    }
}

@Composable private fun Edit(cam: Saved?, back: () -> Unit, save: (Saved) -> Unit, delete: (Saved) -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    var c by remember { mutableStateOf(cam ?: Saved()) }; var show by remember { mutableStateOf(false) }; var searching by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<List<Found>?>(null) }; var confirm by remember { mutableStateOf(false) }; var setPass by remember { mutableStateOf(false) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> c = c.copy(alerts = ok); if (!ok) context.say("Sem a permiss\u00e3o de notifica\u00e7\u00f5es n\u00e3o consigo avisar") }
    val serialOk = c.serial.isEmpty() || Regex("[A-Za-z0-9]{8,64}").matches(c.serial); val ready = (c.serial.isNotEmpty() || c.host.isNotEmpty()) && serialOk && c.user.isNotBlank()
    Column(Modifier.fillMaxSize().imePadding()) {
        Top(if (cam == null) "Nova c\u00e2mera" else "Ajustar c\u00e2mera", back)
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 20.dp), Arrangement.spacedBy(14.dp)) {
            OutlinedTextField(c.name, { c = c.copy(name = it) }, Modifier.fillMaxWidth(), label = { Text("Nome") }, placeholder = { Text("Port\u00e3o, quintal\u2026") }, singleLine = true)
            OutlinedTextField(c.serial, { c = c.copy(serial = it.trim()) }, Modifier.fillMaxWidth(), label = { Text("N\u00famero de s\u00e9rie (ID)") }, isError = !serialOk, singleLine = true, supportingText = { Text("Est\u00e1 na etiqueta da c\u00e2mera ou nas informa\u00e7\u00f5es do dispositivo. Necess\u00e1rio para ver de fora de casa.") }, keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii))
            OutlinedTextField(c.user, { c = c.copy(user = it.trim()) }, Modifier.fillMaxWidth(), label = { Text("Usu\u00e1rio da c\u00e2mera") }, singleLine = true, keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii))
            OutlinedTextField(c.password, { c = c.copy(password = it) }, Modifier.fillMaxWidth(), label = { Text("Senha da c\u00e2mera") }, singleLine = true, visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password), trailingIcon = { TextButton({ show = !show }) { Text(if (show) "Ocultar" else "Mostrar") } }, supportingText = { Text("\u00c9 a senha do aparelho, n\u00e3o a da sua conta. Fica cifrada s\u00f3 neste celular.") })
            OutlinedTextField(c.host, { c = c.copy(host = it.trim()) }, Modifier.fillMaxWidth(), label = { Text("Endere\u00e7o na rede (opcional)") }, placeholder = { Text("192.168.0.20") }, singleLine = true, keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Uri))
            Chip(if (searching) "Procurando\u2026" else "Procurar c\u00e2meras neste Wi-Fi", enabled = !searching) { searching = true; scope.launch { found = withContext(Dispatchers.IO) { Connect.search(context) }; searching = false } }
            found?.let { list -> if (list.isEmpty()) Text("Nenhuma c\u00e2mera respondeu neste Wi-Fi.", color = Moss); list.forEach { f -> Chip("${f.name}  \u00b7  ${f.host}") { c = c.copy(serial = f.serial.ifEmpty { c.serial }, host = f.host, name = c.name.ifEmpty { f.name }) } } }
            Toggle("Inverter esquerda e direita", "Se a c\u00e2mera girar para o lado errado", c.flipped) { c = c.copy(flipped = it) }
            Toggle("Avisar quando aparecer pessoa", "Cachorros n\u00e3o geram aviso. Mant\u00e9m uma conex\u00e3o aberta; gasta mais bateria e dados", c.alerts) { on ->
                if (on && Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) ask.launch(Manifest.permission.POST_NOTIFICATIONS) else c = c.copy(alerts = on) }
            if (c.alerts) {
                val power = remember { context.getSystemService(android.os.PowerManager::class.java) }; var free by remember { mutableStateOf(power.isIgnoringBatteryOptimizations(context.packageName)) }
                val release = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { free = power.isIgnoringBatteryOptimizations(context.packageName) }
                if (!free) {
                    Text("A economia de bateria do celular pode parar os avisos com a tela apagada.", color = Moss, fontSize = 13.sp)
                    Chip("Permitir em segundo plano", modifier = Modifier.fillMaxWidth()) { runCatching { release.launch(android.content.Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, android.net.Uri.parse("package:${context.packageName}"))) } }
                }
                if (cam?.alerts == true) Chip("Testar aviso", modifier = Modifier.fillMaxWidth()) { AlertService.rehearse(context, cam.id); context.say("Procurando a \u00faltima pessoa de hoje") }
                if (cam != null && Light.available(context)) LightSettings(cam.id)
                if (cam?.alerts == true) CloudSettings(cam)
            }
            if (c.serial.isNotEmpty() || c.host.isNotEmpty()) Chip("Definir senha na c\u00e2mera", modifier = Modifier.fillMaxWidth()) { setPass = true }
            if (cam != null) TextButton({ confirm = true }) { Text("Remover do app", color = Alarm) }
        }
        Button({ save(c.copy(name = c.name.trim().ifEmpty { "C\u00e2mera" })) }, Modifier.fillMaxWidth().navigationBarsPadding().padding(20.dp).heightIn(min = 52.dp), ready) { Text("Salvar e conectar") }
    }
    if (setPass) {
        var p1 by remember { mutableStateOf("") }; var p2 by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }; var passo by remember { mutableStateOf<String?>(null) }
        val ok = p1.length >= 4 && p1 == p2
        AlertDialog({ if (!busy) setPass = false },
            confirmButton = { TextButton(enabled = ok && !busy, onClick = {
                busy = true; passo = "Conectando"
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { Connect.defineNewPassword(context, c, p1) { st -> scope.launch { passo = st } } } }
                    busy = false
                    if (r.isSuccess) { c = c.copy(password = p1); setPass = false; context.say("Senha definida na c\u00e2mera e guardada. Toque em Salvar e conectar.") }
                    else { passo = null; context.say(r.exceptionOrNull()!!.plain()) }
                }
            }) { Text(if (busy) (passo ?: "Trocando\u2026") else "Trocar") } },
            dismissButton = { TextButton({ if (!busy) setPass = false }) { Text("Cancelar") } },
            title = { Text("Definir senha na c\u00e2mera") },
            text = { Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Fa\u00e7a isto na mesma rede Wi-Fi da c\u00e2mera. O app vai trocar a senha e conferir antes de guardar. Pode ser que o iCSee passe a pedir esta senha tamb\u00e9m.", color = Moss, fontSize = 13.sp)
                OutlinedTextField(p1, { p1 = it }, Modifier.fillMaxWidth(), label = { Text("Nova senha") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password), enabled = !busy)
                OutlinedTextField(p2, { p2 = it }, Modifier.fillMaxWidth(), label = { Text("Repita a senha") }, singleLine = true, visualTransformation = PasswordVisualTransformation(), isError = p2.isNotEmpty() && p1 != p2, keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboardType = KeyboardType.Password), enabled = !busy)
                if (p1.isNotEmpty() && p1.length < 4) Text("Use ao menos 4 caracteres.", color = Alarm, fontSize = 12.sp)
            } })
    }
    if (confirm) AlertDialog({ confirm = false }, { TextButton({ delete(cam!!) }) { Text("Remover", color = Alarm) } }, dismissButton = { TextButton({ confirm = false }) { Text("Cancelar") } }, title = { Text("Remover ${cam!!.name}?") }, text = { Text("S\u00f3 sai deste app. A c\u00e2mera e as grava\u00e7\u00f5es continuam como est\u00e3o.") })
}
@Composable internal fun Toggle(title: String, note: String, on: Boolean, set: (Boolean) -> Unit) = Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { set(!on) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
    Column(Modifier.weight(1f)) { Text(title); Text(note, color = Moss, fontSize = 13.sp) }; Switch(on, set)
}

/** Escolha da cena do NovaDigital que acende a luz. */
@Composable private fun LightSettings(cam: String) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    var on by remember { mutableStateOf(Light.isOn(context, cam)) }; var scene by remember { mutableStateOf(Light.scene(context)) }
    var busy by remember { mutableStateOf(false) }; var options by remember { mutableStateOf<List<String>?>(null) }; var asked by remember { mutableIntStateOf(0) }
    fun list() { busy = true; scope.launch { options = withContext(Dispatchers.IO) { Light.scenes(context) }; busy = false } }
    val allow = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r -> if (r.resultCode == android.app.Activity.RESULT_OK) { Light.keep(context, asked); list() } else Light.discard(context, asked) }
    fun pick() {
        if (Light.widget(context) != null) { list(); return }
        asked = Light.reserve(context)
        if (Light.bind(context, asked)) { Light.keep(context, asked); list() }
        else allow.launch(android.content.Intent(android.appwidget.AppWidgetManager.ACTION_APPWIDGET_BIND).putExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_ID, asked).putExtra(android.appwidget.AppWidgetManager.EXTRA_APPWIDGET_PROVIDER, Light.provider))
    }
    Toggle("Acender a luz \u00e0 noite", "Quando aparecer pessoa no escuro, executa uma cena do NovaDigital", on) { v -> if (v && scene == null) pick() else { on = v; Light.set(context, cam, v) } }
    if (busy) Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Text("Falando com o NovaDigital", color = Moss, fontSize = 13.sp) }
    scene?.let { s ->
        Light.lastNote(context)?.let { Text(it, color = Moss, fontSize = 13.sp) }
        Chip("Cena: $s", enabled = !busy, modifier = Modifier.fillMaxWidth()) { pick() }
        Chip("Testar luz", icon = Icons.Rounded.Lightbulb, enabled = !busy, modifier = Modifier.fillMaxWidth()) { busy = true; scope.launch { val ok = withContext(Dispatchers.IO) { Light.turnOn(context) }; busy = false; context.say(if (ok) "Comando enviado. A luz acendeu?" else "A cena \"$s\" n\u00e3o apareceu no NovaDigital. Escolha de novo.") } }
    }
    options?.let { all -> AlertDialog({ options = null }, confirmButton = { TextButton({ options = null }) { Text("Fechar") } }, title = { Text("Qual cena acende a luz?") }, text = {
        Column(Modifier.verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            if (all.isEmpty()) Text("N\u00e3o encontrei cenas. No NovaDigital, crie uma cena \"Tocar para executar\" que ligue a l\u00e2mpada e volte aqui.", color = Moss)
            all.forEach { n -> Surface({ Light.choose(context, n); scene = n; on = true; Light.set(context, cam, true); options = null }, Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = RoundedCornerShape(12.dp), color = Night, contentColor = Mist) { Box(Modifier.padding(14.dp), Alignment.CenterStart) { Text(n) } } }
        } }) }
}

/** Area de video, com pinca para aproximar. */
@Composable internal fun Picture(out: Painter, ratio: Float, modifier: Modifier, onView: (SurfaceView) -> Unit = {}, tap: () -> Unit = {}) {
    var zoom by remember { mutableFloatStateOf(1f) }; var pan by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Box(modifier.background(Color.Black).clipToBounds().pointerInput(Unit) { detectTransformGestures { _, p, z, _ -> zoom = (zoom * z).coerceIn(1f, 5f); val mx = size.width * (zoom - 1) / 2; val my = size.height * (zoom - 1) / 2; pan = androidx.compose.ui.geometry.Offset((pan.x + p.x).coerceIn(-mx, mx), (pan.y + p.y).coerceIn(-my, my)) } }
        .pointerInput(Unit) { detectTapGestures(onDoubleTap = { zoom = if (zoom > 1f) 1f else 2.5f; pan = androidx.compose.ui.geometry.Offset.Zero }, onTap = { tap() }) }, Alignment.Center) {
        AndroidView({ ctx -> SurfaceView(ctx).also { v -> onView(v); v.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(h: SurfaceHolder) = out.attach(h.surface); override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, hh: Int) {}; override fun surfaceDestroyed(h: SurfaceHolder) = out.attach(null) }) } },
            Modifier.aspectRatio(ratio).graphicsLayer { scaleX = zoom; scaleY = zoom; translationX = pan.x; translationY = pan.y })
    }
}

@Composable private fun Live(cam: Saved, back: () -> Unit, clips: () -> Unit, edit: () -> Unit, areas: () -> Unit) {
    val context = LocalContext.current; val activity = context as ComponentActivity; val scope = rememberCoroutineScope(); val main = remember { Handler(Looper.getMainLooper()) }
    var status by remember { mutableStateOf<String?>("Conectando") }; var error by remember { mutableStateOf<CameraException?>(null) }; var link by remember { mutableStateOf<Camera?>(null) }
    var high by remember { mutableStateOf(false) }; var sound by remember { mutableStateOf(false) }; var talking by remember { mutableStateOf(false) }; var full by remember { mutableStateOf(false) }
    var ratio by remember { mutableFloatStateOf(16f / 9) }; var attempt by remember { mutableIntStateOf(0) }; var view by remember { mutableStateOf<SurfaceView?>(null) }; var places by remember { mutableStateOf(false) }
    val out = remember { VideoOut({ w, h -> main.post { if (w > 0 && h > 0) ratio = w.toFloat() / h } }, { main.post { status = null } }) }; val speaker = remember { Speaker() }
    DisposableEffect(Unit) { activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); speaker.close(); Thread { out.close() }.start() } }
    LifecycleStartEffect(cam, attempt) {
        val job = scope.launch(Dispatchers.IO) {
            var wait = 2000L
            while (isActive) {
                var c: Camera? = null
                try {
                    withContext(Dispatchers.Main) { error = null; status = "Conectando" }
                    c = Connect.open(context, cam) { s -> main.post { status = s } }
                    val down = CompletableDeferred<CameraException>()
                    c.onLost = { down.complete(it) }
                    c.onSample = { if (it is VideoSample) out.show(it) else if (it is AudioSample && !talking) speaker.play(it) }
                    out.reset(); c.startLive(high)
                    withContext(Dispatchers.Main) { link = c; status = "Aguardando imagem" }
                    wait = 2000L; down.await()
                } catch (e: CancellationException) { throw e } catch (e: Exception) {
                    val why = e as? CameraException ?: CameraException(Failure.LOST, e.plain())
                    // Nao insiste em senha errada: a camera bloquearia a conta.
                    if (why.failure in listOf(Failure.WRONG_LOGIN, Failure.LOCKED, Failure.REJECTED)) { main.post { error = why }; return@launch }
                    main.post { status = "${why.message}. Tentando de novo" }
                } finally { withContext(NonCancellable) { c?.close() }; main.post { if (link === c) link = null; talking = false } }
                delay(wait); wait = minOf(wait * 2, 30_000L)
            }
        }
        onStopOrDispose { job.cancel(); link?.let { l -> Thread { l.close() }.start() }; link = null; talking = false }
    }
    LaunchedEffect(sound) { speaker.on = sound }
    LaunchedEffect(status, view) { if (status == null) while (isActive) { delay(1500); view?.let { grabThumb(context, cam.id, it, main) }; delay(20_000) } }
    DisposableEffect(full) {
        val bars = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        if (full) { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE; bars.systemBarsBehavior = androidx.core.view.WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE; bars.hide(WindowInsetsCompat.Type.systemBars()) }
        onDispose { activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED; bars.show(WindowInsetsCompat.Type.systemBars()) }
    }
    BackHandler(full) { full = false }
    fun act(block: (Camera) -> Unit) { val l = link ?: return; scope.launch(Dispatchers.IO) { try { block(l) } catch (e: Exception) { main.post { context.say(e.plain()) } } } }
    var moved by remember { mutableLongStateOf(0) }; fun steer(block: (Camera) -> Unit) { moved = System.currentTimeMillis(); Keeper.park(context, cam.id, true); act(block) }
    androidx.lifecycle.compose.LifecycleStartEffect(Unit) { Keeper.watching++; onStopOrDispose { Keeper.watching-- } }
    val talk = remember(cam) { Talk(context.applicationContext, cam) }; var speaking by remember { mutableStateOf(false) }
    DisposableEffect(talk) { onDispose { talk.close() } }
    LaunchedEffect(talk, status == null) { if (status == null && ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) talk.prepare() }
    DisposableEffect(talking) {
        val stop = java.util.concurrent.atomic.AtomicBoolean()
        if (talking) talk.speak(stop, { main.post { if (!stop.get()) speaking = true } }, { why -> main.post { talking = false; context.say(why) } })
        onDispose { stop.set(true); speaking = false }
    }
    val askMic = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { if (!it) context.say("Sem o microfone n\u00e3o d\u00e1 para falar") else context.say("Pronto. Segure o bot\u00e3o para falar") }
    fun photo() { val v = view ?: return; if (status != null) return; val b = Bitmap.createBitmap(v.width, v.height, Bitmap.Config.ARGB_8888)
        PixelCopy.request(v, b, { r -> scope.launch { val ok = r == PixelCopy.SUCCESS && withContext(Dispatchers.IO) { runCatching { Gallery.photo(context, "${cam.name} ${LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm-ss"))}", b) }.isSuccess }; context.say(if (ok) "Foto salva na galeria" else "N\u00e3o consegui salvar a foto") } }, main) }

    Column(Modifier.fillMaxSize()) {
        if (!full) Top(cam.name, back, "Ajustar", edit)
        Box(if (full) Modifier.fillMaxSize() else Modifier.fillMaxWidth().aspectRatio(maxOf(ratio, 0.9f))) {
            Picture(out, ratio, Modifier.fillMaxSize(), { view = it })
            val e = error
            if (e != null) Column(Modifier.fillMaxSize().background(Night.copy(alpha = .92f)).padding(24.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                Text(e.message!!, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                Row(Modifier.padding(top = 12.dp), Arrangement.spacedBy(8.dp)) { Chip("Tentar de novo") { attempt++ }; Chip("Ajustar", on = true, click = edit) }
            } else status?.let { Row(Modifier.align(Alignment.Center).clip(RoundedCornerShape(14.dp)).background(Night.copy(alpha = .8f)).padding(16.dp, 12.dp), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp); Text(it, Modifier.widthIn(max = 260.dp)) } }
            if (status == null && error == null) {
                val pulse by rememberInfiniteTransition(label = "live").animateFloat(1f, .25f, infiniteRepeatable(tween(900), RepeatMode.Reverse), label = "live")
                Row(Modifier.align(Alignment.TopStart).padding(12.dp).clip(CircleShape).background(Night.copy(alpha = .7f)).padding(10.dp, 5.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(Alarm.copy(alpha = pulse))); Spacer(Modifier.width(6.dp))
                    Text(if (link?.remote == true) "Ao vivo \u00b7 remoto" else "Ao vivo \u00b7 rede local", color = Lamp, fontSize = 12.sp)
                }
            }
            Surface({ full = !full }, Modifier.align(Alignment.BottomEnd).padding(10.dp).size(48.dp), shape = CircleShape, color = Night.copy(alpha = .7f)) { Box(contentAlignment = Alignment.Center) { Icon(if (full) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen, if (full) "Sair da tela cheia" else "Tela cheia", tint = Mist) } }
            if (full) Pad(link != null, cam.flipped, ::steer, Modifier.align(Alignment.CenterStart).padding(24.dp).alpha(.75f), 132.dp)
        }
        val down = rememberScrollState(); val step = with(androidx.compose.ui.platform.LocalDensity.current) { 330.dp.toPx() }
        LaunchedEffect(places) { if (places) { delay(250); down.animateScrollBy(step) } } // o painel abre abaixo da dobra
        if (!full) Column(Modifier.weight(1f).verticalScroll(down).navigationBarsPadding().padding(20.dp), Arrangement.spacedBy(18.dp), Alignment.CenterHorizontally) {
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                Chip("Som", sound, icon = if (sound) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeOff, modifier = Modifier.weight(1f)) { sound = !sound }
                Chip("HD", high, link != null, Modifier.weight(1f), Icons.Rounded.HighQuality) { high = !high; status = "Trocando qualidade"; out.reset(); act { try { it.startLive(high) } catch (e: Exception) { main.post { high = !high; status = null }; throw e } } }
                Chip("Foto", icon = Icons.Rounded.PhotoCamera, enabled = status == null, modifier = Modifier.weight(1f)) { photo() }
            }
            Pad(link != null, cam.flipped, ::steer, Modifier, 188.dp)
            Box(Modifier.fillMaxWidth().height(64.dp).clip(RoundedCornerShape(20.dp)).background(if (talking) Lamp else Panel).semantics { role = Role.Button; contentDescription = "Segure para falar" }.pointerInput(link) { detectTapGestures(onPress = {
                if (link == null) return@detectTapGestures
                if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) askMic.launch(Manifest.permission.RECORD_AUDIO) else { talking = true; try { tryAwaitRelease() } finally { talking = false } }
            }) }, Alignment.Center) { Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) { Icon(Icons.Rounded.Mic, null, tint = if (talking) Night else if (link != null) Mist else Moss); Text(if (speaking) "Fale agora\u2026 solte para parar" else if (talking) "Preparando\u2026 continue segurando" else "Segure para falar", color = if (talking) Night else if (link != null) Mist else Moss, fontWeight = FontWeight.SemiBold) } }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { Chip("Posi\u00e7\u00f5es", places, link != null, Modifier.weight(1f), Icons.Rounded.Place) { places = !places }; Chip("Grava\u00e7\u00f5es", icon = Icons.Rounded.VideoLibrary, modifier = Modifier.weight(1f), click = clips) }
            if (places) PlacesPanel(cam, link, { moved }, areas)
        }
    }
}

/** Direcional: move enquanto o dedo estiver em cima. */
@Composable private fun Pad(enabled: Boolean, flipped: Boolean, act: ((Camera) -> Unit) -> Unit, modifier: Modifier, size: Dp) = Box(modifier.size(size).clip(CircleShape).background(Panel)) {
    listOf(Triple(Move.UP, Icons.Rounded.KeyboardArrowUp, Alignment.TopCenter), Triple(Move.DOWN, Icons.Rounded.KeyboardArrowDown, Alignment.BottomCenter), Triple(Move.LEFT, Icons.AutoMirrored.Rounded.KeyboardArrowLeft, Alignment.CenterStart), Triple(Move.RIGHT, Icons.AutoMirrored.Rounded.KeyboardArrowRight, Alignment.CenterEnd)).forEach { (m, icon, where) ->
        var held by remember { mutableStateOf(false) }; val real = if (flipped) m.flipped() else m
        val name = mapOf(Move.UP to "cima", Move.DOWN to "baixo", Move.LEFT to "a esquerda", Move.RIGHT to "a direita")[m]
        Box(Modifier.align(where).padding(6.dp).size(size / 3.2f).clip(CircleShape).background(if (held) Lamp else Color.Transparent).semantics { role = Role.Button; contentDescription = "Mover para $name" }.pointerInput(enabled, real) { if (enabled) detectTapGestures(onPress = { held = true; act { it.move(real) }; try { tryAwaitRelease() } finally { held = false; act { it.stopMoving(real) } } }) }, Alignment.Center) { Icon(icon, null, Modifier.size(34.dp), tint = if (held) Night else if (enabled) Mist else Moss) }
    }
}

