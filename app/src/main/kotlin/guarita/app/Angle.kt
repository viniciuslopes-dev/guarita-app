package guarita.app

import android.graphics.Bitmap
import guarita.core.Spot
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.calib3d.Calib3d
import org.opencv.core.*
import org.opencv.features2d.BFMatcher
import org.opencv.features2d.SIFT
import org.opencv.imgproc.Imgproc

/**
 * Descobre para onde a camera estava virada, comparando a foto com a de base. A camera nao informa o angulo.
 * Medido com 87 fotos reais de um dia: com base diurna, 83 encaixaram (de dia, a noite e em preto e branco) e
 * a linha do portao caiu no lugar; com base noturna, so um terco. Encaixes com menos de 25 pontos chegaram a errar.
 */
object Angle {
    private const val W = 800; private const val H = 448
    private const val ENOUGH = 25
    private val ready by lazy { OpenCVLoader.initLocal() }

    class Look internal constructor(internal val points: Array<Point>, internal val marks: Mat)
    /** [points] pontos iguais nas duas fotos; [shift] quanto o centro andou, em fracao da largura. */
    class Fit internal constructor(private val back: DoubleArray, val points: Int, val shift: Float) {
        /** Leva um ponto da foto para a foto de base. */
        fun toBase(p: Spot): Spot? {
            val x = p.x * W.toDouble(); val y = p.y * H.toDouble(); val w = back[6] * x + back[7] * y + back[8]
            if (w <= 1e-6) return null
            return Spot(((back[0] * x + back[1] * y + back[2]) / w / W).toFloat(), ((back[3] * x + back[4] * y + back[5]) / w / H).toFloat())
        }
    }

    fun look(picture: Bitmap): Look {
        check(ready) { "OpenCV" }
        val m = Mat(); Utils.bitmapToMat(picture.copy(Bitmap.Config.ARGB_8888, false), m)
        val g = Mat(); Imgproc.resize(m, m, Size(W.toDouble(), H.toDouble())); Imgproc.cvtColor(m, g, Imgproc.COLOR_RGBA2GRAY)
        Imgproc.GaussianBlur(g, g, Size(0.0, 0.0), .8); Imgproc.createCLAHE(3.0, Size(8.0, 8.0)).apply(g, g)
        // A data e o nome que a camera escreve sao iguais em todas as fotos: encaixariam sempre.
        val mask = Mat(H, W, CvType.CV_8U, Scalar(255.0)); fun hide(x: Int, y: Int, w: Int, h: Int) = mask.submat(Rect(x, y, w, h)).setTo(Scalar(0.0))
        hide(540, 20, 260, 40); hide(0, 405, 150, 43); hide(0, 0, W, 4)
        val k = MatOfKeyPoint(); val d = Mat(); SIFT.create(2500, 3, .02, 10.0, 1.6).detectAndCompute(g, mask, k, d)
        return Look(k.toArray().map { it.pt }.toTypedArray(), d).also { listOf(m, g, mask, k).forEach { x -> x.release() } }
    }

    /** Nulo quando as fotos nao tem o bastante em comum. */
    fun fit(base: Look, photo: Look): Fit? {
        if (base.points.size < ENOUGH || photo.points.size < ENOUGH) return null
        val pairs = ArrayList<MatOfDMatch>(); BFMatcher.create(Core.NORM_L2, false).knnMatch(base.marks, photo.marks, pairs, 2)
        val good = pairs.mapNotNull { p -> p.toArray().let { if (it.size == 2 && it[0].distance < .75f * it[1].distance) it[0] else null } }; pairs.forEach { it.release() }
        if (good.size < ENOUGH) return null
        val inside = Mat()
        val h = Calib3d.findHomography(MatOfPoint2f(*good.map { base.points[it.queryIdx] }.toTypedArray()), MatOfPoint2f(*good.map { photo.points[it.trainIdx] }.toTypedArray()), Calib3d.RANSAC, 6.0, inside)
        val n = if (h.empty()) 0 else Core.countNonZero(inside); if (n < ENOUGH) return null
        val corners = MatOfPoint2f(Point(0.0, 0.0), Point(W.toDouble(), 0.0), Point(W.toDouble(), H.toDouble()), Point(0.0, H.toDouble())); val q = MatOfPoint2f(); Core.perspectiveTransform(corners, q, h)
        // Uma camera que so gira nao vira a imagem do avesso nem muda muito o tamanho dela.
        val size = Imgproc.contourArea(q) / (W * H); if (size !in .4..2.5 || !Imgproc.isContourConvex(MatOfPoint(*q.toArray()))) return null
        val c = q.toArray().let { a -> Math.hypot(a.sumOf { it.x } / 4 - W / 2, a.sumOf { it.y } / 4 - H / 2) / W }
        val back = DoubleArray(9); h.inv().apply { convertTo(this, CvType.CV_64F) }.get(0, 0, back)
        // Mantem positivo o divisor no centro da foto, para reconhecer pontos que ficaram "atras" da camera.
        val s = back[6] * W / 2 + back[7] * H / 2 + back[8]; if (s < 0) for (i in back.indices) back[i] = -back[i]
        return Fit(back, n, c.toFloat())
    }
}
