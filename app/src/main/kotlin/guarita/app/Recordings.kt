package guarita.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.*
import androidx.lifecycle.compose.LifecycleStartEffect
import guarita.core.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.time.*
import java.time.format.DateTimeFormatter
import java.util.Locale

private enum class Tab(val label: String) { PEOPLE("Pessoas"), ANIMALS("Animais"), ALL("Tudo"), CLOUD("Nuvem") }
private class Day(val events: List<Clip>, val photos: List<Clip>, val all: List<Clip>) {
    /** Cenas cuja foto a camera ja apagou: so da para conferir pelo video. */
    val bare = events.filter { Snaps.of(photos, it).isEmpty() }.mapTo(HashSet()) { it.file }
    val queue = events.sortedBy { it.file in bare }
}
private class Wide(val from: LocalDateTime, val to: LocalDateTime, val parts: List<Clip> = emptyList(), val link: Camera? = null)
/** O que vem antes e depois do video aberto, na lista de onde ele saiu; [run] emenda no seguinte ao terminar. */
private class Line(val before: Clip?, val after: Clip?, val run: Boolean, val go: (Clip) -> Unit)
private val HOUR = DateTimeFormatter.ofPattern("HH:mm:ss")
private val MINUTE = DateTimeFormatter.ofPattern("HH:mm")

