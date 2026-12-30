package guarita.app

import android.content.Context
import android.graphics.BitmapFactory
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.draw.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.*
import guarita.core.*
import kotlinx.coroutines.*
import java.io.File

/** Fotos das posicoes, guardadas so neste celular. Os nomes ficam na camera. */
private fun placePhoto(c: Context, cam: String, id: Int) = File(c.filesDir, "pos_${cam.hashCode()}_$id.jpg")
private fun shoot(c: Context, cam: String, id: Int, link: Camera, set: Boolean = false) { val f = placePhoto(c, cam, id); val t = File(f.path + ".tmp"); val d = link.picture(); val old = if (set && f.exists()) f.readBytes() else null; t.writeBytes(d); t.renameTo(f); if (set) Keeper.adopt(c, cam, id, d, old) }

/** Posicao principal, posicoes com nome e o comportamento de seguir. [moved]: hora do ultimo toque no direcional. */
@Composable internal fun PlacesPanel(cam: Saved, link: Camera?, moved: () -> Long, areas: () -> Unit) {
    val context = LocalContext.current; val scope = rememberCoroutineScope()
    var places by remember { mutableStateOf<List<Place>?>(null) }; var follow by remember { mutableStateOf<Follow?>(null) }; var version by remember { mutableIntStateOf(0) }
    var busy by remember { mutableStateOf(false) }; var trip by remember { mutableStateOf<Job?>(null) }; var going by remember { mutableStateOf<Int?>(null) }
    var menu by remember { mutableStateOf<Place?>(null) }; var naming by remember { mutableStateOf<Place?>(null) }; var sure by remember { mutableStateOf<Pair<String, () -> Unit>?>(null) }
    fun work(done: String? = null, block: suspend (Camera) -> Unit) { val l = link ?: return; busy = true
        scope.launch { val r = runCatching { withContext(Dispatchers.IO) { block(l); places = l.places() } }; busy = false; version++; r.exceptionOrNull()?.let { if (it is CancellationException) throw it; context.say(it.plain()) } ?: done?.let(context::say) } }
    LaunchedEffect(link) { val l = link ?: return@LaunchedEffect; runCatching { withContext(Dispatchers.IO) { places = l.places(); follow = l.follow() } }.onFailure { if (it is CancellationException) throw it; context.say(it.plain()) } }
    /** Vai ate la; so fotografa depois de chegar e se ninguem mexeu na camera no caminho. */
    fun go(id: Int, photo: Boolean = !placePhoto(context, cam.id, id).exists()) { val l = link ?: return; trip?.cancel(); going = id; Keeper.park(context, cam.id, id != Camera.HOME); val at = System.currentTimeMillis()
        trip = scope.launch { try { withContext(Dispatchers.IO) { l.goToPlace(id) }; delay(6000); if (photo && moved() < at) { withContext(Dispatchers.IO) { shoot(context, cam.id, id, l) }; version++ } } catch (e: CancellationException) { throw e } catch (e: Exception) { context.say(e.plain()) } finally { if (going == id) going = null } } }

    val home = places?.find { it.id == Camera.HOME }
    // As de 200 em diante sao de uso interno da camera e o iCSee tambem nao mostra.
    val others = places?.filter { it.id < Camera.HOME } ?: emptyList()
    Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(12.dp)) {
        if (places == null) Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) { CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp); Text("Lendo as posi\u00e7\u00f5es da c\u00e2mera", color = Moss, fontSize = 13.sp) }
        else {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), Arrangement.spacedBy(10.dp)) {
                home?.let { PlaceCard(context, cam.id, it, "Principal", version, going == it.id, { go(it.id) }) { menu = it } }
                others.forEach { p -> PlaceCard(context, cam.id, p, p.name.ifEmpty { "Posi\u00e7\u00e3o ${p.id}" }, version, going == p.id, { go(p.id) }) { menu = p } }
            }
            Column(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
                Chip("Salvar esta vis\u00e3o com um nome", icon = Icons.Rounded.AddLocationAlt, enabled = link != null && !busy, modifier = Modifier.fillMaxWidth()) { val used = places!!.map { it.id }.toSet(); naming = Place((1 until Camera.HOME).first { it !in used }, "") }
                Chip("Tornar esta a principal", icon = Icons.Rounded.Home, enabled = link != null && !busy, modifier = Modifier.fillMaxWidth()) {
                    sure = "O que a c\u00e2mera v\u00ea agora vira a posi\u00e7\u00e3o principal, no lugar da anterior. \u00c9 para ela que a c\u00e2mera volta depois de seguir algu\u00e9m." to { trip?.cancel(); work("Posi\u00e7\u00e3o principal definida") { l -> l.savePlace(Camera.HOME); shoot(context, cam.id, Camera.HOME, l, true); Keeper.park(context, cam.id, false) } } }
            }
            val kept = remember(version, places) { places!!.filter { Keeper.has(context, cam.id, it.id) }.sortedByDescending { it.id == Camera.HOME } }
            var steady by remember(version) { mutableStateOf(Keeper.isOn(context, cam.id)) }; var fixing by remember { mutableStateOf<String?>(null) }
            if (kept.none { it.id == Camera.HOME }) Text("Para o app manter a principal no lugar, aponte a c\u00e2mera e toque em Tornar esta a principal. Ele guarda a foto e corrige se a c\u00e2mera se perder.", color = Moss, fontSize = 13.sp)
            else Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { steady = !steady; Keeper.set(context, cam.id, steady) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("Manter a principal no lugar"); Text("Confere pela foto e corrige se a c\u00e2mera se perder", color = Moss, fontSize = 13.sp) }; Switch(steady, { steady = it; Keeper.set(context, cam.id, it) }) }
            if (kept.isNotEmpty()) Chip(fixing ?: "Realinhar pelas fotos", icon = Icons.Rounded.CenterFocusStrong, enabled = link != null && !busy, modifier = Modifier.fillMaxWidth()) {
                val l = link ?: return@Chip; trip?.cancel(); busy = true
                scope.launch { try {
                    var moved = 0; val lost = ArrayList<String>()
                    for (p in kept) { val n = if (p.id == Camera.HOME) "Principal" else p.name.ifEmpty { "Posi\u00e7\u00e3o ${p.id}" }; fixing = "Conferindo: $n"
                        val job = coroutineContext[Job]!!; val r = withContext(Dispatchers.IO) { Keeper.realign(context, cam.id, l, p.id) { !job.isActive } }
                        if (r.end == Realign.End.FIXED) moved++; if (r.end == Realign.End.LOST) lost += n }
                    if (kept.last().id != Camera.HOME && kept.any { it.id == Camera.HOME }) withContext(Dispatchers.IO) { l.goToPlace(Camera.HOME) }
                    Keeper.park(context, cam.id, false); context.say(when { lost.isNotEmpty() -> "N\u00e3o reconheci: ${lost.joinToString()}. Tente de dia ou salve de novo"; moved > 0 -> "Posi\u00e7\u00f5es corrigidas: $moved"; else -> "Tudo no lugar" })
                } catch (e: CancellationException) { throw e } catch (e: Exception) { context.say(e.plain()) } finally { busy = false; fixing = null } } }
        }
        follow?.let { f ->
            fun put(n: Follow) { val l = link ?: return; if (busy) return; busy = true; scope.launch { runCatching { withContext(Dispatchers.IO) { l.setFollow(n) } }.onSuccess { follow = it }.onFailure { if (it is CancellationException) throw it; context.say(it.plain()) }; busy = false } }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(enabled = !busy) { put(f.copy(on = !f.on)) }.padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text("Seguir quem se move"); Text("A c\u00e2mera gira sozinha atr\u00e1s de pessoas", color = Moss, fontSize = 13.sp) }; Switch(f.on, { put(f.copy(on = it)) }, enabled = !busy) }
            if (f.on) {
                Text("Minutos at\u00e9 voltar para a principal, depois de seguir algu\u00e9m", color = Moss, fontSize = 13.sp)
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { (listOf(60, 180, 300, 600) + f.backAfter).distinct().sorted().forEach { s -> Chip(if (s % 60 == 0) "${s / 60}" else "$s s", f.backAfter == s, !busy, Modifier.weight(1f)) { put(f.copy(backAfter = s)) } } }
                Text("Sensibilidade", color = Moss, fontSize = 13.sp)
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) { listOf("Baixa", "M\u00e9dia", "Alta").forEachIndexed { i, t -> Chip(t, f.sense == i, !busy, Modifier.weight(1f)) { put(f.copy(sense = i)) } } }
                Text("Quando voc\u00ea mesmo gira a c\u00e2mera, ela fica onde voc\u00ea deixou. Toque em Principal para voltar.", color = Moss, fontSize = 13.sp)
            }
        }
        Chip("\u00c1reas de invas\u00e3o e passagem", icon = Icons.Rounded.Fence, modifier = Modifier.fillMaxWidth(), click = areas)
    }

    menu?.let { p -> val main = p.id == Camera.HOME; val title = if (main) "Posi\u00e7\u00e3o principal" else p.name.ifEmpty { "Posi\u00e7\u00e3o ${p.id}" }
        AlertDialog({ menu = null }, confirmButton = { TextButton({ menu = null }) { Text("Fechar") } }, title = { Text(title) }, text = { Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!main) Chip("Mudar o nome", icon = Icons.Rounded.Edit, modifier = Modifier.fillMaxWidth()) { menu = null; naming = p }
            Chip("Ir e atualizar a foto", icon = Icons.Rounded.PhotoCamera, modifier = Modifier.fillMaxWidth()) { menu = null; go(p.id, true) }
            if (!main) Chip("Trocar pela vis\u00e3o de agora", icon = Icons.Rounded.SwapHoriz, modifier = Modifier.fillMaxWidth()) { menu = null; sure = "\"$title\" passa a apontar para o que a c\u00e2mera v\u00ea agora. A posi\u00e7\u00e3o antiga se perde, tamb\u00e9m no iCSee." to { trip?.cancel(); work("Posi\u00e7\u00e3o trocada") { l -> l.savePlace(p.id, p.name.ifEmpty { null }); shoot(context, cam.id, p.id, l, true) } } }
            if (!main) Chip("Apagar", icon = Icons.Rounded.Delete, modifier = Modifier.fillMaxWidth()) { menu = null; sure = "Apagar \"$title\" da c\u00e2mera? Ela some tamb\u00e9m do iCSee." to { work("Posi\u00e7\u00e3o apagada") { l -> l.erasePlace(p.id); placePhoto(context, cam.id, p.id).delete(); Keeper.forget(context, cam.id, p.id) } } }
        } }) }
    sure?.let { (text, act) -> AlertDialog({ sure = null }, confirmButton = { TextButton({ sure = null; act() }) { Text("Confirmar") } }, dismissButton = { TextButton({ sure = null }) { Text("Cancelar") } }, text = { Text(text) }) }
    naming?.let { p -> val new = places?.none { it.id == p.id } == true; var name by remember(p) { mutableStateOf(p.name) }
        AlertDialog({ naming = null }, confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { val n = name.trim(); naming = null; if (new) trip?.cancel(); work(if (new) "Posi\u00e7\u00e3o salva" else null) { l -> if (new) { l.savePlace(p.id, n); shoot(context, cam.id, p.id, l, true) } else l.namePlace(p.id, n) } }) { Text("Salvar") } },
            dismissButton = { TextButton({ naming = null }) { Text("Cancelar") } }, title = { Text(if (new) "Nova posi\u00e7\u00e3o" else "Mudar o nome") }, text = { OutlinedTextField(name, { name = it.take(24) }, Modifier.fillMaxWidth(), label = { Text("Nome") }, placeholder = { Text("Port\u00e3o, porta, lateral\u2026") }, singleLine = true) }) }
}

