package guarita.core

import kotlin.math.abs

/** Quanto a imagem andou em relacao a foto de referencia, em fracao da largura e da altura. x > 0: o conteudo foi para a direita. */
data class Gap(val x: Float, val y: Float)

/**
 * Traz a camera de volta ao enquadramento da foto de referencia.
 * A camera conta passos do motor e nao sabe quando perdeu a conta: num reinicio repentino, virada para outro lado,
 * todas as posicoes escorregam juntas. Ir e voltar por comando erra ate 5% da largura,
 * conforme o lado de onde ela chega; isso e folga da engrenagem e nao vale corrigir.
 */
class Realign(private val see: () -> Gap?, private val push: (Move, Int, Long) -> Unit, private val home: () -> Unit) {
    enum class End { FINE, FIXED, LOST }
    companion object { fun fine(g: Gap) = abs(g.x) <= .07f && abs(g.y) <= .08f }
    private var side = 1; private var tilt = 1

    /** Em FIXED, a camera esta no lugar certo e falta gravar a posicao. Nos outros, ela fica na posicao gravada. */
    fun run(search: Boolean): End {
        home(); var g = see() ?: (if (search) find() else null) ?: return lost()
        if (fine(g)) return End.FINE
        repeat(18) {
            val wide = abs(g.x) > .03f; val error = if (wide) g.x else g.y
            if (!wide && abs(error) <= .06f) return End.FIXED
            // "Direita" leva o conteudo para a direita e "cima", para baixo; em outra montagem pode ser o contrario.
            val direction = if (wide) (if (error * side > 0) Move.LEFT else Move.RIGHT) else (if (error * tilt > 0) Move.DOWN else Move.UP)
            val speed = if (if (wide) abs(error) > .045f else abs(error) > .3f) 4 else 1; val hold = if (!wide || abs(error) <= .12f) 0L else if (abs(error) > .3f) 700L else 350L
            push(direction, speed, hold); var now = see()
            // Saiu da vista: foi para o lado errado. Desfaz e inverte.
            if (now == null) { push(direction.back(), speed, hold); if (wide) side = -side else tilt = -tilt; now = see() ?: return lost() }
            else { val after = if (wide) now.x else now.y; if (after * error > 0 && abs(after) > abs(error) + .015f) { if (wide) side = -side else tilt = -tilt } }
            g = now
        }
        return if (fine(g)) End.FIXED else lost()
    }
    private fun Move.back() = when (this) { Move.LEFT -> Move.RIGHT; Move.RIGHT -> Move.LEFT; Move.UP -> Move.DOWN; Move.DOWN -> Move.UP; else -> this }
    /** Sem nada em comum com a foto: procura para os dois lados. */
    private fun find(): Gap? { for (d in listOf(Move.LEFT, Move.RIGHT)) { repeat(6) { push(d, 4, 1200); see()?.let { return it } }; home() }; return null }
    private fun lost(): End { home(); return End.LOST }
}
