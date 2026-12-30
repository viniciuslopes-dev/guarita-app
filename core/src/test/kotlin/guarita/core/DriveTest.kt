package guarita.core

import com.sun.net.httpserver.HttpServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.Assert.*
import java.io.File
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.time.LocalDateTime

class DriveTest {
    private val t0 = LocalDateTime.of(2026, 12, 20, 8, 0)
    private fun clip(h: Int, mb: Long) = Clip("/idea0/$h[M].h264", t0.plusHours(h.toLong()), t0.plusHours(h.toLong()).plusSeconds(20), mb)
    private fun copy(h: Int, size: Long, cam: String = "a") = Copy("id$h", cam, t0.plusHours(h.toLong()), 20, size, false)

    @Test fun apagaSoOsMaisAntigosQueNaoCabem() {
        val p = Backup.plan(listOf(copy(1, 40), copy(2, 40), copy(3, 40)), "a", listOf(clip(4, 30)), 120)
        assertEquals(listOf("id1"), p.drop.map { it.id }); assertEquals(1, p.send.size)
    }
    @Test fun naoEnviaOQueSeriaApagadoEmSeguida() {
        // O pendente antigo nao cabe: nem sobe, nem derruba os mais novos.
        val p = Backup.plan(listOf(copy(5, 60), copy(6, 60)), "a", listOf(clip(1, 30)), 130)
        assertTrue(p.drop.isEmpty()); assertTrue(p.send.isEmpty())
        // Depois do primeiro que nao coube, nenhum mais antigo passa na frente por ser menor.
        val s = Backup.plan(emptyList(), "a", listOf(clip(1, 5), clip(2, 90), clip(3, 50)), 100)
        assertEquals(listOf(3), s.send.map { it.begin.hour - 8 })
    }
    @Test fun rodadaSeguinteNaoFazNada() {
        val first = Backup.plan(emptyList(), "a", (1..10).map { clip(it, 20) }, 100); assertEquals(5, first.send.size); assertEquals(18, first.send.first().begin.hour)
        val kept = first.send.map { copy(it.begin.hour - 8, it.bytes) }
        val second = Backup.plan(kept, "a", (1..10).map { clip(it, 20) }, 100); assertTrue(second.drop.isEmpty()); assertTrue(second.send.isEmpty())
    }
    @Test fun outraCameraNaMesmaHoraNaoConfunde() = assertEquals(1, Backup.plan(listOf(copy(1, 10, "b")), "a", listOf(clip(1, 10)), 100).send.size)
    private fun at(s: Long, len: Long = 10) = Clip("/idea0/$s[M].h264", t0.plusSeconds(s), t0.plusSeconds(s + len), 1000)
    private fun p(a: Long, b: Long) = Backup.Presence(a, b)
    @Test fun margemSegueAPessoa() {
        val c = at(1000, 80)
        assertEquals("cortada dos dois lados", t0.plusSeconds(985) to t0.plusSeconds(1110), Backup.window(c, p(0, 80)))
        assertEquals("entra e sai dentro do recorte", t0.plusSeconds(1015) to t0.plusSeconds(1050), Backup.window(c, p(20, 40)))
    }
    @Test fun juntaCenasProximasSoComPessoa() {
        val s = Backup.scene(at(1000), p(0, 10), listOf(at(980), at(955), at(500))) { if (it.begin == t0.plusSeconds(980)) null else p(0, 10) }
        assertEquals("cachorro no meio nao entra na lista, mas a pessoa antes dele sim", 2, s.clips.size); assertEquals(t0.plusSeconds(940), s.from); assertEquals(t0.plusSeconds(1040), s.to)
    }
    @Test fun cenaLongaTemLimite() { val s = Backup.scene(at(5000), p(0, 10), (1..90).map { at(5000 - it * 20L) }) { p(0, 10) }; assertTrue(java.time.Duration.between(s.from, s.to).seconds in 200..240) }
    @Test fun cenaGuardadaNaoSobeDeNovo() {
        // Video enxuto (30 s) que representa um recorte de 100 s.
        val k = listOf(Copy("x", "a", t0.plusSeconds(1020), 30, 9, true, t0.plusSeconds(1000), t0.plusSeconds(1100)))
        assertTrue(Backup.covered(k, "a", at(1000, 100))); assertFalse(Backup.covered(k, "a", at(1095))); assertFalse(Backup.covered(k, "b", at(1000)))
        assertEquals(1, Backup.plan(k, "a", listOf(at(1000), at(2000)), 5000).send.size)
    }
    @Test fun soApagaOMaisAntigoEONecessario() {
        val k = listOf(Copy("c", "a", t0.plusSeconds(300), 10, 400, true), Copy("b", "a", t0.plusSeconds(200), 10, 400, true), Copy("a", "a", t0.plusSeconds(100), 10, 100, true))
        assertEquals(emptyList<String>(), Backup.makeRoom(k, t0.plusSeconds(400), 100, 1000)!!.map { it.id })
        assertEquals(listOf("a", "b"), Backup.makeRoom(k, t0.plusSeconds(400), 250, 1000)!!.map { it.id })
        assertNull("antigo nao derruba o mais novo", Backup.makeRoom(k, t0.plusSeconds(150), 300, 1000)); assertNull(Backup.makeRoom(k, t0.plusSeconds(400), 1001, 1000))
    }
    @Test fun respeitaOEspacoLivreDaConta() {
        val g = Backup.GB
        assertEquals(10 * g, Backup.room(10 * g, 0, null)); assertEquals(10 * g, Backup.room(10 * g, 2 * g, 12 * g))
        assertEquals(4 * g, Backup.room(10 * g, 2 * g, 3 * g)); assertEquals(0, Backup.room(10 * g, 0, g / 2))
    }

