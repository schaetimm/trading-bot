package io.cryptobot.core.strategy

import io.cryptobot.core.domain.Candle
import io.cryptobot.core.domain.IndicatorSnapshot
import io.cryptobot.core.domain.Position
import io.cryptobot.core.domain.PositionSide
import io.cryptobot.core.domain.Side
import io.cryptobot.core.domain.Signal
import io.cryptobot.core.domain.Symbol
import io.cryptobot.core.domain.Tick
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.util.ArrayDeque

/**
 * Three entry signal types sharing one set of indicators, a direction-aware
 * exit path, and a leverage/pyramiding layer:
 *
 * **Mean-reversion** (the original setup):
 * - **Monthly VWAP** as a regime filter (only long above it, only short below
 *   it) *and* as an entry zone in its own right, alongside VAL/VAH.
 * - **CVD divergence** as the trigger — price making a new extreme in the
 *   [lookback] window while cumulative volume delta doesn't confirm it.
 *   [minSwingMovePct] rejects swings too small to be more than tick noise.
 * - **Session Value Area / POC** — entries only near VAL/VAH, exits target
 *   the POC.
 * - **Fibonacci retracement** of the lookback window's range, as extra
 *   confluence with the value area.
 * - Opens at [baseLeverage]. If the most recent completed candle is also a
 *   pin bar / hammer in the entry's direction ([isBullishPinBar] /
 *   [isBearishPinBar]) — a stronger, chart-pattern-confirmed reversal — it
 *   opens at [maxLeverage] instead ("strong low/high" bounce).
 *
 * **Volume-surge breakout** — a different market structure, momentum not
 * mean-reversion: a sudden multi-x spike in traded size ([volumeSurgeMultiplier])
 * with a clear directional CVD skew over that same interval. Not gated behind
 * VAL/VAH/VWAP proximity or the regime filter, since a real breakout is often
 * exactly what flips the regime. Opens at [baseLeverage].
 *
 * **Value-area breakout / acceptance** — the OPPOSITE of the mean-reversion
 * treatment of VAH/VAL: instead of fading them, this trades continuation when
 * price *accepts* beyond them. Long when the last closed candle closed above the
 * VAH and price still holds above it (within [maxBreakoutDistancePct], so we take
 * the break rather than chase); short mirror below the VAL. With-trend only
 * (regime filter), confirmed by interval CVD direction + OI/funding. Opens at
 * [baseLeverage]. Toggle with [valueAreaBreakout]. Momentum path — not
 * width-gated. (Because mean-reversion and this breakout look at the same VAH/VAL
 * from opposite sides, the mean-reversion short at VAH needs price *near* VAH with
 * an adverse CVD divergence, while this needs a confirmed *close beyond* VAH with
 * CVD support — so in practice they don't both fire on the same tick.)
 *
 * This path additionally requires price to be on the *with-trend* side of the 50-day
 * EMA ([breakoutRequiresDailyEmaTrend]) — a second, slower trend filter behind the
 * monthly VWAP. The two disagree exactly when a bounce inside a larger downtrend has
 * carried price back over a VWAP that the month's own decline has dragged down: the
 * VWAP says "bullish", the daily EMA still says "below trend", and buying a breakout
 * there means entering into the supply that has been capping every rally. Only the
 * breakout path is gated — mean-reversion is deliberately fading extremes, and the
 * volume-surge path exists to catch the move that *flips* the trend, so neither
 * should be held to the slower filter.
 *
 * A null [IndicatorSnapshot.dailyEma50] (fewer than 50 daily candles) blocks the
 * breakout rather than waving it through: an unevaluable gate is not a passed gate,
 * matching how a missing session profile or a zero VWAP already force a Hold.
 *
 * **Pyramiding (scale-in)**: once a position is up [scaleInProfitThresholdOnMargin]
 * on its *margin* (not on price — at 3x that's a 10% move, at 10x a 3% one; see
 * [pnlOnMargin]) and price pulls *back* into a retest zone, it adds a leg at
 * [leverageForStep] (capped at [maxLeverage]), up to [maxScaleSteps] times.
 *
 * The retest zone is the Fibonacci grid of the move's own range — entry to the
 * position's high-water mark — or the daily VWAP, whichever price reaches first
 * (see [scaleInRetest]). Deliberately *not* a fixed pullback percentage: how deep a
 * trend pullback goes depends on where the levels are, not on a number chosen in
 * advance. And deliberately not VAL/VAH or the monthly VWAP, which a sustained move
 * leaves so far behind that the old gate could never fire in the one situation
 * pyramiding exists for.
 *
 * Two floors keep this from becoming averaging down: price must still be beyond the
 * entry, and the 4H structural stop must be intact. A pullback past either means the
 * move is over, and adding leverage into it is how a winning position becomes a
 * liquidation.
 *
 * Each scale-in is sized to match the *existing* position's notional (done in
 * TradingEngine), so the exchange's own quantity-weighted average entry price lands
 * at the simple average of the legs — not because that average is requested
 * directly, but because equal notional per leg makes it fall out that way.
 *
 * All three entry types still respect the same open-interest and funding
 * filters, and share the same exit and cooldown machinery below.
 *
 * **Exit** closes on whichever of these applies to the position's own side —
 * a signal *confirming* the position's direction is not a reason to leave it:
 * - price back at the session POC (target reached), or
 * - a divergence *against* the position (bearish while long, bullish while
 *   short — the mirror-direction divergence is not an exit reason), or
 * - the 4H market-structure stop breaking: for a long, the swing low that
 *   started the rally into the most recent swing high; for a short, the
 *   mirror (see IndicatorSnapshot.structuralStopLong/Short and
 *   OkxIndicatorPort for how that's derived from 4H candles).
 *
 * Signals are edge-triggered (fire once per condition transition, not every
 * tick it stays true) so a rejected order isn't retried every tick — the risk
 * gate's maxOpenPositions already prevents piling into more entries once one
 * is open. [entryCooldown] additionally blocks a fresh Enter/ScaleIn right
 * after the last one. The scale-in counter resets whenever [position] is
 * observed flat, and increments optimistically when a ScaleIn signal fires —
 * same caveat as the cooldown: a rejected scale-in still counts against the
 * step limit rather than being retried. Exit is a safe no-op when nothing is
 * actually open, so it doesn't need to track "am I in a position" itself —
 * that would risk drifting out of sync with what the exchange actually filled;
 * [position] (the exchange's own last-known state, passed in by the engine)
 * is used instead wherever position-awareness is genuinely needed (profit
 * check, scale-in eligibility).
 *
 * **Anti-churn** (added after an overnight paper run showed ~40% of fills were
 * 5-second round trips in tight ranges): mean-reversion entries require the value
 * area to be at least [minValueAreaWidthPct] wide, so the entry zone and the POC
 * exit target aren't on top of each other; and the soft exit (POC/adverse
 * divergence) is suppressed until [minHoldTime] has elapsed. The hard structural
 * stop is never delayed, and the breakout path is not width-gated.
 *
 * All thresholds below are reasonable starting points, not tuned/backtested —
 * expect to adjust them from paper-trading behavior. Paper trading (bot.mode=demo)
 * now simulates real margin/leverage too (see PaperExecutionPort), so this can
 * be exercised end-to-end before it ever touches a real order.
 */
