package guarita.core

import java.time.LocalDate
import java.time.LocalDateTime

/** Um ponto do dia para ver: [clip] ja comeca em [at] (ou logo depois, se a gravacao comecou no meio do intervalo). */
data class Mark(val at: LocalDateTime, val until: LocalDateTime, val clip: Clip)

/** Movimento seguido: [clip] comeca em [at], e [scenes] sao os arquivos que a camera gravou por causa dele. */
data class Motion(val at: LocalDateTime, val clip: Clip, val scenes: List<Clip>)

/** O dia dividido em horas, e cada hora em intervalos de [STEP] minutos. So entra o que tem gravacao. */
object Hours {
    const val STEP = 5L
    private const val JOIN = 5L
    /** As horas com gravacao, da mais nova para a mais antiga. O primeiro ponto de cada uma serve de capa. */
    fun of(all: List<Clip>, day: LocalDate): List<List<Mark>> { val list = all.sortedBy { it.begin }
        return (23 downTo 0).map { h -> val from = day.atTime(h, 0); (0 until 60 / STEP).mapNotNull { mark(list, from.plusMinutes(it * STEP)) } }.filter { it.isNotEmpty() } }

    /** Os movimentos de [from] ate [until], em ordem. A camera corta um movimento longo em varios arquivos: os colados contam como um so. */
    fun moves(events: List<Clip>, from: LocalDateTime, until: LocalDateTime): List<Motion> {
        val groups = ArrayList<MutableList<Clip>>()
        // Como nos intervalos: sobra de menos de 3 s do movimento anterior nao conta.
        events.filter { it.begin < until && it.end >= from.plusSeconds(3) }.sortedBy { it.begin }.forEach { c -> val last = groups.lastOrNull()
            if (last != null && c.begin <= last.maxOf { it.end }.plusSeconds(JOIN)) last += c else groups += mutableListOf(c) }
        return groups.map { g -> val c = g[0]; val at = maxOf(c.begin, from); Motion(at, if (c.begin >= from) c else Clip(c.file, from, c.end, 0), g) } }

    private fun mark(list: List<Clip>, from: LocalDateTime): Mark? { val until = from.plusMinutes(STEP)
        // Sobra de menos de 3 s no fim de um arquivo pode nao ter nenhum quadro inteiro: vai para o seguinte.
        val c = list.firstOrNull { it.begin < until && it.end >= from.plusSeconds(3) } ?: return null
        return Mark(maxOf(c.begin, from), until, if (c.begin >= from) c else Clip(c.file, from, c.end, 0)) }
}
