package guarita.core

import java.time.LocalDate
import java.time.LocalDateTime

/** Um ponto do dia para ver: [clip] ja comeca em [at] (ou logo depois, se a gravacao comecou no meio do intervalo). */
data class Mark(val at: LocalDateTime, val until: LocalDateTime, val clip: Clip)

/** O dia dividido em horas, e cada hora em intervalos de [STEP] minutos. So entra o que tem gravacao. */
object Hours {
    const val STEP = 5L
    /** As horas com gravacao, da mais nova para a mais antiga. O primeiro ponto de cada uma serve de capa. */
    fun of(all: List<Clip>, day: LocalDate): List<List<Mark>> { val list = all.sortedBy { it.begin }
        return (23 downTo 0).map { h -> val from = day.atTime(h, 0); (0 until 60 / STEP).mapNotNull { mark(list, from.plusMinutes(it * STEP)) } }.filter { it.isNotEmpty() } }

    private fun mark(list: List<Clip>, from: LocalDateTime): Mark? { val until = from.plusMinutes(STEP)
        // Sobra de menos de 3 s no fim de um arquivo pode nao ter nenhum quadro inteiro: vai para o seguinte.
        val c = list.firstOrNull { it.begin < until && it.end >= from.plusSeconds(3) } ?: return null
        return Mark(maxOf(c.begin, from), until, if (c.begin >= from) c else Clip(c.file, from, c.end, 0)) }
}