class OrderFlowStrategy(
    private val symbol: Symbol,
    private val lookback: Int = 40,
    private val valueAreaTolerance: BigDecimal = BigDecimal("0.0015"),
    private val fundingExtreme: BigDecimal = BigDecimal("0.0005"),
    private val oiDropThreshold: BigDecimal = BigDecimal("0.01"),
    private val minSwingMovePct: BigDecimal = BigDecimal("0.001"),
    private val fibConfluence: Boolean = true,
    private val entryCooldown: Duration = Duration.ofMinutes(5),
    /** Anti-churn: mean-reversion entries need the value area at least this wide (VAH-VAL as a
     *  fraction of price), so there's real distance between the entry zone (VAL/VAH) and the
     *  POC exit target. In a range tighter than this, entering just to exit at breakeven a tick
     *  later is noise, not edge — the volume-surge breakout path is exempt. */
    private val minValueAreaWidthPct: BigDecimal = BigDecimal("0.005"),
    /** Anti-churn: soft exits (POC target / adverse divergence) are suppressed until a position
     *  has been held this long — stops the 5-second round trips. The hard 4H structural stop is
     *  NOT delayed by this (a risk stop must always fire immediately). */
    private val minHoldTime: Duration = Duration.ofMinutes(10),
    private val volumeSurgeMultiplier: BigDecimal = BigDecimal("2.5"),
    /** Enable the value-area breakout / acceptance long-above-VAH / short-below-VAL momentum path. */
    private val valueAreaBreakout: Boolean = true,
    /** Only take a breakout within this distance (fraction of price) beyond VAH/VAL — enter on the
     *  break, don't chase price already extended far past the level. */
    private val maxBreakoutDistancePct: BigDecimal = BigDecimal("0.005"),
    /** Require price on the with-trend side of the daily 50 EMA for a value-area breakout: long only
     *  above it, short only below it. Blocks the breakout when the EMA is unknown. Applies to the
     *  breakout path only — not mean-reversion, not the volume surge. */
    private val breakoutRequiresDailyEmaTrend: Boolean = true,
    private val baseLeverage: BigDecimal = BigDecimal("3"),
    private val maxLeverage: BigDecimal = BigDecimal("10"),
    private val leverageStepIncrement: BigDecimal = BigDecimal("3"),
    /**
     * Profit a position needs before it may be scaled into, as a fraction of the **margin** backing
     * it — not of price. At 3x, 0.30 means a 10% price move; at 10x, 3%. See [pnlOnMargin].
     */
    private val scaleInProfitThresholdOnMargin: BigDecimal = BigDecimal("0.30"),
    /**
     * Fixed leverage for every scale-in, overriding the [leverageStepIncrement] ramp. Null keeps the
     * stepped behaviour. Clamped to [maxLeverage]. Real-money risk knob — this re-levers the whole
     * position, not just the added leg (see [leverageForStep]).
     */
    private val scaleInLeverage: BigDecimal? = null,
    /** Share of the position closed when price reaches the golden pocket. The rest keeps running. */
    private val takeProfitFraction: BigDecimal = BigDecimal("0.35"),
    /**
     * Where the breakeven stop sits once a partial has been banked, as a fraction above entry for a
     * long. Non-zero on purpose: a stop exactly at entry gets taken out by spread and fees for a
     * small loss, which is the one outcome this is supposed to rule out.
     */
    private val breakevenStopOffsetPct: BigDecimal = BigDecimal("0.005"),
    private val maxScaleSteps: Int = 2,
    private val pinBarMinWickToBodyRatio: BigDecimal = BigDecimal("2"),
    private val pinBarMaxBodyToRangeRatio: BigDecimal = BigDecimal("0.35"),
) : Strategy {

    private data class Point(val price: BigDecimal, val cvd: BigDecimal, val oi: BigDecimal, val volume: BigDecimal)

    private val history = ArrayDeque<Point>()
    private var longConditionWasMet = false
    private var shortConditionWasMet = false
    private var surgeLongWasMet = false
    private var surgeShortWasMet = false
    private var breakoutLongWasMet = false
    private var breakoutShortWasMet = false
    private var scaleInLongWasMet = false
    private var scaleInShortWasMet = false
    private var lastEntryAt: Instant? = null
    private var scaleInCount = 0

    // Per-position state. All of it is cleared the moment [position] is observed flat, the same way
    // scaleInCount already was — the exchange, not this class, decides when a position exists.
    // It is in-memory only, so a restart mid-position starts the extremes over from the current
    // price and forgets that a partial was already taken. That fails safe for the scale-in (a
    // freshly-seeded peak means no fib retest zone until price moves) but it does mean a restarted
    // bot can take profit into the golden pocket a second time.
    private var peakPrice: BigDecimal? = null
    private var troughPrice: BigDecimal? = null
    private var partialTaken = false
    private var breakevenStop: BigDecimal? = null

    private val fibRatios = listOf("0.236", "0.382", "0.5", "0.618", "0.786").map { BigDecimal(it) }

    override fun onTick(tick: Tick, indicators: IndicatorSnapshot?, position: Position?): Signal {
        if (tick.symbol != symbol) return Signal.Hold
        val ind = indicators ?: return Signal.Hold
        val profile = ind.sessionProfile ?: return Signal.Hold
        if (ind.monthlyVwap.signum() == 0) return Signal.Hold

        if (position == null) {
            scaleInCount = 0
            peakPrice = null
            troughPrice = null
            partialTaken = false
            breakevenStop = null
        } else {
            // Extremes of the move this position is riding — the anchor for the retest fib levels.
            peakPrice = peakPrice?.max(tick.price) ?: tick.price
            troughPrice = troughPrice?.min(tick.price) ?: tick.price
        }

        history.addLast(Point(tick.price, ind.cvd, ind.openInterest, ind.intervalVolume))
        while (history.size > lookback) history.removeFirst()
        if (history.size < lookback) return Signal.Hold

        val snapshot = history.toList()
        val half = snapshot.size / 2
        val older = snapshot.take(half)
        val newer = snapshot.takeLast(snapshot.size - half)
        val prevLow = older.minByOrNull { it.price }!!
        val currLow = newer.minByOrNull { it.price }!!
        val prevHigh = older.maxByOrNull { it.price }!!
        val currHigh = newer.maxByOrNull { it.price }!!

        val lowMoveMeaningful = relativeMove(prevLow.price, currLow.price) >= minSwingMovePct
        val highMoveMeaningful = relativeMove(prevHigh.price, currHigh.price) >= minSwingMovePct
        val bullishDivergence = lowMoveMeaningful && currLow.price < prevLow.price && currLow.cvd > prevLow.cvd
        val bearishDivergence = highMoveMeaningful && currHigh.price > prevHigh.price && currHigh.cvd < prevHigh.cvd

        val regimeBullish = tick.price > ind.monthlyVwap
        val regimeBearish = tick.price < ind.monthlyVwap

        val oiStart = older.first().oi
        val oiNow = newer.last().oi
        val oiDrop = if (oiStart.signum() != 0) {
            (oiStart - oiNow).divide(oiStart, 6, RoundingMode.HALF_UP)
        } else {
            BigDecimal.ZERO
        }
        val oiSupportsMove = oiDrop < oiDropThreshold

        val fundingBlocksLong = ind.fundingRate > fundingExtreme
        val fundingBlocksShort = ind.fundingRate < fundingExtreme.negate()

        val nearVal = isNear(tick.price, profile.valueAreaLow, valueAreaTolerance)
        val nearVah = isNear(tick.price, profile.valueAreaHigh, valueAreaTolerance)
        val nearVwap = isNear(tick.price, ind.monthlyVwap, valueAreaTolerance)

        val windowHigh = snapshot.maxOf { it.price }
        val windowLow = snapshot.minOf { it.price }
        val nearFib = !fibConfluence || isNearAnyFibLevel(tick.price, windowLow, windowHigh)

        val cooldownElapsed = lastEntryAt == null || Duration.between(lastEntryAt, tick.timestamp) >= entryCooldown

        // Anti-churn gate: is the value area wide enough that a mean-reversion entry has room
        // to run to its POC target instead of colliding with it a tick later? Breakouts are exempt.
        val valueAreaWide = tick.price.signum() > 0 &&
            (profile.valueAreaHigh - profile.valueAreaLow).divide(tick.price, 6, RoundingMode.HALF_UP) >= minValueAreaWidthPct

        val longConditionMet = valueAreaWide && regimeBullish && (nearVal || nearVwap) && nearFib && bullishDivergence && oiSupportsMove && !fundingBlocksLong
        val shortConditionMet = valueAreaWide && regimeBearish && (nearVah || nearVwap) && nearFib && bearishDivergence && oiSupportsMove && !fundingBlocksShort

        val bullishPinBar = ind.recentCandle?.let(::isBullishPinBar) ?: false
        val bearishPinBar = ind.recentCandle?.let(::isBearishPinBar) ?: false
        val strongBounceLong = longConditionMet && bullishPinBar
        val strongBounceShort = shortConditionMet && bearishPinBar

        // Volume-surge breakout: latest interval's traded size vs. the rest of the window's average.
        val baselineVolumes = snapshot.dropLast(1).map { it.volume }
        val baselineVolume = if (baselineVolumes.isNotEmpty()) {
            baselineVolumes.reduce(BigDecimal::add).divide(BigDecimal(baselineVolumes.size), 8, RoundingMode.HALF_UP)
        } else {
            BigDecimal.ZERO
        }
        val volumeSurge = baselineVolume.signum() > 0 && snapshot.last().volume >= baselineVolume * volumeSurgeMultiplier
        val intervalCvdDelta = snapshot[snapshot.size - 1].cvd - snapshot[snapshot.size - 2].cvd
        val surgeLongConditionMet = volumeSurge && intervalCvdDelta.signum() > 0 && oiSupportsMove && !fundingBlocksLong
        val surgeShortConditionMet = volumeSurge && intervalCvdDelta.signum() < 0 && oiSupportsMove && !fundingBlocksShort

        // Value-area breakout / acceptance (momentum continuation, the OPPOSITE of fading VAH/VAL):
        // price accepting above the VAH is bullish, below the VAL bearish. "Acceptance" = the last
        // CLOSED candle closed beyond the level (not just an intrabar wick) AND price still holds
        // beyond it, within maxBreakoutDistancePct so we enter on the break, not chasing. Confirmed
        // by the regime (with-trend only), buyers/sellers in control (interval CVD), and OI/funding.
        val candleClose = ind.recentCandle?.close
        val acceptedAboveVah = valueAreaBreakout && candleClose != null &&
            candleClose > profile.valueAreaHigh &&
            tick.price > profile.valueAreaHigh &&
            tick.price <= profile.valueAreaHigh * (BigDecimal.ONE + maxBreakoutDistancePct)
        val acceptedBelowVal = valueAreaBreakout && candleClose != null &&
            candleClose < profile.valueAreaLow &&
            tick.price < profile.valueAreaLow &&
            tick.price >= profile.valueAreaLow * (BigDecimal.ONE - maxBreakoutDistancePct)
        // Slower trend filter behind the monthly VWAP, breakout path only (see class doc). Unknown
        // EMA (null) fails the gate rather than passing it.
        val dailyEma50 = ind.dailyEma50
        val emaAllowsBreakoutLong = !breakoutRequiresDailyEmaTrend || (dailyEma50 != null && tick.price > dailyEma50)
        val emaAllowsBreakoutShort = !breakoutRequiresDailyEmaTrend || (dailyEma50 != null && tick.price < dailyEma50)
        val breakoutLongConditionMet = acceptedAboveVah && regimeBullish && emaAllowsBreakoutLong &&
            intervalCvdDelta.signum() >= 0 && oiSupportsMove && !fundingBlocksLong
        val breakoutShortConditionMet = acceptedBelowVal && regimeBearish && emaAllowsBreakoutShort &&
            intervalCvdDelta.signum() <= 0 && oiSupportsMove && !fundingBlocksShort

        // Pyramiding: add to a position that is genuinely winning, when price pulls back into a
        // retest zone belonging to the move it is riding. See scaleInRetest/pnlOnMargin below for
        // why the levels are the fib grid of entry->peak plus the daily VWAP rather than VAL/VAH:
        // in a sustained move price never returns to the value area or the monthly VWAP, which is
        // exactly why the old (nearVal || nearVwap) gate never fired in a trend. valueAreaWide is
        // deliberately not applied here either — it is an anti-churn guard for mean-reversion
        // entries around the value area, and has nothing to say about a trend pullback.
        val scaleInRoom = scaleInCount < maxScaleSteps
        val scaleInLongConditionMet = position != null && position.side == PositionSide.LONG && scaleInRoom &&
            pnlOnMargin(position, tick.price) >= scaleInProfitThresholdOnMargin &&
            // Floors: only ever add to a winner. Below entry this would be averaging down, and the
            // structural stop breaking means the move that justified the position is over.
            tick.price > position.entryPrice &&
            (ind.structuralStopLong == null || tick.price > ind.structuralStopLong) &&
            scaleInRetest(tick.price, position.entryPrice, peakPrice, ind.dailyVwap) &&
            oiSupportsMove && !fundingBlocksLong
        val scaleInShortConditionMet = position != null && position.side == PositionSide.SHORT && scaleInRoom &&
            pnlOnMargin(position, tick.price) >= scaleInProfitThresholdOnMargin &&
            tick.price < position.entryPrice &&
            (ind.structuralStopShort == null || tick.price < ind.structuralStopShort) &&
            scaleInRetest(tick.price, position.entryPrice, troughPrice, ind.dailyVwap) &&
            oiSupportsMove && !fundingBlocksShort

        // Exit is direction-aware: a divergence *confirming* the position's own direction is not
        // a reason to leave. Split into a HARD stop (4H structural break — always fires, a risk
        // stop must never be delayed) and a SOFT exit (POC target / adverse divergence — held off
        // until minHoldTime has elapsed, so a position isn't opened and closed a tick later at
        // breakeven). Nothing to exit while flat.
        val minHoldElapsed = lastEntryAt == null || Duration.between(lastEntryAt, tick.timestamp) >= minHoldTime
        val structuralStopExit = when (position?.side) {
            PositionSide.LONG -> ind.structuralStopLong != null && tick.price < ind.structuralStopLong
            PositionSide.SHORT -> ind.structuralStopShort != null && tick.price > ind.structuralStopShort
            else -> false
        }
        // Breakeven stop, armed once a partial has been banked (below). Same hardness as the
        // structural stop — the whole point is that the remainder cannot turn into a loss, so it is
        // never delayed by minHoldTime. Long-side only, mirroring the take-profit that arms it.
        val breakevenStopExit = position?.side == PositionSide.LONG &&
            breakevenStop != null && tick.price < breakevenStop
        val hardStopExit = structuralStopExit || breakevenStopExit
        val softExit = minHoldElapsed && when (position?.side) {
            PositionSide.LONG -> isNear(tick.price, profile.poc, valueAreaTolerance) || bearishDivergence
            PositionSide.SHORT -> isNear(tick.price, profile.poc, valueAreaTolerance) || bullishDivergence
            else -> false
        }

        // Partial take-profit into the golden pocket: price rallying up into the 0.618-0.65
        // retracement of the last completed down-leg is approaching where that decline is most
        // likely to reassert, so bank part of the position there and protect the rest. Fires once
        // per position ([partialTaken]) — the zone would otherwise re-trigger on every tick while
        // price sits in it, and each retrigger would shave the position again.
        //
        // Long-side only, as asked. A short mirror would take profit on price *falling* into the
        // golden pocket of an up-leg; the machinery generalises, the level does not.
        val goldenPocket = ind.goldenPocket
        val goldenPocketTakeProfit = position?.side == PositionSide.LONG &&
            !partialTaken &&
            goldenPocket != null &&
            tick.price >= goldenPocket.low
        // Captured here rather than inside the when-branch so the level is anchored on the entry
        // price this tick actually saw, and doesn't depend on a smart-cast holding further down.
        val breakevenLevel = position?.entryPrice?.let { it * (BigDecimal.ONE + breakevenStopOffsetPct) }

        val signal = when {
            position == null && strongBounceLong && !longConditionWasMet && cooldownElapsed -> {
                lastEntryAt = tick.timestamp
                Signal.Enter(symbol, Side.BUY, maxLeverage)
            }
            position == null && strongBounceShort && !shortConditionWasMet && cooldownElapsed -> {
                lastEntryAt = tick.timestamp
                Signal.Enter(symbol, Side.SELL, maxLeverage)
            }
            position == null && longConditionMet && !longConditionWasMet && cooldownElapsed -> {
                lastEntryAt = tick.timestamp
                Signal.Enter(symbol, Side.BUY, baseLeverage)
            }
            position == null && shortConditionMet && !shortConditionWasMet && cooldownElapsed -> {
                lastEntryAt = tick.timestamp
                Signal.Enter(symbol, Side.SELL, baseLeverage)
            }
            position == null && surgeLongConditionMet && !surgeLongWasMet && cooldownElapsed -> {
                lastEntryAt = tick.timestamp
                Signal.Enter(symbol, Side.BUY, baseLeverage)
            }
            position == null && surgeShortConditionMet && !surgeShortWasMet && cooldownElapsed -> {
                lastEntryAt = tick.timestamp
                Signal.Enter(symbol, Side.SELL, baseLeverage)
            }
            position == null && breakoutLongConditionMet && !breakoutLongWasMet && cooldownElapsed -> {
                lastEntryAt = tick.timestamp
                Signal.Enter(symbol, Side.BUY, baseLeverage)
            }
            position == null && breakoutShortConditionMet && !breakoutShortWasMet && cooldownElapsed -> {
                lastEntryAt = tick.timestamp
                Signal.Enter(symbol, Side.SELL, baseLeverage)
            }
            // Order below is a priority ladder, and it matters:
            //   hard stops   — shedding risk always wins, never delayed, never queued behind an add
            //   take profit  — bank into the target before considering growing the position
            //   scale in     — only once nothing above wants out
            //   soft exits   — POC/divergence, the discretionary ones, last
            hardStopExit -> Signal.Exit(symbol)
            goldenPocketTakeProfit -> {
                partialTaken = true
                // Arm the breakeven stop on the remainder in the same breath as banking the partial,
                // so there is no tick between "took profit" and "the rest is protected".
                breakevenStop = breakevenLevel
                // The bot-side breakevenStop above is the fast path; protectRemainderAt asks the
                // engine to park the same level at the exchange, which is what actually holds if
                // this process dies or the feed goes stale.
                Signal.Exit(symbol, takeProfitFraction, protectRemainderAt = breakevenLevel)
            }
            scaleInLongConditionMet && !scaleInLongWasMet && cooldownElapsed -> {
                lastEntryAt = tick.timestamp
                scaleInCount++
                Signal.ScaleIn(symbol, Side.BUY, leverageForStep(scaleInCount))
            }
            scaleInShortConditionMet && !scaleInShortWasMet && cooldownElapsed -> {
                lastEntryAt = tick.timestamp
                scaleInCount++
                Signal.ScaleIn(symbol, Side.SELL, leverageForStep(scaleInCount))
            }
            softExit -> Signal.Exit(symbol)
            else -> Signal.Hold
        }

        longConditionWasMet = longConditionMet || strongBounceLong
        shortConditionWasMet = shortConditionMet || strongBounceShort
        surgeLongWasMet = surgeLongConditionMet
        surgeShortWasMet = surgeShortConditionMet
        breakoutLongWasMet = breakoutLongConditionMet
        breakoutShortWasMet = breakoutShortConditionMet
        scaleInLongWasMet = scaleInLongConditionMet
        scaleInShortWasMet = scaleInShortConditionMet
        return signal
    }

    /**
     * Leverage for scale-in [step]. [scaleInLeverage] overrides the stepped ramp with one fixed
     * value — still clamped to [maxLeverage], which stays the single hard ceiling no matter how
     * the number arrives.
     *
     * Worth being explicit about what this does on a real exchange: leverage is a per-instrument
     * account setting, not a per-order one, so raising it on a scale-in re-levers the *entire*
     * position, including the legs already in profit, and moves the liquidation price closer to
     * spot. See OkxExecutionPort.ensureLeverage.
     */
    private fun leverageForStep(step: Int): BigDecimal =
        (scaleInLeverage ?: (baseLeverage + leverageStepIncrement * BigDecimal(step))).min(maxLeverage)

    /**
     * Unrealized PnL as a fraction of the margin backing the position, which is what "up 30%"
     * means for a leveraged trade. Margin is notional/leverage, so the quantity cancels out and
     * this reduces to the price move times leverage: at 3x a 10% move is +30%, at 10x only 3%.
     *
     * Returns zero for a flat position or a missing entry price rather than dividing by zero —
     * "unknown" must never read as a profit large enough to trigger an add.
     */
    private fun pnlOnMargin(position: Position, price: BigDecimal): BigDecimal {
        if (position.entryPrice.signum() <= 0) return BigDecimal.ZERO
        val move = when (position.side) {
            PositionSide.LONG -> price - position.entryPrice
            PositionSide.SHORT -> position.entryPrice - price
            PositionSide.FLAT -> return BigDecimal.ZERO
        }
        return move.divide(position.entryPrice, 8, RoundingMode.HALF_UP) * position.leverage
    }

    /**
     * Is price pulled back into a zone worth adding into?
     *
     * Two independent answers, either of which counts, because a real pullback in a trend doesn't
     * have a fixed depth — it stops where a level is:
     * - the Fibonacci grid of the move itself ([entry] to [extreme], the position's own high-water
     *   mark), so the depth scales with how far the move has run instead of being a fixed percentage
     * - the daily VWAP, which in a sustained move sits close enough to price to actually get
     *   retested — unlike the monthly VWAP, which the move leaves far behind
     *
     * [extreme] is the peak for a long, the trough for a short; [isNearAnyFibLevel] handles the
     * degenerate zero-range case (extreme still at entry) by returning false.
     */
    private fun scaleInRetest(
        price: BigDecimal,
        entry: BigDecimal,
        extreme: BigDecimal?,
        dailyVwap: BigDecimal?,
    ): Boolean {
        val nearFibOfMove = extreme != null &&
            isNearAnyFibLevel(price, minOf(entry, extreme), maxOf(entry, extreme))
        val nearDailyVwap = dailyVwap != null && isNear(price, dailyVwap, valueAreaTolerance)
        return nearFibOfMove || nearDailyVwap
    }

    /** Long lower wick, small body near the top — rejection of lower prices. */
    private fun isBullishPinBar(c: Candle): Boolean {
        val range = c.high - c.low
        if (range.signum() <= 0) return false
        val body = (c.close - c.open).abs()
        val lowerWick = minOf(c.open, c.close) - c.low
        val upperWick = c.high - maxOf(c.open, c.close)
        if (lowerWick.signum() < 0 || upperWick.signum() < 0) return false
        val bodySmallEnough = body.divide(range, 6, RoundingMode.HALF_UP) <= pinBarMaxBodyToRangeRatio
        val wickDominant = lowerWick > upperWick * BigDecimal(2)
        val wickVsBody = body.signum() == 0 || lowerWick >= body * pinBarMinWickToBodyRatio
        return bodySmallEnough && wickDominant && wickVsBody
    }

    /** Long upper wick, small body near the bottom — rejection of higher prices ("shooting star"). */
    private fun isBearishPinBar(c: Candle): Boolean {
        val range = c.high - c.low
        if (range.signum() <= 0) return false
        val body = (c.close - c.open).abs()
        val lowerWick = minOf(c.open, c.close) - c.low
        val upperWick = c.high - maxOf(c.open, c.close)
        if (lowerWick.signum() < 0 || upperWick.signum() < 0) return false
        val bodySmallEnough = body.divide(range, 6, RoundingMode.HALF_UP) <= pinBarMaxBodyToRangeRatio
        val wickDominant = upperWick > lowerWick * BigDecimal(2)
        val wickVsBody = body.signum() == 0 || upperWick >= body * pinBarMinWickToBodyRatio
        return bodySmallEnough && wickDominant && wickVsBody
    }

    private fun relativeMove(from: BigDecimal, to: BigDecimal): BigDecimal {
        if (from.signum() == 0) return BigDecimal.ZERO
        return (to - from).abs().divide(from, 6, RoundingMode.HALF_UP)
    }

    private fun isNearAnyFibLevel(price: BigDecimal, low: BigDecimal, high: BigDecimal): Boolean {
        val range = high - low
        if (range.signum() <= 0) return false
        return fibRatios.any { ratio ->
            val level = high - range * ratio
            isNear(price, level, valueAreaTolerance)
        }
    }

    private fun isNear(price: BigDecimal, level: BigDecimal, tolerance: BigDecimal): Boolean {
        if (level.signum() == 0) return false
        return (price - level).abs().divide(level, 6, RoundingMode.HALF_UP) <= tolerance
    }
}