    /** Drive de mentira: guarda em memoria e responde como o de verdade, inclusive em paginas. */
    private class Fake : AutoCloseable {
        val files = LinkedHashMap<String, Pair<JSONObject, ByteArray>>(); val calls = ArrayList<String>(); private val open = HashMap<String, JSONObject>(); var next = 1; var cut = false; var refuse: Pair<Int, String>? = null
        private val s = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0); val url = "http://127.0.0.1:${s.address.port}"
        init { s.createContext("/") { x ->
            val path = x.requestURI.path; val query = x.requestURI.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }
            val body = x.requestBody.readBytes(); synchronized(calls) { calls += "${x.requestMethod} $path" }
            fun reply(code: Int, d: ByteArray) { x.sendResponseHeaders(code, if (d.isEmpty()) -1 else d.size.toLong()); if (d.isNotEmpty()) x.responseBody.write(d); x.close() }
            fun reply(o: JSONObject) = reply(200, o.toString().toByteArray())
            val no = refuse
            when {
                x.requestHeaders.getFirst("Authorization") != "Bearer ok" -> reply(401, "{}".toByteArray())
                no != null -> reply(no.first, JSONObject().put("error", JSONObject().put("errors", JSONArray().put(JSONObject().put("reason", no.second)))).toString().toByteArray())
                path.endsWith("/about") -> reply(JSONObject().put("user", JSONObject().put("emailAddress", "x@y")).put("storageQuota", JSONObject().put("limit", "15").put("usage", "4")))
                x.requestMethod == "GET" && path.endsWith("/files") -> { val kind = if ("'pasta'" in query["q"]!!) "pasta" else "video"
                    val hit = files.filterValues { it.first.getJSONObject("appProperties").getString("guarita") == kind }.entries.toList(); val from = query["pageToken"]?.toInt() ?: 0; val part = hit.drop(from).take(2)
                    reply(JSONObject().put("files", JSONArray(part.map { (k, v) -> JSONObject().put("id", k).put("size", "${v.second.size}").put("appProperties", v.first.getJSONObject("appProperties")) })).apply { if (from + 2 < hit.size) put("nextPageToken", "${from + 2}") }) }
                x.requestMethod == "POST" && path.startsWith("/upload") -> { val id = "f${next++}"; open[id] = JSONObject(String(body)); x.responseHeaders.add("Location", "$url/put/$id"); reply(200, ByteArray(0)) }
                x.requestMethod == "POST" -> { val id = "f${next++}"; files[id] = JSONObject(String(body)) to ByteArray(0); reply(JSONObject().put("id", id)) }
                x.requestMethod == "PUT" -> { val id = path.substringAfterLast('/'); val d = if (cut) body.copyOf(body.size / 2) else body; files[id] = open.remove(id)!! to d; reply(JSONObject().put("id", id).put("size", "${d.size}")) }
                x.requestMethod == "DELETE" -> reply(if (files.remove(path.substringAfterLast('/')) != null) 204 else 404, ByteArray(0))
                else -> files[path.substringAfterLast('/')]?.let { reply(200, it.second) } ?: reply(404, ByteArray(0))
            } }; s.start() }
        override fun close() = s.stop(0)
    }
    private fun video(n: Int) = File.createTempFile("video", ".mp4").apply { deleteOnExit(); writeBytes(ByteArray(n) { (it * 7).toByte() }) }

    @Test fun enviaListaBaixaEApaga() = Fake().use { f -> val d = Drive("ok", f.url)
        assertEquals(11L, d.account().free); val home = d.folder(); assertEquals("so uma pasta", home, d.folder())
        val v = video(200_000); for (h in 1..5) d.send(v, home, "v$h.mp4", "a", t0.plusHours(h.toLong()), 20, h == 3)
        val all = d.copies(); assertEquals("le todas as paginas", 5, all.size); assertEquals(t0.plusHours(5), all[0].begin); assertEquals(listOf(13 - 2), all.filter { it.person }.map { it.begin.hour }); assertEquals(200_000L, all[0].bytes); assertEquals(t0.plusHours(5), all[0].from)
        val out = java.io.ByteArrayOutputStream(); assertTrue(d.fetch(all[0].id) { b, n -> out.write(b, 0, n); true }); assertArrayEquals(v.readBytes(), out.toByteArray())
        d.drop(all.last().id); d.drop(all.last().id); assertEquals(4, d.copies().size)
    }
    @Test fun envioCortadoNaoFicaNoDrive() = Fake().use { f -> f.cut = true; val d = Drive("ok", f.url); val home = d.folder()
        assertEquals("incompleto", assertThrows(Drive.Refused::class.java) { d.send(video(5000), home, "v", "a", t0, 20, false) }.reason); assertTrue(d.copies().isEmpty()) }
    @Test fun contaOsMotivosDaRecusa() = Fake().use { f ->
        assertEquals(401, assertThrows(Drive.Refused::class.java) { Drive("velho", f.url).copies() }.code)
        f.refuse = 403 to "storageQuotaExceeded"; assertEquals("storageQuotaExceeded", assertThrows(Drive.Refused::class.java) { Drive("ok", f.url).folder() }.reason) }
}