@Composable internal fun ClipsScreen(cam: Saved, from: Moment?, back: () -> Unit) {
    val context = LocalContext.current; val main = remember { Handler(Looper.getMainLooper()) }
    var date by remember { mutableStateOf(from?.at?.toLocalDate() ?: LocalDate.now()) }; var tab by remember { mutableStateOf(Tab.PEOPLE) }
    var day by remember { mutableStateOf<Day?>(null) }; val seen = remember { mutableStateMapOf<String, Seen>() }
    var error by remember { mutableStateOf<String?>(null) }; var stage by remember { mutableStateOf("Conectando") }; var attempt by remember { mutableIntStateOf(0) }
    var link by remember { mutableStateOf<Camera?>(null) }; var open by remember { mutableStateOf<Pair<Clip, Camera>?>(null) }; var moment by remember { mutableStateOf(from) }; var late by remember { mutableStateOf(false) }
    DisposableEffect(Unit) { onDispose { val l = link; Thread { l?.close(); Vision.release() }.start() } }
    DisposableEffect(Unit) { Cloud.viewing.incrementAndGet(); onDispose { Cloud.viewing.decrementAndGet() } }
    val cloud = remember { Cloud.isOn(context, cam.id) || Cloud.email(context) != null }; var copy by remember { mutableStateOf<Copy?>(null) }; val copies = remember { CopyList() }
    val failed = remember { mutableStateMapOf<String, Boolean>() }; var note by remember { mutableStateOf<String?>(null) }; var stuck by remember { mutableStateOf<String?>(null) }; var again by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope(); val opening = remember { Mutex() }; var wide by remember { mutableStateOf<Wide?>(null) }
    /** Conexao atual ou uma nova, se a anterior caiu. */
    suspend fun connect(): Camera = opening.withLock { link ?: withContext(Dispatchers.IO + NonCancellable) { Connect.open(context, cam) { main.post { stage = it } } }.also { c -> if (!currentCoroutineContext().isActive) Thread { c.close() }.start() else { link = c; c.onLost = { android.util.Log.i("Guarita", "conexao das gravacoes caiu"); main.post { if (link === c) link = null } } } } }
    LaunchedEffect(date, attempt) {
        day = null; error = null
        try {
            val l = connect()
            stage = "Buscando grava\u00e7\u00f5es"
            day = withContext(Dispatchers.IO) { Day(l.events(date), l.snapshots(date), l.clips(date)) }
        } catch (e: CancellationException) { throw e } catch (e: Exception) { error = e.plain() }
    }
    // Veio de um aviso: abre o trecho daquele instante assim que a camera terminar de grava-lo.
    LaunchedEffect(day, moment, late) {
        val m = moment ?: return@LaunchedEffect; val l = link ?: return@LaunchedEffect; if (day == null || late) return@LaunchedEffect
        for (round in 0 until 12) {
            val c = withContext(Dispatchers.IO) { runCatching { l.events(m.at.toLocalDate()).filter { it.begin <= m.at.plusSeconds(3) && it.end >= m.at.minusSeconds(3) }.maxByOrNull { it.begin } }.getOrNull() }
            if (c != null) { m.photo?.let { f -> withContext(Dispatchers.IO) { runCatching { Vision.look(context, f) }.getOrNull() }?.let { v -> seen[c.file] = Seen(v.kind, f, v) } }; open = c to l; return@LaunchedEffect }
            delay(3000)
        }
        late = true
    }
    // Em Tudo, so uma hora fica aberta; as miniaturas da tela passam na frente da analise.
    var hour by remember { mutableStateOf<Int?>(null) }; val turn = remember { Mutex() }; LaunchedEffect(date) { hour = null }
    val hours = remember(day) { day?.let { Hours.of(it.all, date) }.orEmpty() }
    // Analisa os prints do mais novo para o mais antigo; para enquanto um video esta aberto.
    // Se a camera cair ou calar, reconecta e tenta de novo a mesma cena; nunca para sem dizer.
    LaunchedEffect(day, open == null, moment == null, again) {
        val d = day ?: return@LaunchedEffect; if (open != null || moment != null) return@LaunchedEffect
        stuck = null; note = null
        // O que ja foi visto aparece de uma vez; depois as cenas com foto e, por ultimo, as que so tem o video, bem mais demoradas.
        val before = withContext(Dispatchers.IO) { d.events.filter { !seen.containsKey(it.file) }.mapNotNull { c -> Snaps.known(context, c)?.takeIf { it.kind == Kind.PERSON || !Snaps.seenPerson(context, cam.id, c) }?.let { c.file to it } } }; seen.putAll(before)
        var reel: Snaps.Reel? = null; val on = currentCoroutineContext().job
        try { for (c in d.queue) {
            if (seen.containsKey(c.file) || failed.containsKey(c.file)) continue
            val bare = c.file in d.bare; val next = if (bare) d.queue.asSequence().dropWhile { it !== c }.drop(1).firstOrNull { !seen.containsKey(it.file) && !failed.containsKey(it.file) } else null
            while (turn.isLocked) delay(200)
            var tries = 0
            while (true) {
                val l = try { connect() } catch (e: CancellationException) { throw e } catch (e: Exception) { stuck = e.plain(); return@LaunchedEffect }
                val r = withContext(Dispatchers.IO) { runCatching { Snaps.witness(context, cam.id, c) ?: if (bare) { if (!Cloud.freeWifi(context)) null else (reel?.takeIf { it.link === l } ?: Snaps.Reel(context, l) { on.isActive }.also { reel?.close(); reel = it }).look(c, next) } else Snaps.judge(context, l, Snaps.of(d.photos, c)).also { Snaps.keep(context, c, it) } } }
                ensureActive()
                r.getOrNull()?.let { seen[c.file] = it } ?: if (r.isSuccess) failed[c.file] = true else Unit // fora do Wi-Fi nao gasta os dados baixando videos
                val e = r.exceptionOrNull() ?: break
                android.util.Log.w("Guarita", "analise de ${c.begin}, tentativa ${tries + 1}", e)
                if (++tries >= 3) { failed[c.file] = true; break }
                if (e is CameraException && e.failure != Failure.REJECTED) { note = "A c\u00e2mera parou de responder. Reconectando\u2026"; if (link === l) link = null; Thread { l.close() }.start() }
            }
            note = null
        } } finally { reel?.close() }
    }
    val show: (Clip) -> Unit = { c -> scope.launch { try { val l = connect(); open = c to l } catch (e: CancellationException) { throw e } catch (e: Exception) { context.say(e.plain()) } } }
    val rows = rememberLazyListState(); val prints = rememberLazyGridState()
    // Outro dia comeca do alto da lista.
    var shown by remember { mutableStateOf(date) }; LaunchedEffect(date) { if (shown != date) { shown = date; rows.scrollToItem(0); prints.scrollToItem(0) } }
    fun listed(): List<Clip> { val d = day ?: return emptyList(); return when (tab) { Tab.ALL -> d.all; Tab.PEOPLE -> d.events.filter { seen[it.file]?.kind == Kind.PERSON }; Tab.ANIMALS -> d.events.filter { seen[it.file]?.kind == Kind.ANIMAL }; Tab.CLOUD -> emptyList() } }
    // Trecho completo: a gravacao seguida em volta da cena, sem os cortes por movimento.
    LaunchedEffect(wide) { val w = wide ?: return@LaunchedEffect; if (w.link != null) return@LaunchedEffect
        try { val l = connect(); val known = day?.all.orEmpty()
            // A lista do dia ja basta, menos para o que foi gravado depois de ela ser carregada.
            val parts = if (known.any { it.begin <= w.from } && known.any { it.end >= w.to }) l.cut(known, w.from, w.to) else withContext(Dispatchers.IO) { l.stretch(w.from, w.to) }
            if (parts.isEmpty()) { context.say("A c\u00e2mera n\u00e3o tem grava\u00e7\u00e3o neste intervalo"); wide = null } else wide = Wide(w.from, w.to, parts, l)
        } catch (e: CancellationException) { throw e } catch (e: Exception) { context.say(e.plain()); wide = null } }
    wide?.let { w -> BackHandler { wide = null }
        if (w.link == null) Column(Modifier.fillMaxSize()) { Top("Trecho completo", { wide = null }); Middle { CircularProgressIndicator(); Text("Buscando o trecho das ${w.from.format(HOUR)}", Modifier.padding(top = 16.dp), Moss) } }
        else key(w) { Player(cam, w.link, Clip(w.parts[0].file, w.parts[0].begin, w.parts.last().end, 0), null, { wide = null }, w.parts) {
            Chip("3 min antes", modifier = Modifier.weight(1f)) { wide = Wide(w.from.minusMinutes(3), w.from) }
            Chip("3 min depois", enabled = w.to < LocalDateTime.now(), modifier = Modifier.weight(1f)) { wide = Wide(w.to, w.to.plusMinutes(3)) }
        } }; return }
    copy?.let { x -> BackHandler { copy = null }; key(x) { Player(cam, null, Clip(x.id, x.begin, x.begin.plusSeconds(x.seconds), x.bytes), null, { copy = null }) }; return }
    open?.let { (clip, l) -> val list = if (moment == null) listed().sortedBy { it.begin } else emptyList(); val n = list.indexOfFirst { it.file == clip.file }
        // Ao voltar, a lista fica no ultimo video visto, e nao no topo. Quem abriu no meio de um arquivo volta primeiro ao comeco dele.
        val leave = {
            if (moment == null && tab == Tab.ALL) { hour = clip.begin.hour; val at = hours.indexOfFirst { it[0].at.hour == hour }; if (at >= 0) scope.launch { rows.scrollToItem(at) } }
            else if (moment == null) { val at = listed().indexOfFirst { it.file == clip.file }; if (at >= 0) scope.launch { prints.scrollToItem(at) } }
            open = null; moment = null
        }; BackHandler(onBack = leave)
        Player(cam, l, clip, seen[clip.file]?.photo, leave, line = if (n < 0) null else Line(if (clip.begin > list[n].begin) list[n] else list.getOrNull(n - 1), list.getOrNull(n + 1), tab == Tab.ALL, show)) {
        Chip("Ver trecho completo", icon = Icons.Rounded.Movie, modifier = Modifier.weight(1f)) { val from = clip.begin.minusSeconds(30); wide = Wide(from, maxOf(from.plusMinutes(3), clip.end.plusMinutes(1))) }
    }; return }

    moment?.let { m ->
        BackHandler { moment = null }
        val photo = remember(m) { m.photo?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() } }
        Column(Modifier.fillMaxSize()) {
            Top(m.at.format(DateTimeFormatter.ofPattern("dd/MM '\u00e0s' HH:mm:ss")), { moment = null })
            photo?.let { Image(it, "Foto do aviso", Modifier.fillMaxWidth().aspectRatio(it.width.toFloat() / it.height), contentScale = ContentScale.Crop) }
            Column(Modifier.fillMaxWidth().padding(20.dp), Arrangement.spacedBy(12.dp), Alignment.CenterHorizontally) {
                if (error != null || late) { Text(error ?: "O v\u00eddeo deste momento ainda n\u00e3o ficou pronto na c\u00e2mera.", textAlign = TextAlign.Center); Chip("Tentar de novo", on = true) { if (error != null) attempt++ else late = false } }
                else { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp); Text(if (day == null) stage else "Buscando o v\u00eddeo deste momento", color = Moss) }
                Chip("Ver todas as detec\u00e7\u00f5es") { moment = null }
            }
        }
        return
    }
    Column(Modifier.fillMaxSize()) {
        Top("Grava\u00e7\u00f5es", back)
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp).clip(RoundedCornerShape(16.dp)).background(Panel).padding(4.dp)) {
            Tab.entries.filter { it != Tab.CLOUD || cloud }.forEach { t -> Surface({ tab = t }, Modifier.weight(1f).heightIn(min = 44.dp), shape = RoundedCornerShape(12.dp), color = if (t == tab) Lamp else Color.Transparent, contentColor = if (t == tab) Night else Mist) { Box(contentAlignment = Alignment.Center) { Text(t.label, fontWeight = FontWeight.SemiBold, maxLines = 1, fontSize = 15.sp) } } }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) {
            IconButton({ date = date.minusDays(1) }) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowLeft, "Dia anterior", tint = Lamp) }
            Text(when (date) { LocalDate.now() -> "Hoje"; LocalDate.now().minusDays(1) -> "Ontem"; else -> date.format(DateTimeFormatter.ofPattern("EEE, d 'de' MMM", Locale.forLanguageTag("pt-BR"))) }, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            IconButton({ date = date.plusDays(1) }, enabled = date < LocalDate.now()) { Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, "Dia seguinte", tint = if (date < LocalDate.now()) Lamp else Moss.copy(alpha = .4f)) }
        }
        val d = day; val bottom = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding() + 16.dp
        when {
            tab == Tab.CLOUD -> CloudDay(cam, date, copies, bottom, { date = it }) { copy = it }
            error != null -> Middle { Text(error!!, textAlign = TextAlign.Center); Spacer(Modifier.height(16.dp)); Chip("Tentar de novo", on = true) { attempt++ } }
            d == null -> Middle { CircularProgressIndicator(); Text(stage, Modifier.padding(top = 16.dp), Moss) }
            tab == Tab.ALL -> if (d.all.isEmpty()) Middle { Text("Nada gravado neste dia.", color = Moss) } else {
                LazyColumn(Modifier.weight(1f), rows, contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, bottom), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    hours.forEachIndexed { n, marks -> val h = marks[0].at.hour; val opened = h == hour
                        item("h${marks[0].at}") { HourRow(marks, d.events.filter { it.begin.hour == h }, seen, opened, link, turn) { hour = if (opened) null else h; if (!opened) scope.launch { rows.animateScrollToItem(n) } } }
                        if (opened) items(marks.chunked(3), { "${it[0].at}" }) { three -> Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                            val moves = three.map { Hours.moves(d.events, it.at, it.until) }
                            three.forEachIndexed { i, m -> MarkTile(m, moves[i], seen, moves.any { it.isNotEmpty() }, link, turn, Modifier.weight(1f), show) }
                            repeat(3 - three.size) { Spacer(Modifier.weight(1f)) }
                        } }
                    }
                }
            }
            else -> {
                val kind = if (tab == Tab.PEOPLE) Kind.PERSON else Kind.ANIMAL
                val found = d.events.filter { seen[it.file]?.kind == kind }; val left = d.events.count { !seen.containsKey(it.file) && !failed.containsKey(it.file) }; val missed = d.events.count { failed.containsKey(it.file) }
                if (left > 0) Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), Arrangement.spacedBy(8.dp)) {
                    val total = d.events.size; val now = d.queue.firstOrNull { !seen.containsKey(it.file) && !failed.containsKey(it.file) }
                    LinearProgressIndicator({ (total - left).toFloat() / total }, Modifier.fillMaxWidth(), color = Lamp, trackColor = Panel)
                    Text(stuck ?: note ?: "Conferindo ${if (now?.file in d.bare) "pelo v\u00eddeo " else ""}a cena das ${now?.begin?.format(HOUR)} (${total - left + 1} de $total)", color = if (stuck != null) Alarm else Moss, fontSize = 13.sp)
                    if (stuck != null) Chip("Continuar", on = true) { again++ }
                }
                if (missed > 0) Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 6.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    Text(if (missed == 1) "1 cena n\u00e3o p\u00f4de ser conferida. Ela est\u00e1 em Tudo." else "$missed cenas n\u00e3o puderam ser conferidas. Elas est\u00e3o em Tudo.", Modifier.weight(1f), Moss, 13.sp); Chip("Repetir") { failed.clear(); again++ }
                }
                if (found.isEmpty() && left == 0 && missed == 0) Middle { Text(if (tab == Tab.PEOPLE) "Nenhuma pessoa neste dia." else "Nenhum animal neste dia.", color = Moss) }
                else LazyVerticalGrid(GridCells.Fixed(2), Modifier.weight(1f), prints, contentPadding = PaddingValues(16.dp, 4.dp, 16.dp, bottom), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(found, { it.file }) { c -> Print(c, seen.getValue(c.file)) { show(c) } }
                }
            }
        }
    }
}
@Composable internal fun ColumnScope.Middle(content: @Composable ColumnScope.() -> Unit) = Column(Modifier.weight(1f).fillMaxWidth().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally, content)

