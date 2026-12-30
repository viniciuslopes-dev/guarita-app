package guarita.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import guarita.core.*
import kotlinx.coroutines.*
import java.time.LocalDate
import java.time.format.DateTimeFormatter

private val Calm = Color(0xFF7FD1AE)
private class Trial(val seen: Seen, val picture: ImageBitmap, val result: Areas.Result)

/** Desenha as areas sobre a foto de base e mostra o que elas fariam com as pessoas ja gravadas. */
@Composable internal fun AreasScreen(cam: Saved, back: () -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    var base by remember { mutableStateOf<Bitmap?>(null) }; var loading by remember { mutableStateOf<String?>(null) }; var round by remember { mutableIntStateOf(0) }
    var zones by remember { mutableStateOf(Areas.zones(context, cam.id)) }; var chosen by remember { mutableIntStateOf(if (zones.isEmpty()) -1 else 0) }; var on by remember { mutableStateOf(Areas.isOn(context, cam.id)) }
    var trials by remember { mutableStateOf<List<Trial>>(emptyList()) }; var testing by remember { mutableStateOf<Job?>(null) }; var note by remember { mutableStateOf<String?>(null) }
    fun change(all: List<Zone>) { zones = all; if (all.isEmpty()) on = false; Areas.save(context, cam.id, all) }
    // Resultado antigo nao vale para areas novas.
    LaunchedEffect(zones, base) { if (trials.isNotEmpty() || testing != null) { testing?.cancel(); testing = null; trials = emptyList(); note = "As \u00e1reas mudaram. Teste de novo." } }
    LaunchedEffect(round) {
        if (round == 0) { val f = Areas.base(context, cam.id); if (f.exists()) { base = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(f.path) }; if (base != null) return@LaunchedEffect } }
        loading = "Levando a c\u00e2mera para a posi\u00e7\u00e3o principal e escolhendo uma boa foto. Pode levar um minuto"
        try { val b = runInterruptible(Dispatchers.IO) { Connect.open(context, cam).use { Areas.choose(context, it) }.also { Areas.keepBase(context, cam.id, it) } }; base = b } catch (e: CancellationException) { throw e } catch (e: Exception) { context.say(e.plain()) }
        loading = null
    }
    fun test() { testing?.cancel(); trials = emptyList(); note = "Procurando pessoas nas grava\u00e7\u00f5es de hoje"
        testing = scope.launch { try {
            runInterruptible(Dispatchers.IO) { Connect.open(context, cam).use { link ->
                val photos = link.snapshots(LocalDate.now()).sortedByDescending { it.begin }; var read = 0; var last: java.time.LocalDateTime? = null
                for (p in photos) {
                    if (trials.size >= 24) break; if (Thread.interrupted()) throw InterruptedException()
                    // Uma por minuto basta: as seguidas mostram a mesma cena.
                    if (last?.let { java.time.Duration.between(p.begin, it).seconds < 60 } == true) continue
                    note = "Olhando ${++read} fotos de hoje"
                    val f = runCatching { Snaps.photo(context, link, p) }.getOrNull() ?: continue; val v = Vision.look(context, f); if (v.kind != Kind.PERSON) continue
                    last = p.begin; val s = Seen(v.kind, f, v, p.begin); val r = Areas.judge(context, cam.id, s, zones); val b = Snaps.closeUp(s) ?: continue
                    trials = trials + Trial(s, Bitmap.createScaledBitmap(b, 320, 180, true).asImageBitmap(), r)
                }
            } }
            note = if (trials.isEmpty()) "Ningu\u00e9m apareceu nas fotos de hoje" else "${trials.count { it.result.ground != Ground.CALM }} avisariam, ${trials.count { it.result.ground == Ground.CALM }} s\u00f3 de passagem"
        } catch (e: CancellationException) { throw e } catch (e: Exception) { note = e.plain() } finally { withContext(NonCancellable + Dispatchers.IO) { Vision.release() } }; testing = null } }

    Column(Modifier.fillMaxSize()) {
        Top("\u00c1reas", back)
        val b = base
        Box(Modifier.fillMaxWidth().aspectRatio(b?.let { it.width.toFloat() / it.height } ?: (16f / 9)).background(Panel), Alignment.Center) {
            if (b != null) { val image = remember(b) { b.asImageBitmap() }; Image(image, "Foto da posi\u00e7\u00e3o principal", Modifier.fillMaxSize(), contentScale = ContentScale.FillBounds); if (loading == null) ZoneCanvas(zones, chosen, { chosen = it }, ::change) }
            loading?.let { Column(Modifier.background(Night.copy(alpha = .85f), RoundedCornerShape(14.dp)).padding(18.dp), Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally) { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp); Text(it, Modifier.widthIn(max = 240.dp), textAlign = androidx.compose.ui.text.style.TextAlign.Center, fontSize = 14.sp) } }
            if (b == null && loading == null) Chip("Tentar de novo") { round++ }
        }
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).navigationBarsPadding().imePadding().padding(20.dp), Arrangement.spacedBy(14.dp)) {
            if (b != null) {
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                    fun add(calm: Boolean) { val y = if (calm) .12f else .5f; val n = zones.count { it.calm == calm } + 1; val name = (if (calm) "Cal\u00e7ada" else "Quintal") + if (n > 1) " $n" else ""
                        change(zones + Zone(name, calm, listOf(Spot(.2f, y), Spot(.8f, y), Spot(.8f, y + .3f), Spot(.2f, y + .3f)))); chosen = zones.lastIndex }
                    Chip("+ Passagem", modifier = Modifier.weight(1f), enabled = loading == null) { add(true) }; Chip("+ Invas\u00e3o", modifier = Modifier.weight(1f), enabled = loading == null) { add(false) }
                }
                if (remember(b) { !Areas.bright(b) }) Text("Esta foto \u00e9 escura e reconhece menos \u00e2ngulos. De dia, toque em Tirar outra foto.", color = Lamp, fontSize = 13.sp)
                if (zones.isEmpty()) Text("Marque a cal\u00e7ada e a rua como passagem, e o quintal como invas\u00e3o. O que conta \u00e9 onde a pessoa pisa.", color = Moss, fontSize = 14.sp)
                else Text("Arraste os cantos. Puxe o meio de um lado para criar outro canto. O que conta \u00e9 onde a pessoa pisa.", color = Moss, fontSize = 13.sp)
                zones.getOrNull(chosen)?.let { z ->
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Panel).padding(14.dp), Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(z.name, { t -> change(zones.toMutableList().also { it[chosen] = z.copy(name = t.take(20)) }) }, Modifier.fillMaxWidth(), label = { Text("Nome da \u00e1rea") }, singleLine = true)
                        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { listOf(true to "Passagem", false to "Invas\u00e3o").forEach { (c, t) -> Chip(t, z.calm == c, modifier = Modifier.weight(1f)) { change(zones.toMutableList().also { it[chosen] = z.copy(calm = c) }) } } }
                        Text(if (z.calm) "Quem pisa aqui n\u00e3o toca o celular nem acende a luz. Fica gravado e na lista. No escuro, se ficar parado uns 20 segundos junto a uma \u00e1rea de invas\u00e3o, avisa." else "Quem pisa aqui toca o celular e acende a luz \u00e0 noite.", color = Moss, fontSize = 13.sp)
                        TextButton({ change(zones.filterIndexed { i, _ -> i != chosen }); chosen = zones.lastIndex }) { Text("Apagar esta \u00e1rea", color = Alarm) }
                    }
                }
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(enabled = zones.isNotEmpty()) { on = !on; Areas.set(context, cam.id, on) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) { Text("Usar nos avisos"); Text("Fora das \u00e1reas, ou se a c\u00e2mera girou e n\u00e3o d\u00e1 para ter certeza, avisa do mesmo jeito", color = Moss, fontSize = 13.sp) }
                    Switch(on, { on = it; Areas.set(context, cam.id, it) }, enabled = zones.isNotEmpty()) }
                Chip(if (testing != null) "Parar teste" else "Testar com as grava\u00e7\u00f5es de hoje", enabled = zones.isNotEmpty() && loading == null, icon = Icons.Rounded.PlayArrow, modifier = Modifier.fillMaxWidth()) { if (testing != null) { testing?.cancel(); testing = null; note = null } else test() }
                note?.let { Text(it, color = Moss, fontSize = 14.sp) }
                trials.forEach { t -> val calm = t.result.ground == Ground.CALM
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Panel), Arrangement.spacedBy(12.dp), Alignment.CenterVertically) {
                        Image(t.picture, null, Modifier.width(128.dp).height(72.dp), contentScale = ContentScale.Crop)
                        Column(Modifier.weight(1f)) { Text(if (calm) "S\u00f3 passagem" else "Avisaria", color = if (calm) Calm else Lamp, fontWeight = FontWeight.SemiBold)
                            Text("${t.seen.at!!.format(DateTimeFormatter.ofPattern("HH:mm:ss"))} \u00b7 ${t.result.why}", color = Moss, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis) } } }
                TextButton({ round++ }, enabled = loading == null) { Text("Tirar outra foto da posi\u00e7\u00e3o principal") }
            }
        }
    }
}

