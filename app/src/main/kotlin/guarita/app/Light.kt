package guarita.app

import android.appwidget.AppWidgetHost
import android.appwidget.AppWidgetHostView
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.TextView
import java.io.File
import java.time.LocalTime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Acende a luz executando uma cena do NovaDigital. O app dele oferece um widget com as cenas
 * "tocar para executar"; guardamos esse widget aqui dentro e tocamos na cena escolhida.
 */
object Light {
    val provider = ComponentName("nova.digital.smart", "com.thingclips.smart.scene.widget.SceneAppWidget")
    private const val HOST = 357
    private val main = Handler(Looper.getMainLooper())
    private fun prefs(c: Context) = c.getSharedPreferences("luz", Context.MODE_PRIVATE)
    fun scene(c: Context): String? = prefs(c).getString("cena", null)
    fun choose(c: Context, name: String) = prefs(c).edit().putString("cena", name).apply()
    fun isOn(c: Context, cam: String) = prefs(c).getBoolean("ligada_$cam", false)
    fun set(c: Context, cam: String, on: Boolean) = prefs(c).edit().putBoolean("ligada_$cam", on).apply()

    private fun info(c: Context): AppWidgetProviderInfo? = AppWidgetManager.getInstance(c).installedProviders.find { it.provider == provider }
    fun available(c: Context) = info(c) != null
    /** Widget ja autorizado, se houver. */
    fun widget(c: Context): Int? = prefs(c).getInt("widget", 0).takeIf { it != 0 && AppWidgetManager.getInstance(c).getAppWidgetInfo(it) != null }
    fun reserve(c: Context) = AppWidgetHost(c.applicationContext, HOST).allocateAppWidgetId()
    fun bind(c: Context, id: Int) = AppWidgetManager.getInstance(c).bindAppWidgetIdIfAllowed(id, provider)
    fun keep(c: Context, id: Int) = prefs(c).edit().putInt("widget", id).apply()
    fun discard(c: Context, id: Int) = AppWidgetHost(c.applicationContext, HOST).deleteAppWidgetId(id)

    /** Nomes das cenas que o NovaDigital mostra. Bloqueia. */
    fun scenes(c: Context): List<String> = visit(c, 8_000) { names -> names.keys.sortedBy { it.startsWith("Deslig", true) }.takeIf { it.isNotEmpty() } } ?: emptyList()
    /** Executa a cena escolhida. Falso se ela nao apareceu. Bloqueia. */
    fun turnOn(c: Context): Boolean = Ready(c).fire()
    /** Deixa a cena pronta para tocar enquanto a foto ainda esta sendo conferida. Nada e executado ate [fire]. */
    class Ready(c: Context) {
        private val button = java.util.concurrent.FutureTask { scene(c)?.let { want -> visit(c, 12_000, settle = false) { names -> names[want] } } }.also { Thread(it, "guarita-luz").start() }
        fun fire(): Boolean {
            val press = runCatching { button.get() }.getOrNull() ?: return false; val done = CountDownLatch(1); var ok = false
            main.post { ok = runCatching { press() }.onFailure { android.util.Log.w("Guarita", "cena", it) }.isSuccess; done.countDown() }
            return done.await(3, TimeUnit.SECONDS) && ok
        }
    }
    /** Ultima vez que a luz foi acionada sozinha e quanto demorou desde o aviso da camera. */
    fun note(c: Context, text: String) = prefs(c).edit().putString("ultima", text).apply()
    fun lastNote(c: Context): String? = prefs(c).getString("ultima", null)

    private fun <T : Any> visit(context: Context, limitMs: Long, settle: Boolean = true, look: (Map<String, () -> Unit>) -> T?): T? {
        val c = context.applicationContext; val id = widget(c) ?: return null
        val done = CountDownLatch(1); var result: T? = null
        main.post {
            val host = AppWidgetHost(c, HOST); val until = System.currentTimeMillis() + limitMs
            fun finish() { runCatching { host.stopListening() }; done.countDown() }
            try {
                host.startListening(); val view = host.createView(c, id, AppWidgetManager.getInstance(c).getAppWidgetInfo(id))
                var last: Set<String> = emptySet()
                fun poll() {
                    try {
                        // Sem tela: mede e posiciona a mao, alto o bastante para caber toda a lista.
                        view.forceLayout(); view.measure(View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(5000, View.MeasureSpec.EXACTLY)); view.layout(0, 0, 1000, 5000)
                        val now = read(view)
                        if (now.isNotEmpty() && (!settle || now.keys == last)) result = look(now)
                        last = now.keys
                    } catch (e: Exception) { android.util.Log.w("Guarita", "cena", e) }
                    if (result != null || System.currentTimeMillis() > until) finish() else main.postDelayed(::poll, 250)
                }
                poll()
            } catch (e: Exception) { android.util.Log.w("Guarita", "widget", e); finish() }
        }
        done.await(limitMs + 3000, TimeUnit.MILLISECONDS); return result
    }
    /** Nome de cada cena e o que tocar para executa-la. */
    private fun read(root: AppWidgetHostView): Map<String, () -> Unit> {
        val found = LinkedHashMap<String, () -> Unit>()
        fun all(v: View): Sequence<View> = sequence { yield(v); if (v is ViewGroup) for (i in 0 until v.childCount) yieldAll(all(v.getChildAt(i))) }
        all(root).filterIsInstance<AdapterView<*>>().forEach { grid -> for (i in 0 until grid.childCount) {
            val child = grid.getChildAt(i); val item = all(child).toList()
            val name = item.filterIsInstance<TextView>().firstOrNull { !it.text.isNullOrBlank() }?.text?.toString() ?: continue
            // O toque pode estar no item ou na propria grade.
            val button = item.firstOrNull { it.hasOnClickListeners() }; val place = grid.firstVisiblePosition + i
            found[name] = { if (button != null) button.performClick() else grid.performItemClick(child, place, grid.getItemIdAtPosition(place)) }
        } }
        return found
    }

    /**
     * Esta escuro na camera? Medido em quatro noites de fotos: sem cor e infravermelho; com a luz branca
     * da camera a media fica abaixo de 85, e de dia acima. A hora evita engano com sombra no meio do dia.
     */
    fun mayBeDark(at: LocalTime) = at.hour !in 8..16
    fun dark(photo: File, at: LocalTime): Boolean {
        if (!mayBeDark(at)) return false
        if (at >= LocalTime.of(20, 30) || at.hour < 5) return true
        val b = Bitmap.createScaledBitmap(BitmapFactory.decodeFile(photo.path) ?: return false, 160, 90, true)
        val px = IntArray(160 * 90); b.getPixels(px, 0, 160, 0, 0, 160, 90); var light = 0L; var color = 0L
        for (p in px) { val r = p shr 16 and 255; val g = p shr 8 and 255; val l = p and 255; light += (r + g + l) / 3; color += maxOf(r, g, l) - minOf(r, g, l) }
        return color / px.size < 4 || light / px.size < 84
    }
}
