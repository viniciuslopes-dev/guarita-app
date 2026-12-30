package guarita.core

/** Um quadro do protocolo: cabecalho de 20 bytes + conteudo. */
class Frame(val session: Int, val sequence: Int, val command: Int, val body: ByteArray, val last: Boolean = false) {
    fun encode(): ByteArray = ByteArray(HEADER + body.size).also {
        it[0] = 0xFF.toByte()
        it.put32(4, session); it.put32(8, sequence); it.put16(14, command); it.put32(16, body.size)
        body.copyInto(it, HEADER)
    }
    companion object {
        const val HEADER = 20
        const val MAX_BODY = 4 * 1024 * 1024
        fun bodySize(header: ByteArray): Int {
            val size = header.i32(16)
            if (header.u8(0) != 0xFF || size !in 0..MAX_BODY) throw CameraException(Failure.LOST, "Resposta invalida da camera")
            return size
        }
        fun decode(raw: ByteArray): Frame {
            if (raw.size < HEADER || bodySize(raw) != raw.size - HEADER) throw CameraException(Failure.LOST, "Quadro incompleto")
            return Frame(raw.i32(4), raw.i32(8), raw.u16(14), raw.copyOfRange(HEADER, raw.size), raw.u8(13) != 0)
        }
    }
}

/** Caminho ate a camera: direto (Wi-Fi) ou remoto. */
interface Link : AutoCloseable {
    val remote: Boolean
    fun send(frame: Frame)
    /** Espera ate [timeoutMs]; nulo se nada chegou. Lanca [CameraException] se caiu. */
    fun receive(timeoutMs: Long): Frame?
    override fun close()
}
