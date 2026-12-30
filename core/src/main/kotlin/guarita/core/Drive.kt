package guarita.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.LocalDateTime

/** Uma copia no Google Drive. [cam] e um resumo, nunca o numero de serie. */
data class Copy(val id: String, val cam: String, val begin: LocalDateTime, val seconds: Long, val bytes: Long, val person: Boolean,
    /** Recortes da camera que esta copia representa; o video pode ser menor, sem o tempo vazio. */
    val from: LocalDateTime = begin, val to: LocalDateTime = begin.plusSeconds(seconds)) { val key get() = Backup.key(cam, begin) }

object Backup {
    const val GB = 1_000_000_000L
    /** Folga que fica para o Gmail e as Fotos, que dividem o mesmo espaco. */
    const val SPARE = GB
    class Plan(val drop: List<Copy>, val send: List<Clip>)
    fun key(cam: String, begin: LocalDateTime) = "$cam ${begin.format(Camera.STAMP)}"
    /** Folga quando a pessoa ja estava na imagem no comeco do recorte, ou ainda estava no fim: a cena foi cortada. */
    const val BEFORE = 15L; const val AFTER = 30L
    private const val LONGEST = 240L // 4 min: baixar mais que isso de uma vez quase sempre e interrompido por um aviso
    const val RATE = 170_000L // bytes por segundo da gravacao seguida, medido na camera
    /** Segundos do recorte em que a pessoa aparece pela primeira e pela ultima vez. */
    data class Presence(val first: Long, val last: Long)
    /** Trecho a guardar, com uma ou mais cenas proximas. */
    class Scene(val from: LocalDateTime, val to: LocalDateTime, val clips: List<Clip>)
    /** Chegada e saida dentro do recorte: pouca folga, e o tempo sem ninguem fica de fora. */
    fun window(c: Clip, p: Presence): Pair<LocalDateTime, LocalDateTime> =
        (if (p.first <= 2) c.begin.minusSeconds(BEFORE) else c.begin.plusSeconds(p.first - 5)) to (if (p.last >= c.seconds - 3) c.end.plusSeconds(AFTER) else c.begin.plusSeconds(p.last + 10))
    /** Junta a [last] as cenas anteriores com pessoa cujos trechos se encostam. [older]: da mais nova para a mais antiga. */
    fun scene(last: Clip, seen: Presence, older: List<Clip>, person: (Clip) -> Presence?): Scene {
        var (from, to) = window(last, seen); val all = arrayListOf(last)
        for (c in older) { if (c.end.plusSeconds(AFTER) < from) break
            val w = window(c, person(c) ?: continue); if (w.second < from) break
            if (java.time.Duration.between(minOf(from, w.first), to).seconds > LONGEST) break
            all += c; from = minOf(from, w.first); to = maxOf(to, w.second) }
        return Scene(from, to, all)
    }
    /** A cena [c] ja foi guardada em alguma copia. */
    fun covered(kept: List<Copy>, cam: String, c: Clip) = kept.any { it.cam == cam && it.from <= c.begin.plusSeconds(1) && it.to >= c.end.minusSeconds(1) }
    /** Quanto o app pode ocupar: o que a pessoa escolheu, sem nunca encher a conta. [free] nulo = conta sem limite. */
    fun room(chosen: Long, used: Long, free: Long?) = if (free == null) chosen else minOf(chosen, used + free - SPARE).coerceAtLeast(0)
    /**
     * Junta o que ja esta no Drive com o que falta e fica com os mais novos que couberem em [cap].
     * Assim nada sobe para ser apagado em seguida, e o mais recente, que mais importa se levarem a camera, sobe primeiro.
     */
    fun plan(kept: List<Copy>, cam: String, waiting: List<Clip>, cap: Long, size: (Clip) -> Long = { it.bytes }): Plan {
        val drop = ArrayList<Copy>(); val send = ArrayList<Clip>(); var sum = 0L; var full = false
        val all: List<Pair<LocalDateTime, Any>> = kept.map { it.begin to it } + waiting.filter { !covered(kept, cam, it) }.map { it.begin to it }
        for ((_, x) in all.sortedByDescending { it.first }) {
            val size = if (x is Copy) x.bytes else size(x as Clip)
            if (!full && sum + size > cap) full = true
            if (!full) { sum += size; if (x is Clip) send += x } else if (x is Copy) drop += x
        }
        return Plan(drop.reversed(), send)
    }
    /** O que apagar para caber um video de [size] bytes de [begin]: so copias mais antigas que ele, da mais antiga em diante. Nulo: nao cabe. */
    fun makeRoom(kept: List<Copy>, begin: LocalDateTime, size: Long, cap: Long): List<Copy>? {
        var over = kept.sumOf { it.bytes } + size - cap; val drop = ArrayList<Copy>()
        for (x in kept.sortedBy { it.begin }) { if (over <= 0) break; if (x.begin >= begin) return null; drop += x; over -= x.bytes }
        return drop.takeIf { over <= 0 }
    }
}

/** O minimo do Google Drive. O acesso pedido so enxerga arquivos criados por este app. Bloqueia. */
class Drive(private val token: String, private val base: String = "https://www.googleapis.com") {
    class Refused(val code: Int, val reason: String) : java.io.IOException("Drive $code $reason")
    class Account(val email: String, val free: Long?)

