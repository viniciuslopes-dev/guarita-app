package guarita.app

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.media.*
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import guarita.core.*
import guarita.core.MediaParser
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/** Video do cartao chegando em um arquivo temporario; da para assistir enquanto baixa. */
class ClipFile(private val file: File) : AutoCloseable {
    class Item(val at: Long, val size: Int, val video: Boolean, val key: Boolean, val codec: Codec?, val fps: Int, val w: Int, val h: Int, val timeUs: Long)
    private val out = RandomAccessFile(file, "rw").apply { setLength(0) }
    private val items = ArrayList<Item>(); private val parser = MediaParser(); private var clock = 0L; private var end = 0L
    @Volatile var complete = false
    val count get() = synchronized(items) { items.size }
    val videoCount get() = synchronized(items) { items.count { it.video } }
    val lengthUs get() = synchronized(items) { clock }
    fun item(i: Int) = synchronized(items) { items.getOrNull(i) }
    fun add(bytes: ByteArray) = parser.feed(bytes) { s ->
        synchronized(items) {
            out.seek(end); out.write(s.data)
            items += when (s) {
                is VideoSample -> Item(end, s.data.size, true, s.key, s.codec, s.fps, s.width, s.height, clock).also { clock += 1_000_000L / s.fps }
                is AudioSample -> Item(end, s.data.size, false, false, null, 0, 0, 0, clock)
            }
            end += s.data.size
        }
    }
    /** Traz de volta um video que saiu por [saveMp4]: imagem como esta, som convertido para o formato da camera. */
    fun addMp4(mp4: File) {
        val all = ArrayList<Pair<Item, ByteArray>>(); var frames = 0; var last = 0L
        fun open(kind: String, use: (MediaExtractor, MediaFormat) -> Unit) { val x = MediaExtractor()
            try { x.setDataSource(mp4.path); (0 until x.trackCount).firstOrNull { x.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith(kind) }?.let { x.selectTrack(it); use(x, x.getTrackFormat(it)) } } finally { x.release() } }
        open("video/") { x, f ->
            val codec = Codec.entries.first { it.mime == f.getString(MediaFormat.KEY_MIME) }; val w = f.getInteger(MediaFormat.KEY_WIDTH); val h = f.getInteger(MediaFormat.KEY_HEIGHT)
            val head = (0..2).mapNotNull { f.getByteBuffer("csd-$it") }.fold(ByteArray(0)) { a, b -> a + ByteArray(b.remaining()).also { b.duplicate().get(it) } }
            val buf = ByteBuffer.allocate(4 shl 20); val raw = ArrayList<Triple<Long, Boolean, ByteArray>>()
            while (true) { buf.clear(); val n = x.readSampleData(buf, 0); if (n < 0) break; val d = ByteArray(n); buf.position(0); buf.get(d); val key = x.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                raw += Triple(x.sampleTime, key, if (key) head + d else d); x.advance() }
            frames = raw.size; last = raw.lastOrNull()?.first ?: 0
            val fps = if (frames > 1 && last > 0) Math.round((frames - 1) * 1e6 / last).toInt().coerceIn(1, 60) else 12
            raw.forEach { (t, key, d) -> all += Item(0, d.size, true, key, codec, fps, w, h, t) to d }; last += 1_000_000L / fps
        }
        if (frames == 0) throw CameraException(Failure.REJECTED, "V\u00eddeo sem imagem")
        runCatching { open("audio/") { x, f ->
            val c = MediaCodec.createDecoderByType(f.getString(MediaFormat.KEY_MIME)!!); c.configure(f, null, null, 0); c.start(); val info = MediaCodec.BufferInfo(); var eos = false; val sound = ArrayList<Pair<Item, ByteArray>>()
            try { while (true) {
                if (!eos) { val slot = c.dequeueInputBuffer(5000); if (slot >= 0) { val n = x.readSampleData(c.getInputBuffer(slot)!!, 0)
                    if (n < 0) { c.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true } else { c.queueInputBuffer(slot, 0, n, x.sampleTime, 0); x.advance() } } }
                val o = c.dequeueOutputBuffer(info, 5000); if (o < 0) continue
                if (info.size > 0) { val s = c.getOutputBuffer(o)!!.apply { position(info.offset); limit(info.offset + info.size) }.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer(); val d = ByteArray(s.remaining()) { Alaw.encode(s.get()) }; sound += Item(0, d.size, false, false, null, 0, 0, 0, info.presentationTimeUs) to d }
                c.releaseOutputBuffer(o, false); if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            } } finally { runCatching { c.stop() }; c.release() }
            all += sound
        } }.onFailure { android.util.Log.w("Guarita", "som da copia", it) }
        synchronized(items) {
            for ((i, d) in all.sortedWith(compareBy({ it.first.timeUs }, { it.first.video }))) { out.seek(end); out.write(d); items += Item(end, d.size, i.video, i.key, i.codec, i.fps, i.w, i.h, i.timeUs); end += d.size }
            clock = last
        }
    }
    fun read(i: Item): ByteArray = synchronized(items) { ByteArray(i.size).also { out.seek(i.at); out.readFully(it) } }
    fun sample(i: Item): Sample = if (i.video) VideoSample(i.codec!!, read(i), i.key, i.fps, i.w, i.h) else AudioSample(read(i))
    /** Quadro-chave mais proximo antes de [us]. */
    fun seek(us: Long): Int = synchronized(items) { var best = 0; for ((n, i) in items.withIndex()) { if (i.timeUs > us) break; if (i.key) best = n }; best }

