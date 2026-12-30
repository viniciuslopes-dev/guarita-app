package guarita.core

enum class Codec(val mime: String) { H264("video/avc"), H265("video/hevc") }
sealed interface Sample { val data: ByteArray }
class VideoSample(val codec: Codec, override val data: ByteArray, val key: Boolean, val fps: Int, val width: Int, val height: Int) : Sample
/** Audio G.711 A-law, 8 kHz, mono. */
class AudioSample(override val data: ByteArray) : Sample

/** Separa o fluxo da camera em quadros de video e blocos de audio. Tolera lixo e recomeca no proximo quadro-chave. */
class MediaParser {
    private var buf = ByteArray(256 * 1024); private var start = 0; private var end = 0
    private var codec: Codec? = null; private var fps = 15; private var width = 0; private var height = 0

    fun feed(data: ByteArray, out: (Sample) -> Unit) {
        if (end + data.size > buf.size) {
            val used = end - start
            val target = if (used + data.size > buf.size) ByteArray(maxOf(buf.size * 2, used + data.size)) else buf
            System.arraycopy(buf, start, target, 0, used); buf = target; start = 0; end = used
        }
        data.copyInto(buf, end); end += data.size
        while (true) if (!step(out)) return
    }

    private fun step(out: (Sample) -> Unit): Boolean {
        val have = end - start
        if (have < 8) return false
        val kind = if (buf[start] == 0.toByte() && buf[start + 1] == 0.toByte() && buf[start + 2] == 1.toByte()) buf.u8(start + 3) else 0
        val head = when (kind) { KEY, PHOTO -> 16; DELTA, AUDIO, INFO -> 8; else -> return resync() }
        if (have < head) return false
        val size = when (kind) { KEY, PHOTO -> buf.i32(start + 12); DELTA -> buf.i32(start + 4); else -> buf.u16(start + 6) }
        if (size !in 0..MAX) return resync()
        if (have < head + size) return false
        val from = start + head
        when (kind) {
            KEY -> {
                codec = when (buf.u8(start + 4) and 15) { 2 -> Codec.H264; 3 -> Codec.H265; else -> null }
                fps = buf.u8(start + 5).takeIf { it in 1..60 } ?: 15
                width = buf.u8(start + 6) * 8; height = buf.u8(start + 7) * 8
                emit(from, size, true, out)
            }
            DELTA -> emit(from, size, false, out)
            AUDIO -> if (buf.u8(start + 4) == ALAW && size > 0) out(AudioSample(buf.copyOfRange(from, from + size)))
        }
        start = from + size
        return true
    }
    private fun emit(from: Int, size: Int, key: Boolean, out: (Sample) -> Unit) {
        val c = codec ?: return
        if (size > 0) out(VideoSample(c, buf.copyOfRange(from, from + size), key, fps, width, height))
    }
    private fun resync(): Boolean {
        codec = null
        var i = start + 1
        while (i + 3 < end) {
            if (buf[i] == 0.toByte() && buf[i + 1] == 0.toByte() && buf[i + 2] == 1.toByte() && buf.u8(i + 3) == KEY) { start = i; return true }
            i++
        }
        start = maxOf(start, end - 3)
        return false
    }
    private companion object { const val KEY = 0xFC; const val DELTA = 0xFD; const val PHOTO = 0xFE; const val AUDIO = 0xFA; const val INFO = 0xF9; const val ALAW = 0x0E; const val MAX = 8 * 1024 * 1024 }
}

/** G.711 A-law, o formato de audio que a camera usa nos dois sentidos. */
object Alaw {
    private val table = ShortArray(256) { i ->
        val v = i xor 0x55; val seg = (v shr 4) and 7; val low = (v and 15) shl 4
        val mag = if (seg == 0) low + 8 else (low + 0x108) shl (seg - 1)
        (if (v and 0x80 != 0) mag else -mag).toShort()
    }
    fun decode(data: ByteArray) = ShortArray(data.size) { table[data[it].toInt() and 0xFF] }
    fun encode(sample: Short): Byte {
        val s = sample.toInt(); val sign = if (s >= 0) 0x80 else 0
        val mag = (if (s >= 0) s else -s - 1) shr 4
        val value = if (mag < 32) mag shr 0 and 31 else {
            val seg = 32 - Integer.numberOfLeadingZeros(mag) - 4
            (seg shl 4) or ((mag shr (seg - 1)) and 15)
        }
        return ((value or sign) xor 0x55).toByte()
    }
}

/** Parametros do codec (VPS/SPS/PPS) dentro de um quadro-chave, exigidos para montar um MP4. */
object Nal {
    fun split(data: ByteArray): List<ByteArray> {
        val marks = ArrayList<Int>(); var i = 0
        while (i + 2 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) { marks += i + 3; i += 3 } else i++
        }
        return marks.mapIndexed { n, from ->
            var to = if (n + 1 < marks.size) marks[n + 1] - 3 else data.size
            while (to > from && data[to - 1] == 0.toByte()) to--
            data.copyOfRange(from, to)
        }.filter { it.isNotEmpty() }
    }
    /** Tamanho real da imagem H.265, lido do SPS. O cabecalho da camera so guarda largura ate 2040 e estoura acima disso. */
    fun size(codec: Codec, key: ByteArray): Pair<Int, Int>? {
        if (codec != Codec.H265) return null
        val raw = split(key).firstOrNull { (it.u8(0) shr 1) and 63 == 33 } ?: return null
        val clean = java.io.ByteArrayOutputStream(); var zeros = 0
        for (b in raw) { if (zeros >= 2 && b == 3.toByte()) { zeros = 0; continue }; zeros = if (b == 0.toByte()) zeros + 1 else 0; clean.write(b.toInt()) }
        val d = clean.toByteArray(); var at = 16 + 4 // cabecalho e id do VPS
        fun bits(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or ((d[at shr 3].toInt() shr (7 - (at and 7))) and 1); at++ }; return v }
        fun ue(): Int { var z = 0; while (bits(1) == 0) z++; return (1 shl z) - 1 + bits(z) }
        return runCatching {
            val layers = bits(3); if (layers != 0) return null; bits(1)
            at += 96 // perfil e nivel
            ue(); val chroma = ue(); if (chroma == 3) bits(1)
            var w = ue(); var h = ue()
            if (bits(1) == 1) { val sx = if (chroma == 1 || chroma == 2) 2 else 1; val sy = if (chroma == 1) 2 else 1; w -= sx * (ue() + ue()); h -= sy * (ue() + ue()) }
            (w to h).takeIf { w in 64..8192 && h in 64..8192 }
        }.getOrNull()
    }
    private val mark = byteArrayOf(0, 0, 0, 1)
    /** Um bloco para H.265 (VPS+SPS+PPS), dois para H.264 (SPS e PPS). Vazio se faltar algo. */
    fun config(codec: Codec, key: ByteArray): List<ByteArray> {
        val nals = split(key)
        fun pick(type: Int) = nals.firstOrNull { (if (codec == Codec.H264) it.u8(0) and 31 else (it.u8(0) shr 1) and 63) == type }
        return if (codec == Codec.H264) {
            val sps = pick(7); val pps = pick(8)
            if (sps == null || pps == null) emptyList() else listOf(mark + sps, mark + pps)
        } else {
            val all = listOf(32, 33, 34).map { pick(it) }
            if (all.any { it == null }) emptyList() else listOf(all.fold(ByteArray(0)) { a, n -> a + mark + n!! })
        }
    }
}
