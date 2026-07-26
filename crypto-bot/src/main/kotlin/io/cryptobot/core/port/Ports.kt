package io.cryptobot.core.port

import io.cryptobot.core.domain.AccountState
import io.cryptobot.core.domain.Fill
import io.cryptobot.core.domain.IndicatorSnapshot
import io.cryptobot.core.domain.M2Observation
import io.cryptobot.core.domain.OrderRequest
import io.cryptobot.core.domain.OrderResult
import io.cryptobot.core.domain.Position
import io.cryptobot.core.domain.Symbol
import io.cryptobot.core.domain.Tick
import kotlinx.coroutines.flow.Flow
import java.math.BigDecimal

/** Read side: a continuous stream of market data (a WebSocket feed in production). */
interface MarketDataPort {
    fun stream(symbols: List<Symbol>): Flow<Tick>
}

/** Read side: order-flow / derivatives context (funding, OI, CVD, VWAP, session profile). */
interface IndicatorPort {
    fun stream(symbols: List<Symbol>): Flow<IndicatorSnapshot>
}

/**
 * Read side: a broad money-supply series (typically global M2) for the slow
 * macro-liquidity position-size bias. Polled rarely — M2 moves weekly/monthly,
 * not per tick — so this returns the whole known series and lets the core decide
 * the reference point. A live source (e.g. FRED) is the main extension point;
 * [io.cryptobot.adapter.macro.StaticM2DataPort] serves a series pasted into config.
 */
interface MacroLiquidityPort {
    suspend fun m2Series(): List<M2Observation>
}

/**
 * Write side: everything the engine needs to act and to reconcile.
 * The exchange is the source of truth — [fetchAccount] / [fetchPositions] are
 * used on startup to rebuild local state, never the other way round.
 */
interface ExecutionPort {
    suspend fun place(order: OrderRequest): OrderResult
    suspend fun cancel(clientOid: String, symbol: Symbol)
    suspend fun fetchPositions(): List<Position>
    suspend fun fetchAccount(): AccountState

    /**
     * Parks a reduce-only stop *at the exchange* that closes [quantity] of [symbol] when price
     * crosses [triggerPrice]. Returns the exchange's id for it, or null if it couldn't be placed.
     *
     * This exists because a stop held in the bot's own memory is not a stop: it protects nothing
     * while the process is restarting, the feed is stale, or the kill switch is armed — the exact
     * situations a stop is for. Deliberately abstract rather than a defaulted no-op, so a new
     * adapter has to decide how it honours this instead of silently reporting protection it
     * doesn't provide.
     */
    suspend fun placeStopLoss(symbol: Symbol, triggerPrice: BigDecimal, quantity: BigDecimal): String?

    /** Removes a stop placed by [placeStopLoss]. Must not throw when it's already gone (triggered or cancelled). */
    suspend fun cancelStopLoss(symbol: Symbol, stopId: String)
}

/** Persistence and audit trail. */
interface StateStore {
    suspend fun recordFill(fill: Fill)
    suspend fun recentFills(limit: Int = 50): List<Fill>
}
