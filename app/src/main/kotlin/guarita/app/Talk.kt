package guarita.app

import android.content.Context
import guarita.core.Camera
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/** Fala pela camera. Cada fala usa uma conexao propria; a proxima ja fica pronta para nao haver espera. */
class Talk(private val context: Context, private val cam: Saved) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor()
    private var ready: Camera? = null
    @Volatile private var closed = false
    private fun usable(c: Camera?) = c != null && !lost.get()
    private var lost = AtomicBoolean()
    private fun connect(): Camera {
        ready?.let { if (usable(it)) return it; it.close(); ready = null }
        var error: Exception? = null
        // A camera as vezes demora a atender logo depois de uma fala.
        for (round in 0 until 2) try {
            val gone = AtomicBoolean(); return Connect.open(context, cam).also { c -> c.onLost = { gone.set(true) }; lost = gone; ready = c }
        } catch (e: Exception) { error = e; Thread.sleep(400) }
        throw error!!
    }
    fun prepare() { if (!closed) worker.execute { if (!closed) runCatching { connect() } } }
    /** Fala ate [stop] virar verdadeiro. [live] avisa a hora de comecar; [failed] diz por que nao deu. */
    fun speak(stop: AtomicBoolean, live: () -> Unit, failed: (String) -> Unit) = worker.execute {
        if (closed || stop.get()) return@execute
        try {
            val c = connect(); if (stop.get()) return@execute
            ready = null
            try {
                c.startTalking(); var broken = false; var sent = 0
                val mic = Mic({ if (runCatching { c.say(it) }.isSuccess) { if (sent++ == 0) live() } }, { broken = true; stop.set(true) })
                while (!stop.get() && !closed) Thread.sleep(20)
                mic.close(); Thread.sleep(600) // o fim da frase ainda esta tocando la
                c.stopTalking(); Thread.sleep(150)
                android.util.Log.i("Guarita", "fala: $sent blocos, microfone falhou=$broken")
                if (broken) failed("N\u00e3o consegui usar o microfone")
            } finally { c.close() }
        } catch (e: Exception) { android.util.Log.w("Guarita", "fala", e); failed("N\u00e3o consegui falar: ${e.plain()}") }
        if (!closed) prepare()
    }
    override fun close() { closed = true; worker.execute { ready?.close(); ready = null }; worker.shutdown() }
}
