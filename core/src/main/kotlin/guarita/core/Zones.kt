package guarita.core

import org.json.JSONArray
import org.json.JSONObject

/** Ponto em fracoes (0..1) da imagem. */
data class Spot(val x: Float, val y: Float)
/** Area desenhada sobre a foto de base. [calm]: passagem normal (calcada); senao, invasao. */
data class Zone(val name: String, val calm: Boolean, val points: List<Spot>) {
    operator fun contains(p: Spot): Boolean {
        var inside = false; var j = points.lastIndex
        for (i in points.indices) { val a = points[i]; val b = points[j]
            if ((a.y > p.y) != (b.y > p.y) && p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x) inside = !inside
            j = i }
        return inside
    }
    companion object {
        fun write(all: List<Zone>): String = JSONArray().apply { all.forEach { z -> put(JSONObject().put("nome", z.name).put("passagem", z.calm).put("pontos", JSONArray().apply { z.points.forEach { put(it.x.toDouble()); put(it.y.toDouble()) } })) } }.toString()
        fun read(text: String): List<Zone> = JSONArray(text).let { a -> (0 until a.length()).map { i -> a.getJSONObject(i).run { val p = getJSONArray("pontos")
            Zone(getString("nome"), getBoolean("passagem"), (0 until p.length() step 2).map { Spot(p.getDouble(it).toFloat(), p.getDouble(it + 1).toFloat()) }) } } }
    }
}
/** Onde estavam as pessoas de uma foto. So [CALM] cala o aviso. */
enum class Ground { CALM, INTRUDED, UNKNOWN }

/**
 * [feet]: onde cada pessoa pisa, ja na foto de base; nulo quando nao deu para saber.
 * Na duvida nunca responde CALM: basta uma pessoa fora das passagens para avisar.
 */
fun ground(feet: List<Spot?>, zones: List<Zone>): Ground = when {
    feet.any { f -> f != null && zones.any { !it.calm && f in it } } -> Ground.INTRUDED
    feet.isNotEmpty() && feet.all { f -> f != null && zones.any { it.calm && f in it } && !nearIntrusion(f, zones) } -> Ground.CALM
    else -> Ground.UNKNOWN
}
/** Folga na divisa: com moto ou carro fora do lugar da foto de base, o encaixe chega a errar alguns pontos. */
private const val SLACK = .04f
private fun nearIntrusion(f: Spot, zones: List<Zone>) = listOf(Spot(f.x, f.y + SLACK), Spot(f.x, f.y - SLACK), Spot(f.x + SLACK, f.y), Spot(f.x - SLACK, f.y)).any { p -> zones.any { !it.calm && p in it } }

/** Caixa de uma pessoa ou veiculo, em fracoes da foto. */
data class Body(val left: Float, val top: Float, val right: Float, val bottom: Float)
/**
 * Onde a pessoa pisa, na foto de base: meio da base da caixa. Nulo se os pes nao aparecem:
 * colados na borda de baixo; corpo baixo e largo (atras de um obstaculo deu 0,9 a 1,6 de altura/largura, na calcada
 * 1,9 a 3,6); ou atras de um veiculo que nao esta, ele mesmo, numa passagem. [ratio]: largura/altura da foto.
 */
fun feet(b: Body, ratio: Float, vehicles: List<Body>, zones: List<Zone>, toBase: (Spot) -> Spot?): Spot? {
    if (b.bottom > .985f || (b.bottom - b.top) / ((b.right - b.left) * ratio) < 1.75f) return null
    val p = Spot((b.left + b.right) / 2, b.bottom)
    val hidden = vehicles.filter { v -> p.x in v.left..v.right && p.y in v.top..v.bottom }.any { v ->
        val ground = if (v.bottom > .985f) null else toBase(Spot((v.left + v.right) / 2, v.bottom)); ground == null || zones.none { it.calm && ground in it } }
    return if (hidden) null else toBase(p)
}

/**
 * Percebe quem para do lado de fora, junto a divisa. Distancias em fracao da largura da foto.
 * Com alguem parado, o pe medido variou ate .08; quem so passa anda mais que .12 em 20 s.
 */
class Loiter(private val stayMs: Long = 20_000, private val gapMs: Long = 10_000) {
    private class Mark(val at: Spot, val since: Long, var last: Long)
    private val marks = ArrayList<Mark>()
    /** [feet] de uma foto em que todos estavam em passagem. Verdadeiro se alguem ja esta parado ha tempo demais. */
    fun see(now: Long, feet: List<Spot>, zones: List<Zone>): Boolean {
        marks.removeAll { now - it.last > gapMs }
        return feet.filter { near(it, zones) }.map { f -> val m = marks.filter { far(it.at, f) <= .12f }.minByOrNull { far(it.at, f) } ?: Mark(f, now, now).also { marks += it }
            m.last = now; now - m.since >= stayMs }.any { it }
    }
    /** Ha alguem junto a divisa agora ha pouco? */
    fun watching(now: Long) = marks.any { now - it.last <= gapMs }
    companion object {
        private const val TALL = 9f / 16
        private fun far(a: Spot, b: Spot) = Math.hypot((a.x - b.x).toDouble(), ((a.y - b.y) * TALL).toDouble()).toFloat()
        /** Ate .14 de uma area de invasao: a calcada em frente ao portao, nao a rua. */
        fun near(f: Spot, zones: List<Zone>) = zones.filter { !it.calm }.any { z -> z.points.indices.any { i -> val a = z.points[i]; val b = z.points[(i + 1) % z.points.size]
            val dx = b.x - a.x; val dy = (b.y - a.y) * TALL; val t = (((f.x - a.x) * dx + (f.y - a.y) * TALL * dy) / (dx * dx + dy * dy).coerceAtLeast(1e-9f)).coerceIn(0f, 1f)
            far(f, Spot(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)) <= .14f } }
    }
}
