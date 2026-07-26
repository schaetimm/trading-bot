package io.cryptobot.core.domain

import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate

/** A trading instrument, e.g. "BTCUSDT". */
@JvmInline
value class Symbol(val value: String) {
    override fun toString() = value
}

/** Direction of a single order. */
enum class Side { BUY, SELL }

/** Net direction of an open position. */
enum class PositionSide { LONG, SHORT, FLAT }

enum class OrderType { MARKET, LIMIT }

enum class OrderStatus { NEW, PARTIALLY_FILLED, FILLED, REJECTED }

/** A single market data update. */
data class Tick(
    val symbol: Symbol,
    val price: BigDecimal,
    val timestamp: Instant,
)

/** What a strategy emits in response to market data. */
sealed interface Signal {
    data object Hold : Signal

    /** Opens a fresh position from flat. [leverage] is only meaningful for margin/futures/swap. */
    data class Enter(val symbol: Symbol, val side: Side, val leverage: BigDecimal = BigDecimal.ONE) : Signal

    /**
     * Adds to an already-open position, optionally at a new (typically higher)
     * [leverage] — pyramiding. The engine sizes the order and fails safe (Hold)
     * if there's no existing position for [symbol] to add to.
     */
    data class ScaleIn(val symbol: Symbol, val side: Side, val leverage: BigDecimal) : Signal

    /**
     * Closes some or all of an open position. [fraction] is the share of the current
     * quantity to close: 1.0 (the default) is a full exit, 0.35 takes a third off and
     * leaves the rest running — the partial take-profit path. The engine turns this
     * into a reduce-only order and fails safe (Hold) when nothing is open.
     *
     * A fraction below 1.0 can round down to nothing once the exchange's lot size is
     * applied; that's the engine's problem to handle, not the strategy's (see
     * TradingEngine.toOrderRequest).
     */
    data class Exit(
        val symbol: Symbol,
        val fraction: BigDecimal = BigDecimal.ONE,
        /**
         * Once a partial exit has filled, park an exchange-side stop for the remainder at this
         * price. Carried on the signal rather than emitted as a separate one because a strategy
         * returns exactly one signal per tick, and "take some off *and* protect the rest" has to be
         * a single indivisible decision — a stop that arrives a tick later is a tick of exposure.
         * Null means no stop is requested.
         */
        val protectRemainderAt: BigDecimal? = null,
    ) : Signal
}

/**
 * An intent to trade. [clientOid] makes the request idempotent: re-sending the
 * same clientOid after a network timeout must never open a second position.
 * [leverage] is null when the order should use whatever leverage is already
 * set; a value means the execution port must apply it (exchange-side, an
 * explicit act — see OkxExecutionPort) before placing the order.
 */
data class OrderRequest(
    val clientOid: String,
    val symbol: Symbol,
    val side: Side,
    val quantity: BigDecimal,
    val type: OrderType = OrderType.MARKET,
    val price: BigDecimal? = null,
    val reduceOnly: Boolean = false,
    val leverage: BigDecimal? = null,
)

data class OrderResult(
    val clientOid: String,
    val exchangeOrderId: String?,
    val symbol: Symbol,
    val side: Side,
    val filledQuantity: BigDecimal,
    val avgPrice: BigDecimal,
    val status: OrderStatus,
    val timestamp: Instant,
)

/** An executed fill, recorded for audit and tax export. */
data class Fill(
    val clientOid: String,
    val symbol: Symbol,
    val side: Side,
    val quantity: BigDecimal,
    val price: BigDecimal,
    val timestamp: Instant,
)

data class Position(
    val symbol: Symbol,
    val side: PositionSide,
    val quantity: BigDecimal,
    val entryPrice: BigDecimal,
    val markPrice: BigDecimal,
    /** 1 for spot/paper (no leverage). Exchange-reported leverage for margin/futures/swap. */
    val leverage: BigDecimal = BigDecimal.ONE,
) {
    val unrealizedPnl: BigDecimal
        get() = when (side) {
            PositionSide.LONG -> (markPrice - entryPrice) * quantity
            PositionSide.SHORT -> (entryPrice - markPrice) * quantity
            PositionSide.FLAT -> BigDecimal.ZERO
        }
}

data class AccountState(
    val equity: BigDecimal,
    val availableBalance: BigDecimal,
    val positions: List<Position>,
)

