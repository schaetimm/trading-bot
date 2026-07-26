package io.cryptobot.core.engine

import io.cryptobot.core.domain.LiquidityBias
import io.cryptobot.core.domain.M2Observation
import java.math.BigDecimal
import java.math.MathContext
import java.math.RoundingMode
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Turns a global-M2 series into a slow position-size bias, framework-free and pure.
 *
 * The overlay traders watch shifts M2 *forward* by [shiftDays] (~2–3 months),
 * i.e. money-supply moves are read as leading crypto by that lag. So the M2
 * momentum relevant to price *today* is the momentum measured around the lagged
 * reference point `now − shiftDays`:
 *
 *   roc        = (M2[ref] − M2[ref − momentumWindow]) / M2[ref − momentumWindow]
 *   multiplier = clamp(1 + sensitivity · roc, minMultiplier, maxMultiplier)
 *
 * Rising lagged M2 → liquidity tailwind → size up; contracting → size down.
 * This is a correlation heuristic with an unstable lag, not a mechanism, and the
 * defaults are untuned — treat the *direction* as informative, not the exact level.
 *
 * Fails safe to a **neutral (1.0)** bias whenever the series can't answer:
 * empty, or not enough history to span the momentum window at the reference point.
 *
 * @param shiftDays how far M2 is shifted forward (the lead, in days).
 * @param momentumWindowDays the span over which lagged M2 momentum is measured.
 * @param sensitivity how hard a given M2 rate-of-change moves the multiplier.
 * @param minMultiplier / maxMultiplier hard clamp on the resulting size scale.
 */
class LiquidityBiasCalculator(
    private val shiftDays: Int,
    private val momentumWindowDays: Int,
    private val sensitivity: BigDecimal,
    private val minMultiplier: BigDecimal,
    private val maxMultiplier: BigDecimal,
) {
    private val mc = MathContext.DECIMAL64

    fun compute(series: List<M2Observation>, now: LocalDate): LiquidityBias {
        if (series.isEmpty()) return LiquidityBias.neutral("no M2 data")

        val sorted = series.sortedBy { it.date }
        val referenceDate = now.minusDays(shiftDays.toLong())

        // Latest observation at or before the (lagged) reference date. If the series
        // doesn't yet reach the reference point, fall back to its most recent point
        // so a slightly stale series still produces a signal, and say so in the note.
        val recent = latestOnOrBefore(sorted, referenceDate) ?: sorted.last()
        val older = latestOnOrBefore(sorted, recent.date.minusDays(momentumWindowDays.toLong()))
            ?: return LiquidityBias.neutral("insufficient M2 history for a ${momentumWindowDays}d window")

        if (older.value.signum() <= 0) return LiquidityBias.neutral("non-positive M2 baseline")

        val roc = (recent.value - older.value).divide(older.value, mc)
        val raw = BigDecimal.ONE + sensitivity.multiply(roc, mc)
        val multiplier = raw.max(minMultiplier).min(maxMultiplier)
            .setScale(4, RoundingMode.HALF_UP)

        // "Stale" has to mean "the publisher has stopped keeping up", not "this series is weekly".
        // A weekly series lands on the reference date roughly never, so comparing dates directly
        // flagged practically every run and trained the reader to ignore the note. Judge the gap
        // against the series' own publishing cadence instead.
        val gapDays = ChronoUnit.DAYS.between(recent.date, referenceDate)
        val stale = if (gapDays > staleToleranceDays(sorted)) {
            " (series stale by ${gapDays}d; used latest ${recent.date})"
        } else {
            ""
        }
        val direction = when (roc.signum()) {
            1 -> "expanding"
            -1 -> "contracting"
            else -> "flat"
        }
        val note = "M2 $direction ${roc.movePointRight(2).setScale(2, RoundingMode.HALF_UP)}% " +
            "over ${momentumWindowDays}d at ref $referenceDate$stale → x$multiplier"

        return LiquidityBias(
            multiplier = multiplier,
            m2ChangePct = roc.setScale(6, RoundingMode.HALF_UP),
            shiftDays = shiftDays,
            referenceDate = referenceDate,
            note = note,
        )
    }

    private fun latestOnOrBefore(sorted: List<M2Observation>, date: LocalDate): M2Observation? =
        sorted.lastOrNull { !it.date.isAfter(date) }

    /**
     * How far behind the reference date the newest usable observation may fall before the series
     * counts as stale: two of its own publishing intervals, taken as the median gap between
     * consecutive observations. That self-tunes across sources — ~14d for a weekly series like
     * FRED's WM2NS, ~62d for a monthly one like M2SL — so swapping the series doesn't silently
     * turn the note into noise or hide a genuinely dead feed.
     *
     * Falls back to 0 (any lag is stale, the original strict comparison) when the series is too
     * short to have a cadence at all.
     */
    private fun staleToleranceDays(sorted: List<M2Observation>): Long {
        val gaps = sorted.zipWithNext { a, b -> ChronoUnit.DAYS.between(a.date, b.date) }
            .filter { it > 0 }
            .sorted()
        if (gaps.isEmpty()) return 0L
        return 2 * gaps[gaps.size / 2]
    }
}
