package guarita.core

import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.*

class CoreTest {
    private val serial = "abcdef0123456789"
    private fun rv(c: RemoteCamera) = Rendezvous("127.0.0.1", c.port, c.port, c.port, true)
    private fun waitFor(what: String, ms: Long = 8000, ok: () -> Boolean) { val l = System.currentTimeMillis() + ms; while (!ok()) { if (System.currentTimeMillis() > l) fail("nao aconteceu: $what"); Thread.sleep(10) } }

    /** Percorre todas as funcoes do app contra a camera simulada. */
    private fun everything(link: Link, brain: () -> Brain) = Camera(link).use { cam ->
        val got = CopyOnWriteArrayList<Sample>(); val alerts = CopyOnWriteArrayList<Alert>()
        cam.onSample = { got += it }; cam.onAlert = { alerts += it }
        cam.login("admin", "segredo")
        cam.startLive(high = false); waitFor("video e audio") { got.size == 4 }
        val v = got[0] as VideoSample
        assertEquals(Codec.H265, v.codec); assertTrue(v.key); assertEquals(60_000, v.data.size); assertEquals(1280, v.width); assertEquals(20, v.fps)
        assertTrue(v.data.withIndex().all { (i, b) -> b == (i % 251).toByte() }, "video corrompido")
        assertTrue(got[1] is AudioSample); assertFalse((got[2] as VideoSample).key)
        assertEquals("Extra", brain().seen.last { it.first == 1410 }.second!!.getJSONObject("OPMonitor").getJSONObject("Parameter").getString("StreamType"))
        cam.startLive(high = true); waitFor("troca de qualidade") { got.size >= 8 }
        cam.move(Move.LEFT); cam.stopMoving(Move.LEFT); cam.goToPlace(2)
        cam.startTalking(); repeat(10) { n -> cam.say(ByteArray(320) { n.toByte() }) }; cam.stopTalking()
        waitFor("fala") { brain().heard.size == 10 }
        assertEquals((0..9).toList(), brain().heard.map { it[8].toInt() })
        val ptz = brain().seen.filter { it.first == 1400 }.map { it.second!!.getJSONObject("OPPTZControl").getJSONObject("Parameter").getInt("Preset") }
        assertEquals(listOf(65535, -1, 2), ptz)
        cam.watchAlerts(); waitFor("alerta") { alerts.size == 1 }; assertEquals("HumanDetect", alerts[0].kind)
        repeat(2) { cam.picture().let { p -> assertEquals(45_004, p.size); assertEquals(0xD9.toByte(), p.last()) } }
        val clip = cam.clips(LocalDate.of(2026, 12, 25)).single(); assertEquals(600, clip.seconds); assertEquals(1024L * 1024, clip.bytes)
        val t = clip.begin; cam.stretch(t.minusSeconds(30), t.plusSeconds(90)).single().let { assertEquals(t to t.plusSeconds(90), it.begin to it.end) }; assertTrue(cam.cut(listOf(clip), clip.end, clip.end.plusMinutes(3)).isEmpty())
        var total = 0; cam.download(clip) { total += it.size; true }; assertEquals(320_000, total)
        // cancelar no meio nao pode sujar o arquivo seguinte, e a conexao serve para varios
        var n = 0; cam.download(clip) { n += it.size; false }; assertTrue(n in 1 until 320_000)
        val again = java.io.ByteArrayOutputStream(); cam.download(clip) { again.write(it); true }
        assertEquals(320_000, again.size()); assertEquals(0, again.toByteArray()[0].toInt())
    }
    @Test fun wifi() = TcpCamera().use { c -> everything(TcpLink("127.0.0.1", c.port)) { c.brain } }
    @Test fun remotoDireto() = RemoteCamera(serial).use { c -> val l = RemoteLink(serial, rv(c)); assertFalse(l.relayed); everything(l) { c.brain } }
    @Test fun remotoComPerdaDePacotes() = RemoteCamera(serial, loss = 0.15).use { c -> everything(RemoteLink(serial, rv(c))) { c.brain } }
    @Test fun remotoPorRetransmissor() = RemoteCamera(serial, direct = false).use { c -> val l = RemoteLink(serial, rv(c)); assertTrue(l.relayed); assertTrue(c.joined); everything(l) { c.brain } }
    @Test fun trocaDeSenha() = RemoteCamera(serial).use { c ->
        c.brain.accepts = passwordDigest("")            // camera em "conexao sem senha"
        RemoteLink(serial, rv(c)).let { l -> Camera(l).use { cam ->
            cam.login("admin", "")                       // entra sem senha, como em casa
            assertEquals(100, cam.setPassword("NovaSenha2024"))
        } }
        // a camera agora exige a senha nova: a vazia (antiga) deixou de valer
        assertEquals(passwordDigest("NovaSenha2024"), c.brain.accepts)
        assertNotEquals(passwordDigest(""), c.brain.accepts)
    }
    @Test fun senhaErrada() { TcpCamera().use { c -> Camera(TcpLink("127.0.0.1", c.port)).use { assertEquals(Failure.WRONG_LOGIN, assertFailsWith<CameraException> { it.login("admin", "x") }.failure) } } }
    @Test fun cameraDesligada() { RemoteCamera(serial).use { c -> assertEquals(Failure.OFFLINE, assertFailsWith<CameraException> { RemoteLink("ffffffffffffffff", rv(c)) }.failure) } }
    @Test fun respostaForjadaNaoAlcancaRedeLocal() { RemoteCamera(serial).use { c -> assertFailsWith<CameraException> { RemoteLink(serial, Rendezvous("127.0.0.1", c.port, c.port, c.port, false)) } } }
    @Test fun quedaAvisa() { TcpCamera().use { c -> Camera(TcpLink("127.0.0.1", c.port)).use { cam -> val l = CountDownLatch(1); cam.onLost = { l.countDown() }
        cam.login("admin", "segredo"); c.dropAll(); assertTrue(l.await(5, TimeUnit.SECONDS)) } } }
    @Test fun senhaVaziaConhecida() = assertEquals("tlJwpbo6", passwordDigest(""))
    @Test fun audioIdaEVolta() { for (s in -32000..32000 step 37) { val d = Alaw.decode(byteArrayOf(Alaw.encode(s.toShort())))[0].toInt(); assertTrue(abs(d - s) <= maxOf(16, abs(s) / 16), "$s virou $d") }; assertEquals(0xD5.toByte(), Alaw.encode(0)) }
    @Test fun midiaPicadaEComLixo() { val all = byteArrayOf(9, 9, 0, 0, 1, 5) + Brain.key(500) + Brain.audio + Brain.delta(90); for (n in listOf(1, 7, 333)) { val p = MediaParser(); val o = ArrayList<Sample>(); all.toList().chunked(n).forEach { p.feed(it.toByteArray()) { s -> o += s } }; assertEquals(listOf(500, 320, 90), o.map { it.data.size }) } }
    /** SPS da camera de verdade: o cabecalho dela diz 256 de largura. */
    @Test fun tamanhoRealDoVideo() { val sps = "4201010160000003000003000003000003003fa00120200511fe72eaf04b82".chunked(2).map { it.toInt(16).toByte() }.toByteArray(); assertEquals(2304 to 1296, Nal.size(Codec.H265, byteArrayOf(0, 0, 0, 1) + sps)) }
    @Test fun parametrosDoCodec() { val m = byteArrayOf(0, 0, 0, 1); val k = m + byteArrayOf(0x67, 1, 2) + m + byteArrayOf(0x68, 3) + m + byteArrayOf(0x65, 9); assertEquals(listOf((m + byteArrayOf(0x67, 1, 2)).toList(), (m + byteArrayOf(0x68, 3)).toList()), Nal.config(Codec.H264, k).map { it.toList() }) }
    @Test fun posicoesENomes() { TcpCamera().use { c -> Camera(TcpLink("127.0.0.1", c.port)).use { cam -> cam.login("admin", "segredo")
        assertEquals(listOf(Place(2, "frente"), Place(100, "Posi\u00e7\u00e3o100")), cam.places())
        cam.savePlace(3, "Port\u00e3o"); assertEquals(Place(3, "Port\u00e3o"), cam.places()[1]); cam.namePlace(2, "Rua"); cam.erasePlace(3)
        assertEquals(listOf("Rua", "Posi\u00e7\u00e3o100"), cam.places().map { it.name }); assertFailsWith<IllegalArgumentException> { cam.erasePlace(Camera.HOME) }
        assertEquals(Follow(true, 300, 2), cam.follow()); assertEquals(Follow(false, 60, 1), cam.setFollow(Follow(false, 60, 1))); assertEquals(7, c.brain.track.getInt("Outro")) } } }
    @Test fun areas() {
        val street = Zone("Cal\u00e7ada", true, listOf(Spot(0f, 0f), Spot(1f, 0f), Spot(1f, .3f), Spot(0f, .5f))); val yard = Zone("Quintal", false, listOf(Spot(0f, .5f), Spot(1f, .3f), Spot(1f, 1f), Spot(0f, 1f))); val z = listOf(street, yard)
        assertEquals(z, Zone.read(Zone.write(z)))
        val out = Spot(.2f, .3f); val inn = Spot(.5f, .7f)
        assertEquals(Ground.CALM, ground(listOf(out), z)); assertEquals(Ground.INTRUDED, ground(listOf(inn), z)); assertEquals(Ground.INTRUDED, ground(listOf(out, inn), z)); assertEquals(Ground.INTRUDED, ground(listOf(null, inn), z))
        assertEquals(Ground.UNKNOWN, ground(listOf(out, null), z)); assertEquals(Ground.UNKNOWN, ground(emptyList(), z)); assertEquals(Ground.UNKNOWN, ground(listOf(Spot(1.2f, .1f)), z)); assertEquals(Ground.UNKNOWN, ground(listOf(out), emptyList()))
        assertEquals(Ground.INTRUDED, ground(listOf(out), listOf(street, street.copy(calm = false)))); 
        assertEquals(Ground.UNKNOWN, ground(listOf(Spot(.5f, .38f)), z)) // colado na divisa
        fun f(b: Body, vararg v: Body) = feet(b, 16f / 9, v.toList(), z) { it }
        val stand = Body(.5f, .5f, .5625f, .75f); assertEquals(Spot(.53125f, .75f), f(stand)); assertNull(f(Body(.5f, .75f, .5625f, .99f))) // pe fora da foto
        assertNull(f(Body(.5f, .5f, .625f, .75f))) // so metade do corpo, atras da moto
        val calmMan = Body(.3f, .05f, .34f, .25f); assertNotNull(f(calmMan)); assertNull(f(calmMan, Body(.2f, .2f, .6f, .7f))) // carro na garagem
        assertNotNull(f(calmMan, Body(.2f, .1f, .5f, .3f))) // carro na rua
    }
    /** Pes medidos em fotos reais, em pixels de 800x448: alguem parado e quem so passou. */
    @Test fun paradoNoPortao() {
        val z = listOf(Zone("Cal\u00e7ada", true, listOf(Spot(0f, 0f), Spot(1f, 0f), Spot(.75f, .25f), Spot(0f, .52f))), Zone("Quintal", false, listOf(Spot(0f, .56f), Spot(.8f, .27f), Spot(1f, 1f), Spot(0f, 1f))))
        fun run(vararg seen: Triple<Int, Int, Int>): Int? { val l = Loiter(); return seen.firstOrNull { (t, x, y) -> l.see(t * 1000L, listOf(Spot(x / 800f, y / 448f)), z) }?.first }
        assertEquals(25, run(Triple(5, 126, 134), Triple(9, 113, 138), Triple(16, 137, 139), Triple(25, 122, 153), Triple(27, 118, 153)))
        assertNull(run(Triple(0, 90, 74), Triple(8, 90, 74), Triple(16, 90, 74), Triple(24, 90, 74))) // do outro lado da rua
        assertNull(run(*(0..30 step 2).map { Triple(it, 80 + it * 15, 180 - it * 3) }.toTypedArray())) // caminhando
        assertNull(run(Triple(0, 126, 134), Triple(8, 126, 134), Triple(30, 126, 134))) // saiu e voltou
        val l = Loiter(); l.see(0, listOf(Spot(.15f, .32f)), z); assertTrue(l.watching(9_000)); assertFalse(l.watching(11_000))
        assertFalse(Loiter().see(0, listOf(Spot(.15f, .32f)), emptyList()))
    }