/** Print de quem apareceu, aproximado, com a hora. */
@Composable private fun Print(c: Clip, s: Seen, click: () -> Unit) {
    val picture by produceState<ImageBitmap?>(null, s) { value = withContext(Dispatchers.IO) { Snaps.closeUp(s)?.asImageBitmap() } }
    Surface(click, Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = Panel, contentColor = Mist) {
        Column {
            Box(Modifier.fillMaxWidth().aspectRatio(16f / 11).background(Color.Black)) { picture?.let { Image(it, if (s.kind == Kind.PERSON) "Pessoa detectada" else "Animal detectado", Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } }
            Row(Modifier.fillMaxWidth().padding(12.dp, 9.dp), Arrangement.SpaceBetween, Alignment.CenterVertically) { Text(c.begin.format(HOUR), fontWeight = FontWeight.SemiBold, fontSize = 15.sp); Text(clock(c.seconds), color = Moss, fontSize = 13.sp) }
        }
    }
}

/** Imagem de um instante, pequena. Carrega so o que esta na tela, uma por vez. */
@Composable private fun Glance(c: Clip, link: Camera?, turn: Mutex, modifier: Modifier) {
    val context = LocalContext.current
    val picture by produceState<ImageBitmap?>(null, c.file, c.begin, link) { val l = link
        // Sem trocar de thread antes da fila: assim as novas entram na ordem em que aparecem.
        if (value == null) Snaps.ready(context, c)?.let { f -> value = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(f.path)?.asImageBitmap() } }
        if (value == null && l != null) value = turn.withLock { withContext(Dispatchers.IO) { runCatching { BitmapFactory.decodeFile(Snaps.opening(context, l, c).path)?.asImageBitmap() }.onFailure { android.util.Log.w("Guarita", "inicio", it) }.getOrNull() } } }
    Box(modifier.background(Night), Alignment.Center) { picture?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: Icon(Icons.Rounded.PlayArrow, null, tint = Moss) }
}

