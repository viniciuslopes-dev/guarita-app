package guarita.core

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

data class Found(val host: String, val port: Int, val serial: String, val name: String)

object Discovery {
    /** Pergunta na rede local quais cameras existem. Para cedo ao achar [serial]. */
    fun search(waitMs: Long = 1500, serial: String? = null): List<Found> {
        val found = LinkedHashMap<String, Found>()
        runCatching {
            DatagramSocket(null).use { s ->
                s.reuseAddress = true; s.broadcast = true; s.bind(InetSocketAddress(34569))
                val probe = Frame(0, 0, 1530, ByteArray(0)).encode()
                val limit = System.nanoTime() + waitMs * 1_000_000; var next = 0L
                val buf = ByteArray(8192); s.soTimeout = 200
                while (System.nanoTime() < limit) {
                    if (System.nanoTime() > next) { s.send(DatagramPacket(probe, probe.size, InetAddress.getByName("255.255.255.255"), 34569)); next = System.nanoTime() + 300_000_000 }
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: SocketTimeoutException) { continue }
                    val item = runCatching { parse(p.address.hostAddress!!, buf.copyOf(p.length)) }.getOrNull() ?: continue
                    found[item.host] = item
                    if (serial != null && item.serial.equals(serial, true)) return listOf(item)
                }
            }
        }
        return if (serial != null) emptyList() else found.values.toList()
    }
    fun parse(from: String, raw: ByteArray): Found? {
        if (raw.size <= Frame.HEADER || raw.u16(14) != 1531) return null
        val net = JSONObject(String(raw, Frame.HEADER, raw.size - Frame.HEADER).trim { it <= ' ' }).getJSONObject("NetWork.NetCommon")
        // Usa a origem do pacote, nao o endereco declarado no texto.
        return Found(from, net.optInt("TCPPort", 34567), net.optString("SN"), net.optString("HostName", "C\u00e2mera"))
    }
}