    /** Camera simulada: perdeu a conta dos passos por [slip], tem folga na engrenagem e so reconhece a foto com sobra em comum. */
    private class Slipped(slip: Float, val tilt: Float = 0f, val turned: Boolean = false, val sees: Float = .55f) {
        var x = slip; var y = tilt; private val at = slip; private var play = 0f; var homes = 0; var pushes = 0
        fun home() { homes++; x = at; y = tilt; play = 0f }
        fun push(m: Move, speed: Int, ms: Long) { pushes++; val f = if (turned) -1 else 1; val step = if (speed == 1) .024f else .044f + ms / 1000f * .15f
            when (m) { Move.RIGHT -> x += f * step; Move.LEFT -> x -= f * step; Move.UP -> y += .105f * if (speed == 1) 1 else 2; Move.DOWN -> y -= .105f * if (speed == 1) 1 else 2; else -> {} } }
        fun gap() = if (abs(x) > sees || abs(y) > .6f) null else Gap(x, y)
        fun run(search: Boolean = true) = Realign(::gap, ::push, ::home).run(search)
    }
    @Test fun realinhaPelaFoto() {
        Slipped(.045f, .03f).let { assertEquals(Realign.End.FINE, it.run()); assertEquals(0, it.pushes) } // so folga: nao mexe
        for (turned in listOf(false, true)) for (slip in listOf(-.5f, -.17f, .09f, .3f, .52f)) for (tilt in listOf(0f, .2f, -.3f)) Slipped(slip, tilt, turned).let { c ->
            assertEquals(Realign.End.FIXED, c.run(), "$slip $tilt $turned"); assertTrue(abs(c.x) <= .07f && abs(c.y) <= .08f) }
        for (slip in listOf(-1.2f, 1.2f)) Slipped(slip).let { assertEquals(Realign.End.FIXED, it.run()); assertTrue(abs(it.x) <= .03f) } // reinicio repentino: precisa procurar
        Slipped(1.2f).let { assertEquals(Realign.End.LOST, it.run(false)); assertEquals(0, it.pushes) }
        Slipped(9f).let { assertEquals(Realign.End.LOST, it.run()); assertEquals(9f, it.x) } // nao achou: fica onde estava
    }
}
