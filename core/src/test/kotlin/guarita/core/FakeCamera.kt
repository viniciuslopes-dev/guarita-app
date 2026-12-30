package guarita.core

import org.json.JSONArray
import org.json.JSONObject
import java.net.*
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** Camera simulada: fala o mesmo protocolo por TCP e pelo caminho remoto, com perda de pacotes opcional. */
class Brain(val send: (Frame) -> Unit) {
    private var claimed = false
    private var liveClaimed = false
    val places = java.util.Collections.synchronizedMap(LinkedHashMap<Int, String?>(mapOf(100 to "Posi\u00e7\u00e3o100", 2 to "frente")))
    @Volatile var track = JSONObject().put("Enable", 1).put("ReturnTime", 300).put("Sensitivity", 2).put("Outro", 7)
    @Volatile var accepts = passwordDigest("segredo")
    val seen = CopyOnWriteArrayList<Pair<Int, JSONObject?>>(); val heard = CopyOnWriteArrayList<ByteArray>()
    companion object {
        fun key(n: Int) = byteArrayOf(0, 0, 1, 0xFC.toByte(), 3, 20, 160.toByte(), 90, 0, 0, 0, 0) + ByteArray(4).also { it.put32(0, n) } + ByteArray(n) { (it % 251).toByte() }
        fun delta(n: Int) = byteArrayOf(0, 0, 1, 0xFD.toByte()) + ByteArray(4).also { it.put32(0, n) } + ByteArray(n) { 7 }
        val audio = byteArrayOf(0, 0, 1, 0xFA.toByte(), 0x0E, 2, 0x40, 1) + ByteArray(320) { 0xD5.toByte() }
    }
    fun on(f: Frame) {
        val j = if (f.command == 1432) null.also { heard += f.body } else JSONObject(String(f.body).trim { it <= ' ' })
        seen += f.command to j
        fun reply(cmd: Int, vararg p: Pair<String, Any>) = send(Frame(0x1B, f.sequence, cmd, (JSONObject().apply { put("Ret", 100); put("SessionID", "0x0000001B"); p.forEach { put(it.first, it.second) } }.toString() + "\n\u0000").toByteArray()))
        when (f.command) {
            1000 -> if (j!!.getString("PassWord") == accepts) reply(1001, "AliveInterval" to 20) else reply(1001, "Ret" to if (accepts.isEmpty() || j.getString("PassWord")==passwordDigest("")) 205 else 203)
            1042 -> { val n = j!!.getString("Name"); reply(1043, "Name" to n, n to if (n == "Uart.PTZPreset") JSONArray().put(JSONArray().apply { places.forEach { (id, name) -> put(JSONObject().put("Id", id).apply { name?.let { put("PresetName", it) } }) } }) else JSONObject(track.toString())) }
            1400 -> { val o = j!!.getJSONObject("OPPTZControl"); val p = o.getJSONObject("Parameter"); val id = p.getInt("Preset")
                when (o.getString("Command")) { "SetPreset" -> places.putIfAbsent(id, null); "SetPresetName" -> places[id] = p.getString("PresetName"); "ClearPreset" -> places.remove(id) }; reply(1401) }
            1040 -> if (j!!.has("Detect.DetectTrack")) { track = j.getJSONObject("Detect.DetectTrack"); reply(1041) } else { accepts = j.getJSONObject("ModifyPassword").getString("NewPassWord"); reply(1041) }
            1006 -> reply(1007); 1434 -> reply(1435); 1500 -> { reply(1501)
                send(Frame(0x1B, 0, 1504, """{"Name":"AlarmInfo","AlarmInfo":{"Channel":0,"Event":"HumanDetect","StartTime":"2026-12-26 10:00:00","Status":"Start"}}""".toByteArray())) }
            1413 -> { val extra = j!!.getJSONObject("OPMonitor").getJSONObject("Parameter").getString("StreamType") == "Extra1" // como a real: uma reserva por conexao
                if (extra || liveClaimed) reply(1414, "Ret" to 103) else { liveClaimed = true; reply(1414) } }
            1410 -> if (j!!.getJSONObject("OPMonitor").getString("Action") == "Start") {
                val all = key(60_000) + audio + delta(3000) + delta(2000)
                all.toList().chunked(8192).forEach { send(Frame(0x1B, 0, 1412, it.toByteArray())) }
            }
            1440 -> reply(1441, "OPFileQuery" to JSONArray().put(JSONObject().put("FileName", "/idea0/a.h264").put("BeginTime", "2026-12-25 08:00:00").put("EndTime", "2026-12-25 08:10:00").put("FileLength", "0x00000400")))
            1560 -> { val d = byteArrayOf(-1, 0xD8.toByte()) + ByteArray(45_000) { 5 } + byteArrayOf(-1, 0xD9.toByte()); send(Frame(0x1B, f.sequence, 1561, d)) }
            1424 -> if (claimed) reply(1425, "Ret" to 103) else { claimed = true; reply(1425) } // como a real: um Claim por conexao
            1420 -> if (j!!.getJSONObject("OPPlayBack").getString("Action") == "DownloadStart") { // a real nao responde 1421
                repeat(40) { send(Frame(0x1B, 0, 1426, ByteArray(8000) { b -> (b + it).toByte() })) }; send(Frame(0x1B, 0, 1426, ByteArray(0))) }
        }
    }
}

