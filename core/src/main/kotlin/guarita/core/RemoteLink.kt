package guarita.core

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException
import java.util.TreeMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.random.Random

/** Endereco do servico de encontro; os testes trocam por um simulado local. */
class Rendezvous(
    val host: String = "secu100.net", val bootstrapPort: Int = 7999,
    val lookupPort: Int = 8777, val registerPort: Int = 8765, val allowPrivate: Boolean = false,
)

/**
 * Acesso de fora de casa pelo numero de serie. Um servico de encontro apresenta o celular
 * e a camera; depois os dois trocam UDP direto ou, se a rede impedir, por um retransmissor.
 * Por cima do UDP ha uma camada confiavel (numeracao, confirmacao e reenvio).
 */
class RemoteLink(private val serial: String, private val rv: Rendezvous = Rendezvous(), private val onStage: (String) -> Unit = {}) : Link {
    override val remote = true
    private val me = "!xmnatuuid-PhoneClient-%012d".format(Random.nextLong(1_000_000_000_000))
    private val desk = DatagramSocket()
    private val wire = DatagramSocket()
    private val inbox = LinkedBlockingQueue<Frame>()
    @Volatile private var closed = false
    @Volatile private var broken: CameraException? = null
    private lateinit var server: InetSocketAddress
    var relayed = false; private set

    // ---------- encontro ----------
    private fun open() {
        wire.receiveBufferSize = 2 * 1024 * 1024
        onStage("Procurando a c\u00e2mera")
        val hub = InetAddress.getAllByName(rv.host).firstOrNull { it is Inet4Address } ?: throw offline()
        val boot = ask(desk, InetSocketAddress(hub, rv.bootstrapPort), tag(0x2014, 0x05F4, 104).also { it.putText(4, "1234567890ab", 100) }, 0x05F5, 0x2014, 24)
        val region = address(boot.text(4, 20))
        server = InetSocketAddress(region, rv.registerPort)

        val query = tag(0x2015, 0xB000, 4 + serial.length).also { serial.toByteArray().copyInto(it, 4) }
        val found = ask(desk, InetSocketAddress(region, rv.lookupPort), query, 0xB001, 0x2015, 140)
        if (found.i32(4) != 1) throw CameraException(Failure.OFFLINE, "A c\u00e2mera est\u00e1 desligada ou sem internet")
        val home = InetSocketAddress(address(found.text(108, 20)), port(found.i32(128)))

        val now = (System.currentTimeMillis() / 1000).toInt()
        ask(desk, server, registration(now), 0x03EB, size = 4)
        val outside = ask(wire, server, tag(0x2012, 0x03E8, 4), 0x03E9, size = 24)
        val myPublic = outside.text(4, 16); address(myPublic)

        onStage("Chamando a c\u00e2mera")
        val call = tag(0x2012, 0x03EC, 360)
        call.put32(4, MY_ID); call.putText(8, me, 100); call.putText(108, serial, 100)
        call.putText(208, myPublic, 17); call.put16(224, port(outside.i32(20))); call.put16(226, wire.localPort)
        call.putText(228, localAddress(), 100); call.put32(352, now)
        val peer = ask(wire, home, call, 0x03EC, size = 360, tries = 5, waitMs = 4000) { it.i32(328) == MY_ID }
        val peerId = peer.i32(4)

        val direct = InetSocketAddress(address(peer.text(208, 16)), port(peer.u16(224)))
        if (greet(direct, 2500)) return
        val relayHost = peer.text(332, 16)
        if (relayHost.isEmpty()) throw offline()
        onStage("Usando caminho alternativo")
        val relay = InetSocketAddress(address(relayHost), port(peer.i32(348)))
        val join = tag(0x2012, 0x0BB9, 212)
        join.putText(4, me, 100); join.put32(104, MY_ID); join.putText(108, serial, 100); join.put32(208, peerId)
        ask(wire, relay, join, 0x0BBA, size = 4)
        if (!greet(relay, 8000)) throw offline()
        relayed = true
    }

