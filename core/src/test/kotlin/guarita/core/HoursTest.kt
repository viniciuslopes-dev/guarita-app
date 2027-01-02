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
    @Test fun movimentoApareceNoIntervaloCerto() {
        // Os dois primeiros sao um movimento so, cortado em dois arquivos.
        val e = listOf(clip("d", 20, 25, 50, 14), clip("c", 20, 16, 30, 11), clip("b", 20, 8, 20, 15), clip("a", 20, 8, 0, 20))
        fun at(m: Int) = Hours.moves(e, day.atTime(20, m), day.atTime(20, m).plusMinutes(5))
        assertEquals(listOf(5, 15, 25), (0 until 60 step 5).filter { at(it).isNotEmpty() })
        val m = at(5).single(); assertEquals(day.atTime(20, 8), m.at); assertEquals("a", m.clip.file); assertEquals(listOf("a", "b"), m.scenes.map { it.file })
        assertEquals(3, Hours.moves(e, day.atTime(20, 0), day.atTime(20, 0).plusHours(1)).size)
    }
    @Test fun movimentoQueAtravessaOIntervaloContinuaNoSeguinte() {
        val e = listOf(clip("a", 9, 4, 50, 30), clip("b", 9, 9, 40, 21))
        val m = Hours.moves(e, day.atTime(9, 5), day.atTime(9, 10))
        assertEquals(listOf(day.atTime(9, 5), day.atTime(9, 9, 40)), m.map { it.at }); assertEquals(day.atTime(9, 5), m[0].clip.begin); assertEquals(day.atTime(9, 5, 20), m[0].clip.end)
        assertTrue(Hours.moves(e, day.atTime(9, 10), day.atTime(9, 15)).isEmpty()) // sobra de 1 s
    }
}
