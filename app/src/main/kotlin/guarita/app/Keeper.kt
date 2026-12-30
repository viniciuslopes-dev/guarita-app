package guarita.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import guarita.core.*
import java.io.File

/**
 * Mantem as posicoes no lugar. A camera guarda contagem de passos, nao imagem, e as vezes perde a conta; aqui
 * fica a foto de cada posicao, tirada quando a pessoa a definiu, e a conferencia e feita por ela.
 */
object Keeper {
    class Interrupted : Exception()
    class Report(val end: Realign.End, val bright: Boolean)
    /** Telas ao vivo abertas: com alguem olhando, a camera nao se mexe sozinha. */
    @Volatile var watching = 0
    private const val REFS = 6
    private fun prefs(c: Context) = c.getSharedPreferences("vigia", Context.MODE_PRIVATE)
    private fun file(c: Context, cam: String, id: Int, n: Int) = File(c.filesDir, "ref_${cam.hashCode()}_${id}_$n.jpg")
    private fun key(cam: String, id: Int, n: Int) = "$cam/$id/$n"

    fun has(c: Context, cam: String, id: Int = Camera.HOME) = file(c, cam, id, 0).exists()
    fun isOn(c: Context, cam: String) = has(c, cam) && prefs(c).getBoolean("on$cam", true)
    fun set(c: Context, cam: String, on: Boolean) = prefs(c).edit().putBoolean("on$cam", on).apply()
    /** A pessoa deixou a camera virada para outro lado de proposito. */
    fun park(c: Context, cam: String, on: Boolean) { if (parked(c, cam) != on) prefs(c).edit().putBoolean("p$cam", on).apply() }
    fun parked(c: Context, cam: String) = prefs(c).getBoolean("p$cam", false)

    /** A pessoa definiu a posicao agora: esta passa a ser a foto que vale. */
    @Synchronized fun adopt(c: Context, cam: String, id: Int, picture: ByteArray, older: ByteArray? = null) {
        forget(c, cam, id); write(file(c, cam, id, 0), picture)
        // Definir de novo a mesma vista a noite nao joga fora a foto do dia, que reconhece muito melhor.
        if (older != null) runCatching { val r = Refs(c, cam, id); r.gap(older)?.let(r::learn); android.util.Log.i("Guarita", "foto anterior: ${r.points} pontos") }
    }
    @Synchronized fun forget(c: Context, cam: String, id: Int) { val e = prefs(c).edit(); (0 until REFS).forEach { file(c, cam, id, it).delete(); e.remove(key(cam, id, it)) }; e.apply() }
    private fun write(f: File, d: ByteArray) { val t = File(f.path + ".tmp"); t.writeBytes(d); t.renameTo(f) }

    /** Fotos de referencia: a primeira e a da pessoa; as outras sao do mesmo lugar em outra luz, com o desvio de cada uma. */
    private class Refs(val c: Context, val cam: String, val id: Int) {
        var day = false
        val all = (0 until REFS).mapNotNull { n -> val f = file(c, cam, id, n); if (!f.exists()) null else BitmapFactory.decodeFile(f.path)?.let { b -> if (Areas.bright(b)) day = true;
            val own = prefs(c).getString(key(cam, id, n), null)?.split(';')?.map { it.toFloat() } ?: listOf(0f, 0f); Angle.look(b) to Gap(own[0], own[1]) } }
        var points = 0; var bright = false; var data = ByteArray(0)
        fun gap(d: ByteArray): Gap? {
            val b: Bitmap = BitmapFactory.decodeByteArray(d, 0, d.size) ?: return null; data = d; bright = Areas.bright(b); points = 0
            val l = Angle.look(b); var best: Gap? = null
            for ((r, own) in all) { val f = Angle.fit(r, l) ?: continue; if (f.points <= points) continue; val m = f.toBase(Spot(.5f, .5f)) ?: continue; points = f.points; best = Gap(.5f - m.x + own.x, .5f - m.y + own.y) }
            return best
        }
        /** Guarda a mesma vista em outra luz, para reconhecer melhor da proxima vez. */
        fun learn(g: Gap) { if (points >= 90 || all.size >= REFS || !Realign.fine(g)) return
            val n = (1 until REFS).firstOrNull { !file(c, cam, id, it).exists() } ?: return
            write(file(c, cam, id, n), data); prefs(c).edit().putString(key(cam, id, n), "${g.x};${g.y}").apply() }
    }

    /** Olha sem mexer. Nulo: nao reconheceu. */
    @Synchronized fun peek(c: Context, cam: String, link: Camera): Gap? { val r = Refs(c, cam, Camera.HOME); return r.gap(link.picture())?.also(r::learn) }

    /** Vai ate a posicao, compara com a foto e, se escorregou, corrige e grava de novo. [stop] interrompe sem gravar. */
    @Synchronized fun realign(c: Context, cam: String, link: Camera, id: Int = Camera.HOME, search: Boolean = true, stop: () -> Boolean = { false }): Report {
        val refs = Refs(c, cam, id); if (refs.all.isEmpty()) return Report(Realign.End.LOST, false); var last: Gap? = null; val path = StringBuilder()
        fun rest(ms: Long) { val end = System.currentTimeMillis() + ms; while (System.currentTimeMillis() < end) { if (stop()) throw Interrupted(); Thread.sleep(100) } }
        val end = Realign({ if (stop()) throw Interrupted(); last = refs.gap(link.picture()); path.append(last?.let { " %.2f/%.2f".format(java.util.Locale.ROOT, it.x, it.y) } ?: " ?"); last },
            { m, speed, ms -> link.move(m, speed); try { Thread.sleep(maxOf(ms, 200)) /* mais curto, ela as vezes ignora; ate 0,3 s anda sempre o passo minimo */ } finally { link.stopMoving(m) }; rest(1200) },
            { link.goToPlace(id); rest(8000) }).run(search && refs.day) // so com foto do dia vale a pena sair procurando
        if (end == Realign.End.FIXED) { if (stop()) throw Interrupted(); link.savePlace(id, if (id == Camera.HOME) null else link.places().find { it.id == id }?.name?.ifEmpty { null }) }
        if (end != Realign.End.LOST) last?.let(refs::learn)
        android.util.Log.i("Guarita", "posicao $id: $end desvio$path pontos ${refs.points}")
        return Report(end, refs.bright)
    }
}
