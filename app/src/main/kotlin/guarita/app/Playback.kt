package guarita.app

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import guarita.core.*
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/** Quem desenha video em uma superficie. */
interface Painter { fun attach(s: Surface?) }

/**
 * Toca uma gravacao com pausa, velocidade e posicao exata. Para ir a um ponto, decodifica desde o
 * quadro-chave anterior sem mostrar nada e so desenha o quadro pedido, tambem com o video pausado.
 */
class Playback(private var file: ClipFile, private val onSize: (Int, Int) -> Unit, private val onTime: (Long) -> Unit, private val onEnd: () -> Unit) : Painter, AutoCloseable {
    private val gate = Any()
    private val speaker = Speaker()
    private val wanted = AtomicLong(0)
    @Volatile private var surface: Surface? = null
    @Volatile private var running = true
    @Volatile private var clockAt = 0L // 0: recomeca a contar do quadro atual
    @Volatile var playing = true; set(v) { field = v; clockAt = 0; speaker.on = v && speed == 1f }
    @Volatile var speed = 1f; set(v) { field = v; clockAt = 0; speaker.on = playing && v == 1f }

    private var codec: MediaCodec? = null; private var used: Surface? = null
    private var next = 0; private var pos = 0L; private var target = 0L; private var shown = false; private var fed = false; private var from = 0L
    private var held = -1; private var heldAt = 0L; private val info = MediaCodec.BufferInfo()
    private val sound = ArrayDeque<ClipFile.Item>()
    private val worker = Thread(::loop, "guarita-gravacao").apply { start() }
    init { speaker.on = true }

    /** Troca por uma copia completa do mesmo video, sem sair do ponto atual. */
    fun swap(better: ClipFile) = synchronized(gate) { drop(); file = better; next = 0; fed = false; sound.clear(); wanted.compareAndSet(-1, pos) }
    fun seek(us: Long) { wanted.set(us.coerceAtLeast(0)) }
    override fun attach(s: Surface?) { surface = s; if (s == null) synchronized(gate) { drop() } }

    private fun loop() {
        while (running) {
            val pause = synchronized(gate) { try { step() } catch (e: Exception) { if (running) android.util.Log.w("Guarita", "gravacao reiniciada", e); drop(); 200L } }
            if (pause > 0) runCatching { Thread.sleep(pause) }
        }
        synchronized(gate) { drop() }
    }
    private fun drop() { val c = codec ?: return; codec = null; held = -1; runCatching { c.stop() }; runCatching { c.release() }; wanted.compareAndSet(-1, pos) }

    /** Um passo; devolve quantos ms descansar. */
    private fun step(): Long {
        val s = surface
        if (codec != null && s !== used) drop()
        if (s == null || !s.isValid) return 30
        // Ao arrastar a barra chegam muitos pedidos: termina o atual e pula direto para o ultimo.
        if (wanted.get() >= 0 && (shown || codec == null)) goTo(wanted.getAndSet(-1))
        if (!playing && shown) return 15
        val c = codec ?: open(s) ?: return 40
        val waiting = feed(c)
        if (held < 0) take(c)
        if (held < 0) return if (waiting) { clockAt = 0; 30 } else if (shown) 3 else 1
        if (shown) {
            val now = System.nanoTime() / 1000
            if (clockAt == 0L) { clockAt = now; from = pos }
            hush(from + ((now - clockAt) * speed).toLong())
            val due = clockAt + ((heldAt - from) / speed).toLong()
            if (due - now > 1500) return ((due - now) / 1000).coerceIn(1, 12)
        }
        c.releaseOutputBuffer(held, true); held = -1; pos = heldAt
        if (!shown) { shown = true; clockAt = 0 }
        onTime(pos)
        return 0
    }
    private fun goTo(us: Long) {
        // O ultimo quadro fica um pouco antes do fim.
        val to = us.coerceIn(0, maxOf(0, file.lengthUs - 200_000)); val key = file.seek(to); val c = codec
        if (c == null || fed || to < pos || key > next) { c?.flush(); held = -1; next = key; fed = false }
        else if (held >= 0 && heldAt < to - 1000) { c.releaseOutputBuffer(held, false); held = -1 }
        sound.clear(); target = to; shown = false; clockAt = 0
    }
    private fun open(s: Surface): MediaCodec? {
        while (true) { val i = file.item(next) ?: return null; if (i.key) break; next++ }
        val v = file.sample(file.item(next)!!) as VideoSample; val size = Nal.size(v.codec, v.data) ?: ((v.width.takeIf { it >= 160 } ?: 1920) to (v.height.takeIf { it >= 120 } ?: 1080))
        val f = MediaFormat.createVideoFormat(v.codec.mime, size.first, size.second); f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 4 * 1024 * 1024)
        Nal.config(v.codec, v.data).forEachIndexed { i, b -> f.setByteBuffer("csd-$i", ByteBuffer.wrap(b)) }
        val c = MediaCodec.createDecoderByType(v.codec.mime); codec = c; used = s; fed = false; shown = false
        c.configure(f, s, null, 0); c.start(); return c
    }
    /** Entrega quadros ao decodificador. Verdadeiro se falta baixar mais. */
    private fun feed(c: MediaCodec): Boolean {
        repeat(8) {
            if (fed) return false
            val i = file.item(next)
            if (i == null) { if (!file.complete) return true; val slot = c.dequeueInputBuffer(0); if (slot >= 0) { c.queueInputBuffer(slot, 0, 0, pos, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }; return false }
            if (i.video) {
                val slot = c.dequeueInputBuffer(0); if (slot < 0) return false
                val d = file.read(i); val b = c.getInputBuffer(slot)!!; b.clear(); val n = if (d.size <= b.capacity()) d.size else 0; b.put(d, 0, n)
                c.queueInputBuffer(slot, 0, n, i.timeUs, 0)
            } else if (i.timeUs >= target) sound.addLast(i)
            next++
        }
        return false
    }
    private fun take(c: MediaCodec) {
        while (held < 0) {
            val o = c.dequeueOutputBuffer(info, 2000)
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val f = c.outputFormat
                if (f.containsKey("crop-right")) onSize(f.getInteger("crop-right") - f.getInteger("crop-left") + 1, f.getInteger("crop-bottom") - f.getInteger("crop-top") + 1) else onSize(f.getInteger("width"), f.getInteger("height"))
            } else if (o >= 0) {
                val last = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                if (info.size > 0 && (info.presentationTimeUs >= target - 1000 || last)) { held = o; heldAt = info.presentationTimeUs } else c.releaseOutputBuffer(o, false)
                if (last) { shown = true; if (playing) { playing = false; onEnd() }; return }
            } else return
        }
    }
    private fun hush(now: Long) { while (true) { val i = sound.firstOrNull() ?: return; if (i.timeUs > now) return; sound.removeFirst(); if (speed == 1f && playing) speaker.play(file.sample(i) as AudioSample) } }
    override fun close() { running = false; runCatching { worker.join(800) }; speaker.close() }
}
