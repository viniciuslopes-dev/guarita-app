package guarita.core

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class HoursTest {
    private val day = LocalDate.of(2026, 12, 31)
    private fun clip(name: String, h: Int, m: Int, s: Int, seconds: Long) = day.atTime(h, m, s).let { Clip(name, it, it.plusSeconds(seconds), 1000) }

    @Test fun intervaloComecaNoMeioDoArquivo() {
        val h = Hours.of(listOf(clip("b", 9, 3, 0, 300), clip("a", 8, 58, 0, 300)), day)
        assertEquals(listOf(9, 8), h.map { it[0].at.hour })
        // 9:00 sai do arquivo das 8:58, ja recortado; 9:05 sai do meio do seguinte.
        assertEquals(listOf("a", "b"), h[0].map { it.clip.file }); assertEquals(day.atTime(9, 0), h[0][0].clip.begin); assertEquals(day.atTime(9, 3), h[0][0].clip.end)
        assertEquals(day.atTime(9, 5), h[0][1].clip.begin); assertEquals(0L, h[0][1].clip.bytes)
        assertEquals(listOf(day.atTime(8, 58)), h[1].map { it.at }); assertEquals(1000L, h[1][0].clip.bytes)
    }
    @Test fun semGravacaoNaoApareceENaoUsaSobraDeSegundos() {
        assertTrue(Hours.of(emptyList(), day).isEmpty())
        val h = Hours.of(listOf(clip("a", 10, 0, 0, 302), clip("b", 10, 5, 2, 60)), day).single()
        assertEquals(listOf("a", "b"), h.map { it.clip.file }); assertEquals(day.atTime(10, 5, 2), h[1].at)
    }
    @Test fun horaInteiraTemDozePontos() {
        val h = Hours.of((0 until 12).map { clip("$it", 14, it * 5, 0, 300) }, day).single()
        assertEquals((0 until 12).map { it * 5 }, h.map { it.at.minute }); assertEquals((0 until 12).map { "$it" }, h.map { it.clip.file })
    }
}