/**
 * One observation of a broad money-supply series (typically global M2, in a
 * common currency). A raw macro fact; turning a run of these into a trading
 * bias is [io.cryptobot.core.engine.LiquidityBiasCalculator]'s job.
 */
data class M2Observation(
    val date: LocalDate,
    val value: BigDecimal,
)

/**
 * A slow, macro position-size bias derived from money-supply momentum shifted
 * forward by [shiftDays] (global M2 tends to lead crypto by ~2–3 months). The
 * engine multiplies a *fresh* entry's size by [multiplier]; 1.0 is neutral, so
 * an absent/disabled source or insufficient data leaves sizing untouched.
 *
 * This only ever scales an entry the strategy + risk gate already approved — it
 * never creates a trade — but it is still a real-money-risk knob (see CLAUDE.md).
 */
data class LiquidityBias(
    val multiplier: BigDecimal,
    /** Fractional M2 change over the momentum window at the lagged reference point; null when unknown. */
    val m2ChangePct: BigDecimal?,
    val shiftDays: Int,
    /** The lagged date (≈ now − shiftDays) whose M2 momentum this bias reflects; null when unknown. */
    val referenceDate: LocalDate?,
    /** Human-readable explanation for the dashboard / logs. */
    val note: String,
) {
    companion object {
        fun neutral(note: String) = LiquidityBias(BigDecimal.ONE, null, 0, null, note)
    }
}

/**
 * An inclusive price band, e.g. a Fibonacci zone. [low] <= [high] by construction —
 * a zone is a region, not a direction, so the caller decides what crossing it means.
 */
data class PriceZone(
    val low: BigDecimal,
    val high: BigDecimal,
) {
    /** True when [price] sits inside the band (inclusive at both edges). */
    fun contains(price: BigDecimal): Boolean = price >= low && price <= high
}

/** Value Area / Point of Control from a volume-at-price profile (e.g. the prior session). */
data class SessionProfile(
    val poc: BigDecimal,
    val valueAreaHigh: BigDecimal,
    val valueAreaLow: BigDecimal,
)

/** One completed OHLC bar — a raw fact; recognizing a pattern in it (pin bar, etc.) is a strategy decision. */
data class Candle(
    val open: BigDecimal,
    val high: BigDecimal,
    val low: BigDecimal,
    val close: BigDecimal,
)

/**
 * Order-flow / derivatives context for a symbol at a point in time. Optional
 * fields the source can't yet produce (e.g. profile not built on first tick)
 * are null rather than zero, so strategies don't mistake "unknown" for "flat".
 */
data class IndicatorSnapshot(
    val symbol: Symbol,
    val fundingRate: BigDecimal,
    val openInterest: BigDecimal,
    val cvd: BigDecimal,
    /** Total traded size (buy+sell) since the previous snapshot — raw fact; "is this a surge" is a strategy decision. */
    val intervalVolume: BigDecimal,
    val monthlyVwap: BigDecimal,
    val sessionProfile: SessionProfile?,
    /** Most recently *closed* short-timeframe candle — for candlestick-pattern checks (pin bar, etc.). */
    val recentCandle: Candle?,
    /**
     * 4-hour market-structure stop levels: the swing low that started the rally
     * into the most recent confirmed swing high ([structuralStopLong] — a break
     * below it invalidates the higher-low structure a long depends on), and the
     * mirror for shorts ([structuralStopShort] — the swing high before the most
     * recent swing low). Null until enough 4H history has produced a confirmed pair.
     */
    val structuralStopLong: BigDecimal?,
    val structuralStopShort: BigDecimal?,
    /** 50-period EMA of daily closes — a higher-timeframe trend reference. Null until enough daily history. */
    val dailyEma50: BigDecimal?,
    /**
     * Volume-weighted average price for the *current* UTC day, reset at 00:00.
     * Unlike [monthlyVwap] — which a sustained move leaves far behind — this tracks price
     * closely enough in a trend to be a level price actually returns to and retests.
     * Null until the day has enough volume to weight.
     */
    val dailyVwap: BigDecimal?,
    /**
     * The "golden pocket": the 0.618–0.65 retracement band of the most recent completed
     * down-leg (highest confirmed swing high, to the lowest confirmed swing low after it).
     * It sits *above* the low that follows it, so a long rallying up into this band is
     * approaching the zone where the prior decline is most likely to reassert — the natural
     * place to bank part of the position. Null until a completed down-leg is confirmed.
     */
    val goldenPocket: PriceZone?,
    val timestamp: Instant,
)