/** Uma hora do dia: a imagem de quando ela comecou e o que apareceu nela. */
@Composable private fun HourRow(marks: List<Mark>, scenes: List<Clip>, seen: Map<String, Seen>, opened: Boolean, link: Camera?, turn: Mutex, click: () -> Unit) {
    val first = marks[0]; val moves = first.at.withMinute(0).withSecond(0).let { Hours.moves(scenes, it, it.plusHours(1)).size }; val people = scenes.count { seen[it.file]?.kind == Kind.PERSON }; val animals = scenes.count { seen[it.file]?.kind == Kind.ANIMAL }
    Surface(click, Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = Panel, contentColor = Mist) {
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Glance(first.clip, link, turn, Modifier.size(128.dp, 72.dp).clip(RoundedCornerShape(10.dp)))
            Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                Text("%dh".format(first.at.hour), fontWeight = FontWeight.SemiBold, fontSize = 20.sp)
                if (people > 0) Text(if (people == 1) "Pessoa" else "Pessoa \u00b7 ${people}x", color = Lamp, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                else Text(if (animals > 0) (if (animals == 1) "Animal" else "Animal \u00b7 ${animals}x") else if (moves == 0) "Sem movimento" else if (moves == 1) "Movimento" else "Movimento \u00b7 ${moves}x", color = Moss, fontSize = 13.sp)
            }
            Icon(if (opened) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore, if (opened) "Fechar a hora" else "Abrir a hora", Modifier.padding(end = 6.dp), tint = if (opened) Lamp else Moss)
        }
    }
}