    private fun offline() = CameraException(Failure.OFFLINE, "N\u00e3o consegui chegar at\u00e9 a c\u00e2mera")
    private fun tag(family: Int, kind: Int, size: Int) = ByteArray(size).also { it.put16(0, family); it.put16(2, kind) }
    private fun port(v: Int) = v.takeIf { it in 1..65535 } ?: throw offline()
    /** Aceita so IPv4 numerico e publico: uma resposta forjada nao aponta o app para a rede local. */
    private fun address(text: String): InetAddress {
        val parts = text.split('.').map { it.toIntOrNull()?.takeIf { n -> n in 0..255 } ?: throw offline() }
        if (parts.size != 4) throw offline()
        val ip = InetAddress.getByAddress(ByteArray(4) { parts[it].toByte() })
        val internal = ip.isSiteLocalAddress || ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isAnyLocalAddress ||
            ip.isMulticastAddress || (parts[0] == 100 && parts[1] in 64..127) || parts[0] == 0 || parts[0] >= 224
        if (internal && !rv.allowPrivate) throw offline()
        return ip
    }
    private fun registration(now: Int): ByteArray {
        val name = me.toByteArray()
        return tag(0x2012, 0x03EA, 4 + name.size + 9).also { name.copyInto(it, 4); it.put32(5 + name.size, now); it.put32(9 + name.size, 3) }
    }
    private fun localAddress(): String = runCatching {
        DatagramSocket().use { it.connect(server); it.localAddress.hostAddress }
    }.getOrNull()?.takeIf { it.count { c -> c == '.' } == 3 } ?: "0.0.0.0"

    private fun ask(
        via: DatagramSocket, to: InetSocketAddress, message: ByteArray, answer: Int, family: Int = 0x2012,
        size: Int, tries: Int = 3, waitMs: Long = 2500, accept: (ByteArray) -> Boolean = { true },
    ): ByteArray {
        repeat(tries) {
            via.send(DatagramPacket(message, message.size, to))
            val limit = System.nanoTime() + waitMs * 1_000_000
            while (true) {
                val left = (limit - System.nanoTime()) / 1_000_000
                if (left <= 0) break
                val got = read(via, left) ?: break
                if (got.size >= size && got.u16(0) == family && got.u16(2) == answer && accept(got)) return got
            }
        }
        throw offline()
    }
    private val scratch = ByteArray(65536)
    private var lastFrom: InetSocketAddress? = null
    private fun read(via: DatagramSocket, waitMs: Long): ByteArray? {
        if (closed) throw CameraException(Failure.LOST, "Conex\u00e3o encerrada")
        val p = DatagramPacket(scratch, scratch.size)
        via.soTimeout = waitMs.coerceAtLeast(1).toInt()
        return try { via.receive(p); lastFrom = p.socketAddress as InetSocketAddress; scratch.copyOf(p.length) }
        catch (e: SocketTimeoutException) { null }
    }

    private lateinit var peerAddress: InetSocketAddress
    private fun put(message: ByteArray) = wire.send(DatagramPacket(message, message.size, peerAddress))
    private fun hello(kind: Int) = tag(0x2012, kind, 112).also { it.put32(4, MY_ID); it.putText(8, me, 100) }

    private fun greet(target: InetSocketAddress, waitMs: Long): Boolean {
        peerAddress = target
        val limit = System.nanoTime() + waitMs * 1_000_000
        var next = 0L
        var heard = false
        while (System.nanoTime() < limit) {
            if (System.nanoTime() >= next) { put(hello(0x07D0)); next = System.nanoTime() + 400_000_000 }
            val got = read(wire, 200) ?: continue
            if (got.size < 4 || got.u16(0) != 0x2012) continue
            when (got.u16(2)) {
                0x07D0 -> if (got.size >= 112 && got.text(8, 100) == serial) {
                    // A camera pode responder de outra porta do roteador; segue a origem real.
                    peerAddress = lastFrom!!
                    put(hello(0x07D1).also { it.put16(108, got.u16(108)) })
                    heard = true
                }
                0x07D1, 0x07D2 -> if (heard || lastFrom == target) return true
            }
        }
        return false
    }

    // ---------- camada confiavel ----------
    private class Outgoing(val sequence: Int, val packet: ByteArray) { var sentAt = 0L; var tries = 0 }
    private val outgoing = TreeMap<Int, Outgoing>()
    private var nextOut = 0
    private var nextIn = 0
    private val early = HashMap<Int, Pair<Int, ByteArray>>()
    private var assembling: java.io.ByteArrayOutputStream? = null

    private fun packet(sequence: Int, flags: Int, body: ByteArray, from: Int = 0, to: Int = body.size): ByteArray {
        val size = to - from
        return tag(0x2012, 0x07D3, 24 + size).also {
            it.put16(6, size + 12); "XMIP".toByteArray().copyInto(it, 12)
            it.put32(16, sequence); it[20] = 1; it[21] = flags.toByte()
            body.copyInto(it, 24, from, to)
        }
    }

