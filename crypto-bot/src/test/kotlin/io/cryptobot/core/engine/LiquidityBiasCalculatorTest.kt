package io.cryptobot.core.engine

import io.cryptobot.core.domain.M2Observation
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate

class LiquidityBiasCalculatorTest {

    // shift 80d, 90d momentum window, sensitivity 10, clamp [0.5, 1.5].
    private val calc = LiquidityBiasCalculator(
        shiftDays = 80,
        momentumWindowDays = 90,
        sensitivity = BigDecimal("10"),
        minMultiplier = BigDecimal("0.5"),
        maxMultiplier = BigDecimal("1.5"),
    )

    private val now = LocalDate.parse("2026-07-24")
    // Reference point the calculator looks at: now - 80d = 2026-05-05.
    private fun point(date: String, value: String) = M2Observation(LocalDate.parse(date), BigDecimal(value))

    @Test
    fun `empty series is neutral`() {
        val bias = calc.compute(emptyList(), now)
        assertEquals(BigDecimal.ONE, bias.multiplier)
        assertNull(bias.m2ChangePct)
    }

    @Test
    fun `too little history to span the window is neutral`() {
        // Only a point near the reference date, nothing ~90d before it.
        val bias = calc.compute(listOf(point("2026-05-01", "100")), now)
        assertEquals(BigDecimal.ONE, bias.multiplier)
    }

    @Test
    fun `expanding M2 biases size up`() {
        // ref ~2026-05-05: value 102; ~90d earlier (2026-02-04): value 100 → +2% roc → 1 + 10*0.02 = 1.2
        val series = listOf(
            point("2026-02-04", "100"),
            point("2026-05-05", "102"),
        )
        val bias = calc.compute(series, now)
        assertEquals(0, BigDecimal("1.2000").compareTo(bias.multiplier), "got ${bias.multiplier}")
        assertTrue(bias.m2ChangePct!!.signum() > 0)
    }

    @Test
    fun `contracting M2 biases size down`() {
        val series = listOf(
            point("2026-02-04", "100"),
            point("2026-05-05", "98"),
        )
        val bias = calc.compute(series, now)
        assertEquals(0, BigDecimal("0.8000").compareTo(bias.multiplier), "got ${bias.multiplier}")
        assertTrue(bias.m2ChangePct!!.signum() < 0)
    }

    @Test
    fun `large expansion is clamped to the max multiplier`() {
        // +10% roc would be 1 + 10*0.10 = 2.0, clamped to 1.5.
        val series = listOf(
            point("2026-02-04", "100"),
            point("2026-05-05", "110"),
        )
        assertEquals(0, BigDecimal("1.5000").compareTo(calc.compute(series, now).multiplier))
    }

    @Test
    fun `sharp contraction is clamped to the min multiplier`() {
        val series = listOf(
            point("2026-02-04", "100"),
            point("2026-05-05", "80"),
        )
        assertEquals(0, BigDecimal("0.5000").compareTo(calc.compute(series, now).multiplier))
    }

    // --- Staleness is judged against the series' own publishing cadence ---

    /** Weekly observations (FRED's WM2NS) land on the reference date essentially never — a few
     *  days of lag is the cadence working normally, not a dead feed. */
    @Test
    fun `a weekly series lagging the reference date by less than its cadence is not called stale`() {
        // ref = 2026-05-05; newest usable point is 2026-05-04, one day behind.
        val series = weekly(from = "2026-01-05", to = "2026-05-04")
        val bias = calc.compute(series, now)
        assertFalse(bias.note.contains("stale"), "got note: ${bias.note}")
    }

    /** Same weekly cadence, but publishing stopped ~5 weeks before the reference date. */
    @Test
    fun `a weekly series that stopped updating well before the reference date is called stale`() {
        // ref = 2026-05-05; newest point is 2026-03-30, 36 days behind (> 2x the 7d cadence).
        val series = weekly(from = "2025-12-01", to = "2026-03-30")
        val bias = calc.compute(series, now)
        assertTrue(bias.note.contains("stale"), "got note: ${bias.note}")
    }

    /** A monthly series has a wider tolerance than a weekly one — same lag, different verdict. */
    @Test
    fun `a monthly series lagging by three weeks is not called stale`() {
        val series = (0..11).map { i ->
            M2Observation(LocalDate.parse("2025-05-15").plusMonths(i.toLong()), BigDecimal(100 + i))
        }
        // Newest point 2026-04-15, ref 2026-05-05 → 20 days behind, inside 2x the ~30d cadence.
        val bias = calc.compute(series, now)
        assertFalse(bias.note.contains("stale"), "got note: ${bias.note}")
    }

    private fun weekly(from: String, to: String): List<M2Observation> {
        val start = LocalDate.parse(from)
        val end = LocalDate.parse(to)
        val out = mutableListOf<M2Observation>()
        var d = start
        var v = 100
        while (!d.isAfter(end)) {
            out.add(M2Observation(d, BigDecimal(v)))
            d = d.plusWeeks(1)
            v += 1
        }
        return out
    }
}