/** Um intervalo da hora. Se houve movimento, diz quando, e tocar ali abre o video ja naquele instante. [room]: guarda o lugar do aviso, para a fileira ficar alinhada. */
@Composable private fun MarkTile(m: Mark, moves: List<Motion>, seen: Map<String, Seen>, room: Boolean, link: Camera?, turn: Mutex, modifier: Modifier, show: (Clip) -> Unit) =
    Surface({ show(m.clip) }, modifier, shape = RoundedCornerShape(12.dp), color = Panel, contentColor = Mist) { Column {
        Glance(m.clip, link, turn, Modifier.fillMaxWidth().aspectRatio(16f / 10))
        Text(m.at.format(MINUTE), Modifier.padding(10.dp, 7.dp), fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        fun has(x: Motion, k: Kind) = x.scenes.any { seen[it.file]?.kind == k }
        val best = moves.firstOrNull { has(it, Kind.PERSON) } ?: moves.firstOrNull { has(it, Kind.ANIMAL) } ?: moves.firstOrNull()
        if (best != null) { val person = has(best, Kind.PERSON); val what = if (person) "Pessoa" else if (has(best, Kind.ANIMAL)) "Animal" else "Movimento"
            Surface({ show(best.clip) }, Modifier.fillMaxWidth().height(48.dp).semantics { contentDescription = "$what \u00e0s ${best.at.format(HOUR)}, abrir neste instante" }, color = if (person) Lamp else Lamp.copy(alpha = .16f), contentColor = if (person) Night else Lamp) {
                Column(Modifier.padding(start = 10.dp, end = 6.dp), Arrangement.Center) { Text(what, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1, softWrap = false)
                    Row(verticalAlignment = Alignment.CenterVertically) { Text(best.at.format(MINUTE) + if (moves.size > 1) " +${moves.size - 1}" else "", Modifier.weight(1f), fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1); Icon(Icons.Rounded.PlayArrow, null, Modifier.size(16.dp)) }
                } } }
        else if (room) Spacer(Modifier.height(48.dp))
    } }
internal fun clock(s: Long) = if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)

