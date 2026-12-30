package guarita.app

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import guarita.core.*
import kotlinx.coroutines.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private val DAY = DateTimeFormatter.ofPattern("dd/MM"); private val HOUR = DateTimeFormatter.ofPattern("HH:mm:ss")
private fun size(b: Long) = (if (b >= 1_000_000_000) "%.1f GB".format(b / 1e9) else "%.0f MB".format(b / 1e6))

/** Liga a copia dos trechos com movimento no Google Drive. */
@Composable internal fun CloudSettings(cam: Saved) {
    val context = LocalContext.current; val scope = rememberCoroutineScope(); var turn by remember { mutableIntStateOf(0) }
    val on = remember(turn) { Cloud.isOn(context, cam.id) }; val email = remember(turn) { Cloud.email(context) }; val limit = remember(turn) { Cloud.limit(context) }
    var busy by remember { mutableStateOf(false) }; var error by remember { mutableStateOf<String?>(null) }; var less by remember { mutableStateOf<Int?>(null) }; var leaving by remember { mutableStateOf(false) }
    var ask by remember { mutableStateOf<android.app.PendingIntent?>(null) }
    fun connect(again: Boolean = true) { busy = true; error = null; scope.launch {
        val r = withContext(Dispatchers.IO) { runCatching { Cloud.connect(context) } }; busy = false
        val e = r.exceptionOrNull()
        when { e == null -> { Cloud.set(context, cam.id, true); turn++ }
            e is Cloud.NeedsUser && e.ask != null && again -> ask = e.ask
            else -> { android.util.Log.w("Guarita", "conectar nuvem", e); error = Cloud.explain(e) } } } }
    val google = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r -> if (r.resultCode == android.app.Activity.RESULT_OK) connect(false) else error = "O acesso ao Google Drive n\u00e3o foi autorizado." }
    LaunchedEffect(ask) { ask?.let { google.launch(IntentSenderRequest.Builder(it.intentSender).build()); ask = null } }
    LaunchedEffect(on) { while (on) { delay(5000); turn++ } }
    Toggle("Guardar c\u00f3pia no Google Drive", "Envia os v\u00eddeos com pessoa, da chegada \u00e0 sa\u00edda, pelo Wi-Fi de casa. S\u00f3 enxerga os v\u00eddeos que o pr\u00f3prio app enviou", on) { v -> if (v) connect() else { Cloud.set(context, cam.id, false); turn++ } }
    if (busy) Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Text("Falando com o Google", color = Moss, fontSize = 13.sp) }
    error?.let { Text(it, color = Alarm, fontSize = 13.sp) }
    if (on) {
        val used = Cloud.used(context); val old = Cloud.oldest(context)
        Text(listOfNotNull(email, if (used > 0) "${size(used)} guardados" + (old?.let { " desde ${it.format(DAY)}" } ?: "") else "O primeiro envio come\u00e7a em instantes, com o app fechado", Cloud.note(context)).joinToString("\n"), color = Moss, fontSize = 13.sp)
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { listOf(true to "S\u00f3 pessoas", false to "Todo movimento").forEach { (v, t) -> Chip(t, v == Cloud.onlyPeople(context), modifier = Modifier.weight(1f)) { Cloud.setOnlyPeople(context, v); turn++ } } }
        Text("Espa\u00e7o m\u00e1ximo. Ao encher, os v\u00eddeos mais antigos do app s\u00e3o apagados", color = Moss, fontSize = 13.sp)
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { Cloud.SIZES.forEach { g -> Chip("$g GB", g == limit, modifier = Modifier.weight(1f)) { if (g < limit && used > g * Backup.GB) less = g else { Cloud.setLimit(context, g); turn++ } } } }
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { Chip("Conectar de novo", enabled = !busy, modifier = Modifier.weight(1f)) { connect() }; Chip("Sair da conta", enabled = !busy, modifier = Modifier.weight(1f)) { leaving = true } }
    }
    less?.let { g -> AlertDialog({ less = null }, { TextButton({ Cloud.setLimit(context, g); less = null; turn++ }) { Text("Diminuir", color = Alarm) } }, dismissButton = { TextButton({ less = null }) { Text("Cancelar") } }, title = { Text("Diminuir para $g GB?") }, text = { Text("Os v\u00eddeos mais antigos que passarem de $g GB ser\u00e3o apagados de vez do Google Drive.") }) }
    if (leaving) AlertDialog({ leaving = false }, { TextButton({ leaving = false; busy = true; scope.launch { withContext(Dispatchers.IO) { Cloud.leave(context) }; busy = false; turn++ } }) { Text("Sair") } }, dismissButton = { TextButton({ leaving = false }) { Text("Cancelar") } }, title = { Text("Sair da conta Google?") }, text = { Text("As c\u00f3pias param. Os v\u00eddeos j\u00e1 enviados continuam na pasta Guarita do seu Drive.") })
}

/** Copias ja carregadas, para nao pedir a lista a cada dia. */
internal class CopyList { var all by mutableStateOf<List<Copy>?>(null) }

@Composable internal fun ColumnScope.CloudDay(cam: Saved, date: LocalDate, list: CopyList, bottom: Dp, go: (LocalDate) -> Unit, open: (Copy) -> Unit) {
    val context = LocalContext.current; var error by remember { mutableStateOf<String?>(null) }; var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) { if (list.all != null) return@LaunchedEffect; error = null
        val r = withContext(Dispatchers.IO) { runCatching { Cloud.copies(context, cam) } }; r.onSuccess { list.all = it }.onFailure { android.util.Log.w("Guarita", "lista da nuvem", it); error = Cloud.explain(it) } }
    val all = list.all; val day = all?.filter { it.begin.toLocalDate() == date }
    when {
        error != null -> Middle { Text(error!!, textAlign = TextAlign.Center); Spacer(Modifier.height(16.dp)); Chip("Tentar de novo", on = true) { attempt++ } }
        day == null -> Middle { CircularProgressIndicator(); Text("Buscando no Google Drive", Modifier.padding(top = 16.dp), Moss) }
        day.isEmpty() -> Middle { Text("Nenhuma c\u00f3pia deste dia no Google Drive.", color = Moss, textAlign = TextAlign.Center)
            (all.firstOrNull { it.begin.toLocalDate() < date } ?: all.lastOrNull { it.begin.toLocalDate() > date })?.let { n -> Spacer(Modifier.height(16.dp)); Chip("Ir para ${n.begin.format(DAY)}", on = true) { go(n.begin.toLocalDate()) } } }
        else -> LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, bottom), verticalArrangement = Arrangement.spacedBy(8.dp)) { items(day, { it.id }) { x ->
            Surface({ open(x) }, Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = Panel, contentColor = Mist) { Row(Modifier.padding(16.dp, 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(if (x.person) Icons.Rounded.Person else Icons.Rounded.PlayArrow, null, tint = if (x.person) Lamp else Moss)
                Column(Modifier.weight(1f).padding(horizontal = 14.dp)) { Text(x.begin.format(HOUR), fontWeight = FontWeight.SemiBold, fontSize = 16.sp); if (x.person) Text("Pessoa", color = Lamp, fontSize = 13.sp, fontWeight = FontWeight.SemiBold) }
                Text("${clock(x.seconds)}  \u00b7  ${size(x.bytes)}", color = Moss, fontSize = 13.sp)
            } } } }
    }
}