@Composable private fun ZoneCanvas(zones: List<Zone>, chosen: Int, choose: (Int) -> Unit, change: (List<Zone>) -> Unit) {
    val all by rememberUpdatedState(zones); val mine by rememberUpdatedState(chosen)
    Canvas(Modifier.fillMaxSize().semantics { contentDescription = "Desenho das \u00e1reas" }
        .pointerInput(Unit) { detectTapGestures { o -> val p = Spot(o.x / size.width, o.y / size.height); val hits = all.indices.filter { p in all[it] }; if (hits.isNotEmpty()) choose(hits.firstOrNull { it > mine } ?: hits.first()) } }
        .pointerInput(Unit) {
            var corner = -1; var whole = false; var draft: Zone? = null
            detectDragGestures(onDragStart = { o ->
                corner = -1; whole = false; val z = all.getOrNull(mine); draft = z
                if (z != null) {
                    fun far(s: Spot): Float { return (Offset(s.x * size.width, s.y * size.height) - o).getDistance() }
                    val reach = 30.dp.toPx()
                    val near = z.points.indices.minBy { far(z.points[it]) }
                    if (far(z.points[near]) < reach) corner = near else {
                        val mid = z.points.indices.map { i -> val n = z.points[(i + 1) % z.points.size]; Spot((z.points[i].x + n.x) / 2, (z.points[i].y + n.y) / 2) }; val m = mid.indices.minBy { far(mid[it]) }
                        if (far(mid[m]) < reach && z.points.size < 12) { corner = m + 1; draft = z.copy(points = z.points.toMutableList().also { it.add(m + 1, mid[m]) }) } else whole = Spot(o.x / size.width, o.y / size.height) in z
                    }
                }
            }) { e, d -> val z = draft ?: return@detectDragGestures; if (corner < 0 && !whole) return@detectDragGestures; e.consume(); val dx = d.x / size.width; val dy = d.y / size.height
                val x = if (whole) dx.coerceIn(-z.points.minOf { it.x }, 1 - z.points.maxOf { it.x }) else dx; val y = if (whole) dy.coerceIn(-z.points.minOf { it.y }, 1 - z.points.maxOf { it.y }) else dy
                val n = z.copy(points = z.points.mapIndexed { i, s -> if (whole || i == corner) Spot((s.x + x).coerceIn(0f, 1f), (s.y + y).coerceIn(0f, 1f)) else s }); draft = n
                if (mine in all.indices) change(all.toMutableList().also { it[mine] = n }) } }) {
        fun at(s: Spot) = Offset(s.x * size.width, s.y * size.height)
        zones.forEachIndexed { i, z -> val c = if (z.calm) Calm else Alarm; val path = Path().apply { z.points.forEachIndexed { k, s -> val o = at(s); if (k == 0) moveTo(o.x, o.y) else lineTo(o.x, o.y) }; close() }
            drawPath(path, c.copy(alpha = if (i == chosen) .30f else .18f)); drawPath(path, c, style = Stroke((if (i == chosen) 2.5f else 1.5f).dp.toPx()))
            if (i == chosen) z.points.forEachIndexed { k, s -> val n = z.points[(k + 1) % z.points.size]
                drawCircle(Night, 8.dp.toPx(), at(s)); drawCircle(c, 6.dp.toPx(), at(s)); drawCircle(c, 3.dp.toPx(), at(Spot((s.x + n.x) / 2, (s.y + n.y) / 2))) } }
    }
}