    fun saveMp4(target: File, sound: Boolean = true) {
        val first = (0 until count).firstNotNullOfOrNull { n -> item(n)?.takeIf { it.key } } ?: throw CameraException(Failure.REJECTED, "V\u00eddeo sem imagem")
        val config = Nal.config(first.codec!!, read(first))
        if (config.isEmpty()) throw CameraException(Failure.REJECTED, "Formato de v\u00eddeo n\u00e3o reconhecido")
        val real = Nal.size(first.codec, read(first)) ?: ((first.w.takeIf { it > 0 } ?: 1920) to (first.h.takeIf { it > 0 } ?: 1080))
        val muxer = MediaMuxer(target.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        try {
            val vf = MediaFormat.createVideoFormat(first.codec.mime, real.first, real.second)
            config.forEachIndexed { i, b -> vf.setByteBuffer("csd-$i", ByteBuffer.wrap(b)) }
            val hasAudio = sound && (0 until count).any { item(it)?.video == false }
            val aac = if (hasAudio) runCatching { encodeAudio() }.getOrNull() else null
            val vt = muxer.addTrack(vf); val at = aac?.let { muxer.addTrack(it.first) }
            muxer.start()
            val info = MediaCodec.BufferInfo(); var started = false; var a = 0
            for (n in 0 until count) {
                val i = item(n)!!; if (!i.video) continue
                if (!started && !i.key) continue; started = true
                while (at != null && a < aac.second.size && aac.second[a].first <= i.timeUs) { val (t, d) = aac.second[a++]; info.set(0, d.size, t, MediaCodec.BUFFER_FLAG_KEY_FRAME); muxer.writeSampleData(at, ByteBuffer.wrap(d), info) }
                info.set(0, i.size, i.timeUs, if (i.key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                muxer.writeSampleData(vt, ByteBuffer.wrap(read(i)), info)
            }
            muxer.stop()
        } finally { runCatching { muxer.release() } }
    }
    private fun encodeAudio(): Pair<MediaFormat, List<Pair<Long, ByteArray>>> {
        val f = MediaFormat.createAudioFormat("audio/mp4a-latm", 8000, 1).apply { setInteger(MediaFormat.KEY_BIT_RATE, 24_000); setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC); setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384) }
        val c = MediaCodec.createEncoderByType("audio/mp4a-latm"); c.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); c.start()
        val done = ArrayList<Pair<Long, ByteArray>>(); var format: MediaFormat? = null; val info = MediaCodec.BufferInfo(); var n = 0; var eos = false
        try {
            while (true) {
                if (!eos) { val slot = c.dequeueInputBuffer(5000); if (slot >= 0) {
                    while (n < count && item(n)!!.video) n++
                    if (n >= count) { c.queueInputBuffer(slot, 0, 0, clock, MediaCodec.BUFFER_FLAG_END_OF_STREAM); eos = true }
                    else { val i = item(n++)!!; val pcm = Alaw.decode(read(i)); val b = c.getInputBuffer(slot)!!; b.clear(); b.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm); c.queueInputBuffer(slot, 0, pcm.size * 2, i.timeUs, 0) }
                } }
                val o = c.dequeueOutputBuffer(info, 5000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) format = c.outputFormat
                else if (o >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) { val d = ByteArray(info.size); c.getOutputBuffer(o)!!.apply { position(info.offset); get(d) }; done += maxOf(info.presentationTimeUs, (done.lastOrNull()?.first ?: -1) + 1) to d }
                    c.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally { runCatching { c.stop() }; c.release() }
        return format!! to done
    }
    override fun close() { complete = true; synchronized(items) { runCatching { out.close() } }; file.delete() }
}

object Gallery {
    private fun insert(c: Context, name: String, mime: String, video: Boolean, write: (java.io.OutputStream) -> Unit): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= 29) { put(MediaStore.MediaColumns.RELATIVE_PATH, (if (video) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/Guarita"); put(MediaStore.MediaColumns.IS_PENDING, 1) }
        }
        val uri = c.contentResolver.insert(if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: throw java.io.IOException("galeria indispon\u00edvel")
        try {
            c.contentResolver.openOutputStream(uri)!!.use(write)
            if (Build.VERSION.SDK_INT >= 29) c.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { c.contentResolver.delete(uri, null, null); throw e }
        return uri
    }
    fun photo(c: Context, name: String, b: Bitmap) = insert(c, "$name.jpg", "image/jpeg", false) { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }
    fun video(c: Context, name: String, f: File) = insert(c, "$name.mp4", "video/mp4", true) { o -> f.inputStream().use { it.copyTo(o) } }
}