    private fun open(method: String, url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
        requestMethod = method; connectTimeout = 15_000; readTimeout = 60_000; setRequestProperty("Authorization", "Bearer $token") }
    private fun HttpURLConnection.checked() = also { if (responseCode !in 200..299) {
        val text = runCatching { errorStream?.use { it.readBytes().decodeToString() } }.getOrNull().orEmpty()
        val reason = runCatching { JSONObject(text).getJSONObject("error").getJSONArray("errors").getJSONObject(0).getString("reason") }.getOrDefault("")
        disconnect(); throw Refused(responseCode, reason) } }
    private fun HttpURLConnection.json() = checked().inputStream.use { JSONObject(it.readBytes().decodeToString().ifBlank { "{}" }) }
    private fun HttpURLConnection.send(body: JSONObject) = apply { doOutput = true; setRequestProperty("Content-Type", "application/json; charset=UTF-8"); outputStream.use { it.write(body.toString().toByteArray()) } }
    private fun q(s: String) = URLEncoder.encode(s, "UTF-8")

    fun account(): Account = open("GET", "$base/drive/v3/about?fields=${q("user(emailAddress),storageQuota(limit,usage)")}").json().let { r ->
        val s = r.optJSONObject("storageQuota"); val limit = s?.optString("limit")?.toLongOrNull()
        Account(r.optJSONObject("user")?.optString("emailAddress").orEmpty(), limit?.let { (it - (s.optString("usage").toLongOrNull() ?: 0)).coerceAtLeast(0) }) }

    private fun rows(query: String): List<JSONObject> { val all = ArrayList<JSONObject>(); var page = ""
        do { val r = open("GET", "$base/drive/v3/files?pageSize=1000&spaces=drive&q=${q(query)}&fields=${q("nextPageToken,files(id,size,appProperties)")}" + if (page.isEmpty()) "" else "&pageToken=${q(page)}").json()
            r.optJSONArray("files")?.let { a -> for (i in 0 until a.length()) all += a.getJSONObject(i) }; page = r.optString("nextPageToken")
        } while (page.isNotEmpty()); return all }

    private fun stamp(p: JSONObject, name: String) = p.optString(name).takeIf { it.isNotEmpty() }?.let { LocalDateTime.parse(it, Camera.STAMP) }
    fun copies(): List<Copy> = rows("appProperties has { key='guarita' and value='video' } and trashed=false").mapNotNull { f -> runCatching { val p = f.getJSONObject("appProperties")
        val at = stamp(p, "inicio")!!
        Copy(f.getString("id"), p.getString("camera"), at, p.getString("segundos").toLong(), f.getString("size").toLong(), p.optString("pessoa") == "1", stamp(p, "de") ?: at, stamp(p, "ate") ?: at.plusSeconds(p.getString("segundos").toLong())) }.getOrNull() }.sortedByDescending { it.begin }

    /** Pasta "Guarita" no Drive; cria na primeira vez. */
    fun folder(): String = rows("appProperties has { key='guarita' and value='pasta' } and trashed=false").firstOrNull()?.getString("id")
        ?: open("POST", "$base/drive/v3/files?fields=id").send(JSONObject().put("name", "Guarita").put("mimeType", "application/vnd.google-apps.folder").put("appProperties", JSONObject().put("guarita", "pasta"))).json().getString("id")

    fun send(video: File, folder: String, name: String, cam: String, begin: LocalDateTime, seconds: Long, person: Boolean, from: LocalDateTime = begin, to: LocalDateTime = begin.plusSeconds(seconds)): Copy {
        val about = JSONObject().put("name", name).put("parents", JSONArray().put(folder)).put("mimeType", "video/mp4").put("appProperties",
            JSONObject().put("guarita", "video").put("camera", cam).put("inicio", begin.format(Camera.STAMP)).put("segundos", "$seconds").put("pessoa", if (person) "1" else "0").put("de", from.format(Camera.STAMP)).put("ate", to.format(Camera.STAMP)))
        val start = open("POST", "$base/upload/drive/v3/files?uploadType=resumable&fields=id,size").apply { setRequestProperty("X-Upload-Content-Type", "video/mp4"); setRequestProperty("X-Upload-Content-Length", "${video.length()}") }.send(about).checked()
        val where = start.getHeaderField("Location") ?: throw Refused(0, "semEndereco"); start.disconnect()
        val r = open("PUT", where).apply { doOutput = true; readTimeout = 180_000; setRequestProperty("Content-Type", "video/mp4"); setFixedLengthStreamingMode(video.length()) }
        video.inputStream().use { i -> r.outputStream.use { i.copyTo(it, 65536) } }
        val got = r.json(); val size = got.optString("size").toLongOrNull() ?: video.length()
        // Chegou cortado: apaga e deixa para a proxima rodada.
        if (size != video.length()) { runCatching { drop(got.getString("id")) }; throw Refused(0, "incompleto") }
        return Copy(got.getString("id"), cam, begin, seconds, size, person, from, to)
    }

    /** Apaga de vez: na lixeira o arquivo continuaria ocupando o espaco da conta. */
    fun drop(id: String) { try { open("DELETE", "$base/drive/v3/files/${q(id)}").checked().disconnect() } catch (e: Refused) { if (e.code != 404) throw e } }

    /** [sink] devolve false para cancelar. */
    fun fetch(id: String, sink: (ByteArray, Int) -> Boolean): Boolean { val r = open("GET", "$base/drive/v3/files/${q(id)}?alt=media").checked()
        try { r.inputStream.use { i: InputStream -> val b = ByteArray(65536); while (true) { val n = i.read(b); if (n < 0) return true; if (!sink(b, n)) return false } } } finally { r.disconnect() } }
}
