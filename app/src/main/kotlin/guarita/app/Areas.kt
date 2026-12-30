package guarita.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import guarita.core.*
import java.io.File
import java.time.LocalDateTime

/** Areas de passagem e de invasao, desenhadas sobre uma foto de base. Tudo fica so neste celular. */
object Areas {
    class Result(val ground: Ground, val name: String? = null, val found: Boolean = true, val why: String = name ?: if (found) "fora das \u00e1reas" else "\u00e2ngulo n\u00e3o reconhecido", val feet: List<Spot> = emptyList())
    private fun prefs(c: Context) = c.getSharedPreferences("areas", Context.MODE_PRIVATE)
    fun base(c: Context, cam: String) = File(c.filesDir, "area_${cam.hashCode()}.jpg")
    fun zones(c: Context, cam: String): List<Zone> = prefs(c).getString("z$cam", null)?.let { runCatching { Zone.read(it) }.getOrNull() } ?: emptyList()
    fun save(c: Context, cam: String, all: List<Zone>) = prefs(c).edit().putString("z$cam", Zone.write(all)).apply()
    fun isOn(c: Context, cam: String) = prefs(c).getBoolean("on$cam", false) && base(c, cam).exists() && zones(c, cam).isNotEmpty()
    fun set(c: Context, cam: String, on: Boolean) = prefs(c).edit().putBoolean("on$cam", on).apply()

    private fun android.graphics.RectF.body() = Body(left, top, right, bottom)
    private var known: Pair<String, Angle.Look>? = null
    /** Le a foto de base uma vez; chame antes, para nao atrasar o aviso. */
    @Synchronized fun warm(c: Context, cam: String): Angle.Look { val f = base(c, cam); val key = f.path + f.lastModified()
        known?.let { if (it.first == key) return it.second }
        return Angle.look(BitmapFactory.decodeFile(f.path) ?: throw java.io.IOException("sem foto de base")).also { known = key to it } }

    /** Diz se as pessoas da foto estavam so de passagem. Qualquer duvida ou erro vira UNKNOWN, que avisa. */
    fun judge(c: Context, cam: String, s: Seen, zones: List<Zone> = zones(c, cam)): Result = runCatching {
        val people = s.verdict!!.people; val photo = BitmapFactory.decodeFile(s.photo!!.path)
        val fit = Angle.fit(warm(c, cam), Angle.look(photo)) ?: return Result(Ground.UNKNOWN, found = false)
        val feet = people.map { b -> feet(b.body(), photo.width.toFloat() / photo.height, s.verdict.vehicles.map { it.body() }, zones, fit::toBase) }; val g = ground(feet, zones)
        val name = when (g) { Ground.UNKNOWN -> null; else -> feet.firstNotNullOfOrNull { f -> f?.let { p -> zones.firstOrNull { it.calm == (g == Ground.CALM) && p in it } } }?.name }
        if (g == Ground.UNKNOWN) Result(g, why = if (feet.any { it == null }) "p\u00e9s n\u00e3o aparecem" else if (feet.all { f -> zones.any { it.calm && f!! in it } }) "perto demais da divisa" else "fora das \u00e1reas") else Result(g, name, feet = feet.filterNotNull())
    }.getOrElse { android.util.Log.w("Guarita", "area", it); Result(Ground.UNKNOWN, found = false) }

    /**
     * Foto para desenhar: a posicao principal. De noite procura uma foto do dia tirada quase do mesmo angulo,
     * porque a diurna reconhece as noturnas e o contrario falha.
     */
    fun choose(c: Context, link: Camera): Bitmap {
        link.goToPlace(Camera.HOME); Thread.sleep(6000)
        val now = link.picture().let { BitmapFactory.decodeByteArray(it, 0, it.size) }; if (bright(now)) return now
        val today = LocalDateTime.now().toLocalDate()
        return daylight(c, link, now, today) ?: daylight(c, link, now, today.minusDays(1)) ?: now
    }
    private class Step(val picture: Bitmap?, val look: Angle.Look, val center: Spot)
    /** Do escuro para o dia quase nada encaixa direto; passa por fotos do meio do caminho, como as do anoitecer. */
    private fun daylight(c: Context, link: Camera, now: Bitmap, day: java.time.LocalDate): Bitmap? {
        val all = runCatching { link.snapshots(day) }.getOrDefault(emptyList()).sortedByDescending { it.begin }
        val left = all.filterIndexed { i, _ -> i % maxOf(1, all.size / 48) == 0 }.mapNotNull { p -> if (Thread.currentThread().isInterrupted) throw InterruptedException()
            runCatching { val f = Snaps.photo(c, link, p); val b = BitmapFactory.decodeFile(f.path); Triple(f, b, Angle.look(b)) }.getOrNull() }.toMutableList()
        val middle = Spot(.5f, .5f); fun off(s: Spot) = Math.hypot((s.x - .5), (s.y - .5) * 9 / 16).toFloat()
        var edge = listOf<Pair<Angle.Look, (Spot) -> Spot?>>(Angle.look(now) to { it }); var best: Bitmap? = null; var least = .2f
        repeat(3) {
            val next = ArrayList<Pair<Angle.Look, (Spot) -> Spot?>>()
            for (e in edge) { val i = left.iterator(); while (i.hasNext()) { if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val (f, b, l) = i.next(); val fit = Angle.fit(e.first, l) ?: continue; val way = { s: Spot -> fit.toBase(s)?.let(e.second) }; val o = off(way(middle) ?: continue); i.remove()
                if (o < .35f && next.size < 6) next += l to way
                if (o < least && bright(b) && Vision.look(c, f).kind != Kind.PERSON) { best = b; least = o } } }
            if (best != null && least < .08f) return best; edge = next
        }
        return best
    }
    /** Foto de dia: colorida e clara. */
    fun bright(b: Bitmap): Boolean { val px = IntArray(160 * 90); Bitmap.createScaledBitmap(b, 160, 90, true).getPixels(px, 0, 160, 0, 0, 160, 90); var light = 0L; var color = 0L
        for (p in px) { val r = p shr 16 and 255; val g = p shr 8 and 255; val l = p and 255; light += (r + g + l) / 3; color += maxOf(r, g, l) - minOf(r, g, l) }
        return color / px.size >= 4 && light / px.size >= 84 }
    fun keepBase(c: Context, cam: String, b: Bitmap) { val f = base(c, cam); val t = File(f.path + ".tmp"); t.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 92, it) }; t.renameTo(f) }
}
