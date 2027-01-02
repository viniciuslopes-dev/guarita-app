package guarita.app

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.exp

enum class Kind { PERSON, ANIMAL, NOTHING }
/** O que o modelo viu numa foto. [box] em fracoes (0..1) da imagem. [people]: todas as pessoas com alguma certeza, a primeira e [box]. */
data class Verdict(val kind: Kind, val score: Float, val box: RectF?, val people: List<RectF> = listOfNotNull(box.takeIf { kind == Kind.PERSON }), val vehicles: List<RectF> = emptyList())

/**
 * Separa pessoa de animal no proprio celular, sem internet.
 * Modelo D-FINE M (Apache 2.0): huggingface.co/onnx-community/dfine_m_obj2coco-ONNX, versao fp16.
 * O modelo S, menor, via "pessoa" em objetos parados a noite. Limites ajustados em 750 fotos reais da camera:
 * abaixo de 0,55 ficam objetos cobertos e cachorro visto de cima. Um cachorro em pe ainda pode passar disso,
 * por isso um animal reconhecido no mesmo lugar derruba a pessoa.
 */
object Vision {
    private const val SIDE = 640
    private const val PERSON_MIN = .55f
    private const val OTHER_MIN = .60f // segunda pessoa em diante
    private const val ANIMAL_MIN = .55f
    private val wheels = listOf(2, 3, 5, 7) // carro, moto, onibus, caminhao
    private val animals = 14..23 // classes de animais do COCO
    private var session: OrtSession? = null

    private fun notes(context: Context) = context.getSharedPreferences("visao2", Context.MODE_PRIVATE)
    /** O que ja foi visto em [name], sem analisar de novo. */
    fun known(context: Context, name: String): Verdict? {
        notes(context).getString(name, null)?.split(';')?.let { p -> runCatching {
            val cut = p.indexOf("V").let { if (it < 0) p.size else it }
            fun rects(t: List<String>) = t.chunked(4).map { b -> RectF(b[0].toFloat(), b[1].toFloat(), b[2].toFloat(), b[3].toFloat()) }
            val boxes = rects(p.subList(2, cut)); val kind = Kind.valueOf(p[0])
            return Verdict(kind, p[1].toFloat(), boxes.firstOrNull(), if (kind == Kind.PERSON) boxes else emptyList(), rects(p.drop(cut + 1)))
        } }
        return null
    }
    fun note(context: Context, name: String, v: Verdict) = notes(context).edit().putString(name, (listOf(v.kind.name, v.score) + v.people.ifEmpty { listOfNotNull(v.box) }.flatMap { listOf(it.left, it.top, it.right, it.bottom) } + "V" + v.vehicles.flatMap { listOf(it.left, it.top, it.right, it.bottom) }).joinToString(";")).apply()

    /** Le do cache ou analisa. Bloqueia. */
    fun look(context: Context, photo: File): Verdict {
        known(context, photo.name)?.let { return it }
        val picture = BitmapFactory.decodeFile(photo.path) ?: throw java.io.IOException("foto ilegivel")
        val v = detect(context, picture)
        note(context, photo.name, v)
        return v
    }

    fun see(context: Context, picture: Bitmap) = detect(context, picture)
    /** Carrega o modelo antes de a foto chegar. */
    @Synchronized fun warm(context: Context): OrtSession { val env = OrtEnvironment.getEnvironment(); return session ?: OrtSession.SessionOptions().use { o -> o.setIntraOpNumThreads(4); env.createSession(context.assets.open("visao.onnx").use { it.readBytes() }, o) }.also { session = it } }
    @Synchronized private fun detect(context: Context, picture: Bitmap): Verdict {
        val env = OrtEnvironment.getEnvironment(); val s = warm(context); val start = System.currentTimeMillis()
        val pixels = IntArray(SIDE * SIDE)
        Bitmap.createScaledBitmap(picture, SIDE, SIDE, true).getPixels(pixels, 0, SIDE, 0, 0, SIDE, SIDE)
        val n = SIDE * SIDE; val input = FloatArray(3 * n)
        for (i in 0 until n) { val p = pixels[i]; input[i] = (p shr 16 and 255) / 255f; input[n + i] = (p shr 8 and 255) / 255f; input[2 * n + i] = (p and 255) / 255f }
        OnnxTensor.createTensor(env, FloatBuffer.wrap(input), longArrayOf(1, 3, SIDE.toLong(), SIDE.toLong())).use { t ->
            s.run(mapOf("pixel_values" to t)).use { r ->
                @Suppress("UNCHECKED_CAST") val logits = (r["logits"].get().value as Array<Array<FloatArray>>)[0]
                @Suppress("UNCHECKED_CAST") val boxes = (r["pred_boxes"].get().value as Array<Array<FloatArray>>)[0]
                return decide(logits, boxes.map { b -> RectF(b[0] - b[2] / 2, b[1] - b[3] / 2, b[0] + b[2] / 2, b[1] + b[3] / 2) }).also { android.util.Log.i("Guarita", "visao: ${it.kind} ${it.score} em ${System.currentTimeMillis() - start} ms") }
            }
        }
    }
    private fun decide(logits: Array<FloatArray>, boxes: List<RectF>): Verdict {
        fun p(x: Float) = 1f / (1f + exp(-x))
        val person = FloatArray(logits.size) { p(logits[it][0]) }
        val animal = FloatArray(logits.size) { i -> p(animals.maxOf { logits[i][it] }) }
        val people = ArrayList<RectF>(); var top = 0f
        for (i in person.indices.sortedByDescending { person[it] }) {
            if (person[i] < if (people.isEmpty()) PERSON_MIN else OTHER_MIN) break
            val rival = boxes.indices.filter { overlap(boxes[i], boxes[it]) > .45f }.maxOfOrNull { animal[it] } ?: 0f
            if (rival < person[i] / 2 && people.none { overlap(it, boxes[i]) > .7f }) { if (people.isEmpty()) top = person[i]; people += boxes[i] }
        }
        if (people.isNotEmpty()) return Verdict(Kind.PERSON, top, people[0], people, logits.indices.filter { i -> wheels.maxOf { p(logits[i][it]) } > .40f }.map { boxes[it] })
        val a = animal.indices.maxBy { animal[it] }
        return if (animal[a] >= ANIMAL_MIN) Verdict(Kind.ANIMAL, animal[a], boxes[a]) else Verdict(Kind.NOTHING, 0f, null)
    }
    private fun overlap(a: RectF, b: RectF): Float {
        val w = minOf(a.right, b.right) - maxOf(a.left, b.left); val h = minOf(a.bottom, b.bottom) - maxOf(a.top, b.top)
        if (w <= 0 || h <= 0) return 0f
        val both = w * h; return both / (a.width() * a.height() + b.width() * b.height() - both)
    }
    /** Devolve a memoria do modelo quando ninguem mais precisa. */
    @Synchronized fun release() { session?.close(); session = null }
}