class TcpCamera : AutoCloseable {
    private val server = ServerSocket(0, 5, InetAddress.getLoopbackAddress()); val port get() = server.localPort
    @Volatile lateinit var brain: Brain; private val clients = CopyOnWriteArrayList<Socket>()
    fun dropAll() = clients.forEach { it.close() }
    init { Thread { runCatching { while (true) { val s = server.accept(); clients += s; val i = java.io.DataInputStream(s.getInputStream()); val o = s.getOutputStream()
        brain = Brain { synchronized(o) { o.write(it.encode()) } }
        Thread { runCatching { while (true) { val h = ByteArray(20); i.readFully(h); val b = ByteArray(h.i32(16)); i.readFully(b); brain.on(Frame.decode(h + b)) } } }.start() } } }.start() }
    override fun close() = server.close()
}

/** Um unico socket faz os papeis de servico de encontro, retransmissor e camera. */
class RemoteCamera(val serial: String, val loss: Double = 0.0, val direct: Boolean = true) : AutoCloseable {
    private val s = DatagramSocket(0, InetAddress.getByName("127.0.0.1")); private val dead = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
    val port get() = s.localPort; private val dice = Random(7)
    val pending = java.util.concurrent.ConcurrentSkipListMap<Int, ByteArray>(); private var out = 0; private var inn = 0
    private val early = HashMap<Int, ByteArray>(); private var part = ByteArray(0); @Volatile private var to: SocketAddress? = null; @Volatile var joined = false
    val brain = Brain { f -> synchronized(pending) { val raw = f.encode(); var at = 0
        while (at < raw.size) { val e = minOf(at + 1388, raw.size); val p = pkt(out, 2 or (if (at == 0) 4 else 0) or (if (e == raw.size) 8 else 0), raw.copyOfRange(at, e)); pending[out++] = p; tx(p); at = e } } }
    private fun pkt(q: Int, fl: Int, b: ByteArray) = ByteArray(24 + b.size).also { it.put16(0, 0x2012); it.put16(2, 0x07D3); it.put16(6, b.size + 12); "XMIP".toByteArray().copyInto(it, 12); it.put32(16, q); it[20] = 1; it[21] = fl.toByte(); b.copyInto(it, 24) }
    private fun tx(p: ByteArray) { if (synchronized(dice) { dice.nextDouble() } >= loss) runCatching { s.send(DatagramPacket(p, p.size, to)) } }
    init {
        Thread { while (!s.isClosed) { Thread.sleep(60); pending.values.take(200).forEach { tx(it) } } }.start()
        Thread { runCatching { val b = ByteArray(4096); while (true) { val p = DatagramPacket(b, b.size); s.receive(p); on(b.copyOf(p.length), p.socketAddress) } } }.start()
    }
    private fun on(m: ByteArray, from: SocketAddress) {
        fun back(fam: Int, k: Int, n: Int, f: (ByteArray) -> Unit = {}) = ByteArray(n).also { it.put16(0, fam); it.put16(2, k); f(it) }.let { s.send(DatagramPacket(it, it.size, from)) }
        when (m.u16(2)) {
            0x05F4 -> back(0x2014, 0x05F5, 32) { it.putText(4, "127.0.0.1", 20) }
            0xB000 -> back(0x2015, 0xB001, 140) { if (String(m, 4, m.size - 4) == serial) { it.put32(4, 1); it.putText(108, "127.0.0.1", 20); it.put32(128, port) } }
            0x03EA -> back(0x2012, 0x03EB, 8)
            0x03E8 -> back(0x2012, 0x03E9, 24) { it.putText(4, "127.0.0.1", 16); it.put32(20, (from as InetSocketAddress).port) }
            0x03EC -> back(0x2012, 0x03EC, 360) { it.put32(4, 77); it.putText(208, "127.0.0.1", 16); it.put16(224, if (direct) port else dead.localPort); it.put32(328, m.i32(4)); it.putText(332, "127.0.0.1", 16); it.put32(348, port) }
            0x0BB9 -> { joined = m.i32(208) == 77; back(0x2012, 0x0BBA, 4) }
            0x07D0 -> { to = from; back(0x2012, 0x07D0, 112) { it.putText(8, serial, 100); it.put16(108, 5) } }
            0x07D1 -> back(0x2012, 0x07D1, 112)
            0x07D2 -> back(0x2012, 0x07D2, 8)
            0x07D3 -> { val q = m.i32(16); if (m.u8(21) and 3 == 1) { pending.remove(q); return }
                tx(pkt(q, 1, ByteArray(0))); if (q < inn) return; early[q] = m
                while (true) { val x = early.remove(inn) ?: break; inn++; if (x.u8(21) and 4 != 0) part = ByteArray(0); part += x.copyOfRange(24, x.size); if (x.u8(21) and 8 != 0) brain.on(Frame.decode(part)) } }
        }
    }
    override fun close() { s.close(); dead.close() }
}
