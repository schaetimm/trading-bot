package io.cryptobot.adapter.macro

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class FredM2DataPortTest {

    @Test
    fun `parses fredgraph csv oldest to newest`() {
        val csv = """
            observation_date,WM2NS
            2026-01-05,21500.1
            2026-01-12,21620.4
            2026-01-19,21580.9
        """.trimIndent()
        val out = FredM2DataPort.parseCsv(csv)
        assertEquals(3, out.size)
        assertEquals(LocalDate.parse("2026-01-05"), out.first().date)
        assertEquals(0, BigDecimal("21580.9").compareTo(out.last().value))
        assertTrue(out.zipWithNext().all { (a, b) -> !b.date.isBefore(a.date) })
    }

    @Test
    fun `skips missing dot values and blank lines, not read as zero`() {
        val csv = "observation_date,WM2NS\n2026-01-05,21500.1\n2026-01-12,.\n\n2026-01-19,21580.9\n"
        val out = FredM2DataPort.parseCsv(csv)
        assertEquals(2, out.size)
        assertTrue(out.none { it.value.signum() == 0 })
    }

    @Test
    fun `unsorted input is returned sorted`() {
        val csv = "observation_date,WM2NS\n2026-01-19,3\n2026-01-05,1\n2026-01-12,2\n"
        val out = FredM2DataPort.parseCsv(csv)
        assertEquals(listOf("2026-01-05", "2026-01-12", "2026-01-19"), out.map { it.date.toString() })
    }
}