    override fun send(frame: Frame) {
        broken?.let { throw it }
        val raw = frame.encode()
        synchronized(outgoing) {
            if (outgoing.size > 200) throw CameraException(Failure.LOST, "Conex\u00e3o lenta demais")
            var at = 0
            while (at < raw.size) {
                val end = minOf(at + CHUNK, raw.size)
                val flags = 2 or (if (at == 0) 4 else 0) or (if (end == raw.size) 8 else 0)
                val item = Outgoing(nextOut, packet(nextOut, flags, raw, at, end)); nextOut++
                outgoing[item.sequence] = item
                transmit(item); at = end
            }
        }
    }
    private fun transmit(item: Outgoing) {
        item.sentAt = System.nanoTime(); item.tries++
        runCatching { put(item.packet) } // rede trocando: o reenvio cuida
    }

    private fun pump() {
        var beat = 0L; var counter = 0
        var refreshed = System.nanoTime(); var heard = System.nanoTime()
        try {
            while (!closed) {
                val now = System.nanoTime()
                if (now - beat > 1_000_000_000) {
                    beat = now
                    runCatching { put(tag(0x2012, 0x07D2, 8).also { it.put16(4, counter++) }) }
                }
                if (now - refreshed > 20_000_000_000) {
                    refreshed = now
                    val m = registration((System.currentTimeMillis() / 1000).toInt())
                    runCatching { desk.send(DatagramPacket(m, m.size, server)) }
                }
                if (now - heard > 15_000_000_000) throw CameraException(Failure.LOST, "A c\u00e2mera parou de responder")
                synchronized(outgoing) {
                    for (item in outgoing.values) {
                        if (now - item.sentAt < 700_000_000) continue
                        if (item.tries > 20) throw CameraException(Failure.LOST, "A c\u00e2mera parou de responder")
                        transmit(item)
                    }
                }
                val got = try { read(wire, 100) } catch (e: java.net.SocketException) { if (closed) return else { Thread.sleep(100); null } } ?: continue
                if (lastFrom != peerAddress || got.size < 4 || got.u16(0) != 0x2012) continue
                heard = System.nanoTime()
                if (got.u16(2) == 0x07D0) put(hello(0x07D1))
                if (got.u16(2) == 0x07D3 && got.size >= 24 && got.text(12, 4) == "XMIP") accept(got)
            }
        } catch (e: Exception) {
            if (!closed) broken = e as? CameraException ?: CameraException(Failure.LOST, "Conex\u00e3o perdida")
        }
    }

    private fun accept(got: ByteArray) {
        val sequence = got.i32(16); val flags = got.u8(21)
        if (flags and 3 == 1) {
            synchronized(outgoing) { repeat(got.u8(20).coerceAtLeast(1)) { outgoing.remove(sequence + it) } }
            return
        }
        if (flags and 3 != 2) return
        val ahead = sequence - nextIn
        // Fora da janela: sem confirmar, a camera reenvia depois.
        if (ahead >= WINDOW || inbox.size > 2000) return
        put(packet(sequence, 1, ByteArray(0)))
        if (ahead < 0) return
        early.putIfAbsent(sequence, flags to got.copyOfRange(24, got.size))
        while (true) {
            val (f, body) = early.remove(nextIn) ?: break
            nextIn++
            if (f and 4 != 0) assembling = java.io.ByteArrayOutputStream()
            val sink = assembling ?: continue
            sink.write(body)
            if (sink.size() > Frame.MAX_BODY + Frame.HEADER) throw CameraException(Failure.LOST, "Resposta inv\u00e1lida da c\u00e2mera")
            if (f and 8 != 0) { assembling = null; inbox.add(Frame.decode(sink.toByteArray())) }
        }
    }

    override fun receive(timeoutMs: Long): Frame? {
        inbox.poll(timeoutMs, TimeUnit.MILLISECONDS)?.let { return it }
        broken?.let { throw it }
        if (closed) throw CameraException(Failure.LOST, "Conex\u00e3o encerrada")
        return null
    }
    override fun close() { closed = true; desk.close(); wire.close() }

    // Fica por ultimo: usa os campos declarados acima.
    init {
        if (!Regex("[A-Za-z0-9]{8,64}").matches(serial)) throw CameraException(Failure.REJECTED, "Numero de serie invalido")
        try { open() } catch (e: Exception) {
            close()
            if (e is CameraException) throw e
            throw CameraException(Failure.OFFLINE, "Sem acesso \u00e0 internet").also { it.initCause(e) }
        }
        Thread(::pump, "guarita-remoto").apply { isDaemon = true; start() }
    }

    private companion object { const val MY_ID = 1000; const val CHUNK = 1388; const val WINDOW = 1024 }
}