/** O que vale para todos os videos seguidos: tela cheia e velocidade nao voltam ao inicio a cada troca. */
@Composable private fun Player(cam: Saved, link: Camera?, clip: Clip, poster: File?, back: () -> Unit, parts: List<Clip>? = null, line: Line? = null, extra: @Composable RowScope.() -> Unit = {}) {
    val full = rememberFull(); val speed = remember { mutableFloatStateOf(1f) }
    key(clip.file, clip.begin) { ClipPlayer(cam, link, clip, poster, back, parts, line, full, speed, extra) }
}

@Composable private fun ClipPlayer(cam: Saved, link: Camera?, clip: Clip, poster: File?, back: () -> Unit, parts: List<Clip>?, line: Line?, full: Full, pace: MutableFloatState, extra: @Composable RowScope.() -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope(); val main = remember { Handler(Looper.getMainLooper()) }
    var file by remember { mutableStateOf(ClipFile(File.createTempFile("clipe", ".bin", context.cacheDir))) }; var fixing by remember { mutableStateOf(false) }
    var ratio by remember { mutableFloatStateOf(16f / 9) }; var started by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf(true) }; var speed by pace; var ended by remember { mutableStateOf(false) }; var at by remember { mutableLongStateOf(0L) }; var drag by remember { mutableStateOf(false) }
    val out = remember { Playback(file, { w, h -> main.post { if (w > 0 && h > 0) ratio = w.toFloat() / h } }, { t -> main.post { started = true; if (!drag) at = t } }, { main.post { playing = false; ended = true } }).also { it.speed = pace.floatValue } }
    val still = remember(poster) { poster?.let { BitmapFactory.decodeFile(it.path)?.asImageBitmap() } }
    var got by remember { mutableLongStateOf(0L) }; var done by remember { mutableStateOf(false) }; var error by remember { mutableStateOf<String?>(null) }; var length by remember { mutableLongStateOf(0L) }; var saving by remember { mutableStateOf(false) }
    val alive = remember { java.util.concurrent.atomic.AtomicBoolean(true) }; val busy = remember { java.util.concurrent.locks.ReentrantLock() }
    DisposableEffect(clip) {
        Thread { busy.lock(); try {
            var kept = file; var best = 0L
            for (round in 0 until 3) {
                // A primeira copia toca enquanto baixa; se vier com falhas, outra e baixada por tras e entra no lugar.
                val f = if (round == 0) kept else ClipFile(File.createTempFile("clipe", ".bin", context.cacheDir)); var n = 0L; val t0 = System.nanoTime()
                val whole = try { if (link == null) { val t = File.createTempFile("clipe", ".mp4", context.cacheDir); try { t.outputStream().use { o -> Cloud.drive(context) { d -> d.fetch(clip.file) { b, k -> o.write(b, 0, k); n += k; val m = n; main.post { got = m }; alive.get() } } }; if (alive.get()) f.addMp4(t); main.post { length = f.lengthUs }; true } finally { t.delete() } } else (parts ?: listOf(clip)).all { p -> link.download(p) { b -> f.add(b); n += b.size; main.post { got = n; if (round == 0) length = f.lengthUs }; alive.get() } } || parts != null } catch (e: Exception) { f.complete = true; if (round == 0) throw e; f.close(); break }
                f.complete = true
                android.util.Log.i("Guarita", "video ${clip.begin}: ${n / 1024} de ${clip.bytes / 1024} KB em ${(System.nanoTime() - t0) / 1_000_000} ms, ${f.lengthUs / 1000} ms de imagem, remoto=${link?.remote}")
                if (!alive.get()) { if (round > 0) f.close(); break }
                if (round > 0) { if (n > best) { out.swap(f); val old = kept; kept = f; main.post { file = f; length = f.lengthUs }; old.close() } else f.close() }
                best = maxOf(best, n); if (whole) break
                main.post { fixing = true }
            }
            main.post { fixing = false; done = true }
        } catch (e: Exception) { android.util.Log.w("Guarita", "video", e); main.post { error = if (link == null) Cloud.explain(e) else e.plain() } } finally { busy.unlock() } }.start()
        onDispose { alive.set(false); Thread { busy.lock(); out.close(); file.close(); busy.unlock() }.start() }
    }
    fun play(on: Boolean) { if (on && done && at >= length - 400_000) { at = 0; out.seek(0) }; ended = false; playing = on; out.playing = on }
    fun go(us: Long) { ended = false; at = us.coerceIn(0, length); out.seek(at) }
    LifecycleStartEffect(Unit) { onStopOrDispose { play(false) } }
    // So emenda no seguinte se este chegou inteiro; com erro, fica parado mostrando o motivo.
    LaunchedEffect(ended, done, fixing, error) { if (ended && !drag && error == null && (done || fixing) && line?.run == true) line.after?.let(line.go) }
    val view = LocalView.current; DisposableEffect(playing) { view.keepScreenOn = playing; onDispose { view.keepScreenOn = false } }
    var tools by remember { mutableStateOf(true) }; LaunchedEffect(tools, playing, full.on, drag, started) { if (full.on && tools && playing && started && !drag) { delay(3500); tools = false } }
    val total = maxOf(clip.seconds, length / 1_000_000)
    val time = (if (parts != null || line?.run == true) "${clip.begin.plusSeconds(at / 1_000_000).format(HOUR)}  \u00b7  " else "") + "${clock(at / 1_000_000)},${at / 100_000 % 10} de ${clock(total)}"
    val bar: @Composable () -> Unit = { Slider(if (length > 0) (at.toFloat() / length).coerceIn(0f, 1f) else 0f, { drag = true; go((it * length).toLong()) }, enabled = length > 0, onValueChangeFinished = { drag = false }) }
    val keys: @Composable () -> Unit = { Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), Alignment.CenterVertically) {
        line?.let { l -> Round(Icons.Rounded.SkipPrevious, l.before?.let { "V\u00eddeo anterior, ${it.begin.format(HOUR)}" } ?: "Sem v\u00eddeo anterior", 52, on = l.before != null) { l.before?.let(l.go) } }
        Round(Icons.Rounded.Replay5, "Voltar 5 segundos", 52) { go(at - 5_000_000) }
        Round(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pausar" else "Tocar", 68, true) { play(!playing) }
        Round(Icons.Rounded.Forward5, "Avan\u00e7ar 5 segundos", 52) { go(at + 5_000_000) }
        line?.let { l -> Round(Icons.Rounded.SkipNext, l.after?.let { "Pr\u00f3ximo v\u00eddeo, ${it.begin.format(HOUR)}" } ?: "Sem pr\u00f3ximo v\u00eddeo", 52, on = l.after != null) { l.after?.let(l.go) } }
    } }
    val tall = LocalConfiguration.current.screenHeightDp.dp * .6f
    Column(Modifier.fillMaxSize()) {
        if (!full.on) Top(clip.begin.format(DateTimeFormatter.ofPattern("dd/MM '\u00e0s' HH:mm:ss")), back)
        // A caixa nunca passa da tela: a imagem cabe inteira dentro dela, com faixas pretas se precisar.
        BoxWithConstraints(if (full.on) Modifier.fillMaxSize() else Modifier.fillMaxWidth()) { Box(if (full.on) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(minOf(maxWidth / maxOf(ratio, .9f), tall)), Alignment.Center) {
            Picture(out, ratio, Modifier.fillMaxSize()) { if (full.on) tools = !tools else play(!playing) }
            if (!started) { still?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }; if (error == null) CircularProgressIndicator() }
            if (full.on && (tools || error != null)) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Brush.verticalGradient(listOf(Color.Transparent, Night.copy(alpha = .85f)))).padding(start = 32.dp, end = 32.dp, top = 28.dp, bottom = 12.dp)) {
                error?.let { Text(it, color = Alarm) }
                keys(); bar()
                Text(time, color = Mist, fontSize = 13.sp)
            }
            if (!full.on || tools) Surface(full.toggle, Modifier.align(if (full.on) Alignment.TopEnd else Alignment.BottomEnd).padding(10.dp).size(48.dp), shape = CircleShape, color = Night.copy(alpha = .7f), contentColor = Mist) { Box(contentAlignment = Alignment.Center) { Icon(if (full.on) Icons.Rounded.FullscreenExit else Icons.Rounded.Fullscreen, if (full.on) "Sair da tela cheia" else "Tela cheia") } }
        } }
        if (!full.on) Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().padding(20.dp), Arrangement.spacedBy(12.dp)) {
            bar()
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) { Text(time, color = Moss); if (error == null && !done) Text(if (fixing) "Completando o v\u00eddeo" else if (parts != null) "%.0f MB".format(got / 1048576.0) else "Baixando %.1f MB".format(got / 1048576.0), color = Moss, maxLines = 1) }
            error?.let { Text(it, color = Alarm) }
            keys()
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Panel).padding(4.dp)) {
                listOf(.25f to "\u00bcx", .5f to "\u00bdx", 1f to "1x", 2f to "2x", 4f to "4x").forEach { (v, t) -> Surface({ speed = v; out.speed = v }, Modifier.weight(1f).heightIn(min = 44.dp).semantics { contentDescription = "Velocidade $t" }, shape = RoundedCornerShape(12.dp), color = if (v == speed) Lamp else Color.Transparent, contentColor = if (v == speed) Night else Mist) { Box(contentAlignment = Alignment.Center) { Text(t, fontWeight = FontWeight.SemiBold, maxLines = 1, fontSize = 16.sp) } } }
            }
            Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), content = extra)
            Row {
                Chip(if (saving) "Salvando\u2026" else "Salvar", icon = Icons.Rounded.Download, enabled = done && !saving, modifier = Modifier.weight(1f)) { saving = true; scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { val t = File.createTempFile("salvar", ".mp4", context.cacheDir); try { file.saveMp4(t); Gallery.video(context, "${cam.name} ${clip.begin.format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH-mm-ss"))}", t) } finally { t.delete() } } }
                    saving = false; context.say(if (r.isSuccess) "V\u00eddeo salvo na galeria" else r.exceptionOrNull()!!.plain()) } }
            }
        }
    }
}

@Composable private fun Round(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, size: Int, strong: Boolean = false, on: Boolean = true, click: () -> Unit) =
    Surface(click, Modifier.size(size.dp), on, CircleShape, if (strong) Lamp else Panel, if (strong) Night else if (on) Mist else Moss.copy(alpha = .4f)) { Box(contentAlignment = Alignment.Center) { Icon(icon, label, Modifier.size((size / 2).dp)) } }
