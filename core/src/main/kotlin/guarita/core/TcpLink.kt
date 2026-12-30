package guarita.core

import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException

class TcpLink(host: String, port: Int = 34567, connectTimeoutMs: Int = 4000) : Link {
    override val remote = false
    private val socket = Socket()
    private val input: DataInputStream
    private var pushback = -1
    init {
        try {
            socket.tcpNoDelay = true
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
        } catch (e: IOException) {
            socket.close(); throw CameraException(Failure.OFFLINE, "Camera nao respondeu em $host")
        }
        input = DataInputStream(socket.getInputStream().buffered(64 * 1024))
    }
    override fun send(frame: Frame) {
        try { synchronized(socket) { socket.getOutputStream().write(frame.encode()) } }
        catch (e: IOException) { throw CameraException(Failure.LOST, "Conexao perdida") }
    }
    override fun receive(timeoutMs: Long): Frame? {
        try {
            if (pushback < 0) {
                // So o primeiro byte pode expirar sem perder o alinhamento do fluxo.
                socket.soTimeout = timeoutMs.coerceAtLeast(1).toInt()
                try { pushback = input.read() } catch (e: SocketTimeoutException) { return null }
                if (pushback < 0) throw CameraException(Failure.LOST, "A camera encerrou a conexao")
            }
            socket.soTimeout = 15_000
            val header = ByteArray(Frame.HEADER)
            header[0] = pushback.toByte(); pushback = -1
            input.readFully(header, 1, Frame.HEADER - 1)
            val raw = header.copyOf(Frame.HEADER + Frame.bodySize(header))
            input.readFully(raw, Frame.HEADER, raw.size - Frame.HEADER)
            return Frame.decode(raw)
        } catch (e: CameraException) { throw e }
        catch (e: IOException) { throw CameraException(Failure.LOST, "Conexao perdida") }
    }
    override fun close() { runCatching { socket.close() } }
}
