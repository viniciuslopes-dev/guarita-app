package guarita.app

import android.media.*
import android.view.Surface
import guarita.core.*
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit

/** Decodifica no chip de video do celular e desenha direto na tela. */
class VideoOut(private val onSize: (Int, Int) -> Unit = { _, _ -> }, private val onFirstFrame: () -> Unit = {}) : Painter, AutoCloseable {
    private val queue = ArrayBlockingQueue<VideoSample>(90)
    @Volatile private var surface: Surface? = null
    @Volatile private var running = true
    @Volatile private var needKey = true
    private val worker = Thread(::loop, "guarita-video").apply { start() }

    override fun attach(s: Surface?) { surface = s; needKey = true; if (s == null) { queue.clear(); synchronized(gate) {} } }
    private val gate = Any()
    /** Ao vivo: se o celular atrasar, descarta ate o proximo quadro-chave em vez de acumular atraso. */
    fun show(v: VideoSample) {
        if (surface == null) return
        if (needKey && !v.key) return
        if (!queue.offer(v)) { queue.clear(); needKey = !v.key; if (v.key) queue.offer(v) } else if (v.key) needKey = false
    }
    fun reset() { queue.clear(); needKey = true }

    private fun loop() {
        var codec: MediaCodec? = null; var kind: Codec? = null; var used: Surface? = null; var drawn = false; var count = 0L; var shape = 0 to 0
        fun drop() { runCatching { codec?.stop() }; runCatching { codec?.release() }; codec = null }
        while (running) {
            val v = queue.poll(20, TimeUnit.MILLISECONDS)
            synchronized(gate) {
                val s = surface
                if (codec != null && (s !== used || s == null)) drop()
                try {
                    if (v != null && s != null && s.isValid) {
                        // Trocou de qualidade: decodificador novo.
                        if (codec != null && (kind != v.codec || (v.key && v.width to v.height != shape))) drop()
                        if (codec == null) {
                            if (!v.key) return@synchronized
                            shape = v.width to v.height; val size = Nal.size(v.codec, v.data) ?: ((v.width.takeIf { it >= 160 } ?: 1920) to (v.height.takeIf { it >= 120 } ?: 1080))
                            val f = MediaFormat.createVideoFormat(v.codec.mime, size.first, size.second)
                            f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
                            if (android.os.Build.VERSION.SDK_INT >= 30) f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                            Nal.config(v.codec, v.data).forEachIndexed { i, b -> f.setByteBuffer("csd-$i", ByteBuffer.wrap(b)) }
                            codec = MediaCodec.createDecoderByType(v.codec.mime).apply { configure(f, s, null, 0); start() }
                            kind = v.codec; used = s; drawn = false
                        }
                        val c = codec!!; var tries = 0; var slot: Int
                        do { slot = c.dequeueInputBuffer(10_000); if (slot < 0) drain(c) { if (!drawn) { drawn = true; onFirstFrame() } } } while (slot < 0 && ++tries < 30 && surface === used)
                        if (slot >= 0) { val b = c.getInputBuffer(slot)!!; if (v.data.size <= b.capacity()) { b.clear(); b.put(v.data) }
                            c.queueInputBuffer(slot, 0, if (v.data.size <= b.capacity()) v.data.size else 0, count++ * 40_000, 0) }
                    }
                    codec?.let { c -> drain(c) { if (!drawn) { drawn = true; onFirstFrame() } } }
                } catch (e: Exception) { android.util.Log.w("Guarita", "video reiniciado", e); drop(); needKey = true; queue.clear() }
            }
        }
        drop()
    }
    private val info = MediaCodec.BufferInfo()
    private fun drain(c: MediaCodec, shown: () -> Unit) {
        while (true) {
            val i = c.dequeueOutputBuffer(info, 0)
            if (i >= 0) { c.releaseOutputBuffer(i, true); shown() }
            else if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = c.outputFormat
                val w = if (f.containsKey("crop-right")) f.getInteger("crop-right") - f.getInteger("crop-left") + 1 else f.getInteger("width")
                val h = if (f.containsKey("crop-bottom")) f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1 else f.getInteger("height")
                onSize(w, h)
            } else return
        }
    }
    override fun close() { running = false; runCatching { worker.join(500) } }
}

class Speaker : AutoCloseable {
    @Volatile var on = false
        set(v) { field = v; if (!v) runCatching { track.pause(); track.flush() } else runCatching { track.play() } }
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(8000).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
        .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(8000, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT), 9600)).build()
    fun play(a: AudioSample) { if (!on) return; val pcm = Alaw.decode(a.data); runCatching { track.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING) } }
    override fun close() { on = false; runCatching { track.release() } }
}

/** Microfone em blocos de 40 ms, no formato da camera. */
class Mic(private val send: (ByteArray) -> Unit, private val failed: (Exception) -> Unit) : AutoCloseable {
    @Volatile private var running = true
    private val worker = Thread({
        var rec: AudioRecord? = null
        try {
            val min = AudioRecord.getMinBufferSize(8000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            @Suppress("MissingPermission")
            rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 8000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, 2560))
            rec.startRecording()
            val pcm = ShortArray(320)
            while (running) {
                var n = 0
                while (n < 320 && running) { val r = rec.read(pcm, n, 320 - n); if (r <= 0) throw IllegalStateException("microfone indispon\u00edvel"); n += r }
                if (running) send(ByteArray(320) { Alaw.encode(pcm[it]) })
            }
        } catch (e: Exception) { if (running) failed(e) } finally { runCatching { rec?.stop() }; rec?.release() }
    }, "guarita-mic").apply { start() }
    override fun close() { running = false; runCatching { worker.join(400) } }
}