@Composable private fun PlaceCard(context: Context, cam: String, p: Place, name: String, version: Int, going: Boolean, go: () -> Unit, more: () -> Unit) {
    val photo by produceState<ImageBitmap?>(null, p.id, version) { value = withContext(Dispatchers.IO) { runCatching { BitmapFactory.decodeFile(placePhoto(context, cam, p.id).path)?.asImageBitmap() }.getOrNull() } }
    val main = p.id == Camera.HOME
    Column(Modifier.width(148.dp).clip(RoundedCornerShape(14.dp)).background(Panel).then(if (going) Modifier.border(2.dp, Lamp, RoundedCornerShape(14.dp)) else Modifier).clickable(onClickLabel = "Ir para $name", onClick = go)) {
        Box(Modifier.fillMaxWidth().height(83.dp).background(Night), Alignment.Center) {
            photo?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: Text("Toque para ir\ne tirar a foto", color = Moss, fontSize = 12.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            if (going) CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
        }
        Row(Modifier.fillMaxWidth().padding(start = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            if (main) { Icon(Icons.Rounded.Home, null, Modifier.size(16.dp), tint = Lamp); Spacer(Modifier.width(4.dp)) }
            Text(name, Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconButton(more, Modifier.size(44.dp)) { Icon(Icons.Rounded.MoreVert, "Op\u00e7\u00f5es de $name", tint = Moss) }
        }
    }
}
