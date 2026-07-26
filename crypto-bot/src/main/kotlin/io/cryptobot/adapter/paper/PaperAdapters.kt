package io.cryptobot.adapter.paper

import io.cryptobot.core.domain.AccountState
import io.cryptobot.core.domain.OrderRequest
import io.cryptobot.core.domain.OrderResult
import io.cryptobot.core.domain.OrderStatus
import io.cryptobot.core.domain.Position
import io.cryptobot.core.domain.PositionSide
import io.cryptobot.core.domain.Side
import io.cryptobot.core.domain.Symbol
import io.cryptobot.core.domain.Tick
import io.cryptobot.core.port.ExecutionPort
import io.cryptobot.core.port.MarketDataPort
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/** Shared last price between the simulated feed and the simulated exchange. */
class PaperMarket(initial: BigDecimal) {
    @Volatile
    var price: BigDecimal = initial
}

/** Simulated price feed (random walk) so the engine runs end-to-end without an exchange. */
class PaperMarketDataPort(
    private val market: PaperMarket,
    private val tickMillis: Long = 1000,
    private val volatility: Double = 0.0008,
) : MarketDataPort {

    override fun stream(symbols: List<Symbol>): Flow<Tick> = flow {
        val symbol = symbols.first()
        var price = market.price.toDouble()
        while (true) {
            val drift = (Random.nextDouble() - 0.5) * 2 * volatility
            price *= (1 + drift)
            val rounded = BigDecimal.valueOf(price).setScale(2, RoundingMode.HALF_UP)
            market.price = rounded
            emit(Tick(symbol, rounded, Instant.now()))
            delay(tickMillis)
        }
    }
}

class PaperMarginException(message: String) : Exception(message)

/**
 * In-memory simulated exchange: fills instantly at the last price and keeps a
 * single net position per symbol. Simulates isolated margin at [Position.leverage]:
 * each fill checks required margin against free balance and rejects if it doesn't
 * fit, the same way a real margin account would. Still simplified — no fees, no
 * slippage, no resting orders, no liquidation. Good enough to exercise the pipeline
 * (including leverage/pyramiding) before it ever touches a real order.
 */
class PaperExecutionPort(
    private val market: PaperMarket,
    startingBalance: BigDecimal = BigDecimal("10000"),
) : ExecutionPort {

    @Volatile
    private var cash: BigDecimal = startingBalance
    private val positions = ConcurrentHashMap<Symbol, Position>()

    override suspend fun place(order: OrderRequest): OrderResult {
        val price = order.price ?: market.price
        val existing = positions[order.symbol]
        val prevSigned = existing?.signedQuantity() ?: BigDecimal.ZERO
        val signed = if (order.side == Side.BUY) order.quantity else order.quantity.negate()

        // Realize P&L on the portion of this trade that closes existing exposure —
        // cash only ever moved on open before, so equity looked frozen even after fills.
        if (existing != null && existing.side != PositionSide.FLAT && prevSigned.signum() != signed.signum()) {
            val closingQty = prevSigned.abs().min(signed.abs())
            val pnlPerUnit = if (existing.side == PositionSide.LONG) price - existing.entryPrice else existing.entryPrice - price
            cash += pnlPerUnit * closingQty
        }

        val newSigned = prevSigned + signed
        val newSide = when {
            newSigned.signum() > 0 -> PositionSide.LONG
            newSigned.signum() < 0 -> PositionSide.SHORT
            else -> PositionSide.FLAT
        }
        val entry = when {
            existing == null || existing.side == PositionSide.FLAT -> price // opening fresh
            prevSigned.signum() == signed.signum() -> {
                // Adding to the same side: quantity-weighted average entry, same as a real exchange.
                val oldNotional = existing.quantity * existing.entryPrice
                val addedNotional = signed.abs() * price
                (oldNotional + addedNotional).divide(newSigned.abs(), 8, RoundingMode.HALF_UP)
            }
            newSide == existing.side -> existing.entryPrice // reducing but not through zero: cost basis unchanged
            else -> price // flipped through zero to the opposite side (or closed to FLAT, where entry is unused)
        }
        // Leverage carries over from the existing position unless this order sets a new
        // one (a scale-in raising leverage) — it's a whole-position setting, not per-fill.
        val newLeverage = order.leverage ?: existing?.leverage ?: BigDecimal.ONE
        val newPosition = Position(order.symbol, newSide, newSigned.abs(), entry, price, newLeverage)

        if (!order.reduceOnly) {
            val marginDelta = newPosition.marginRequired() - (existing?.marginRequired() ?: BigDecimal.ZERO)
            val freeMargin = cash - totalMarginReserved()
            if (marginDelta.signum() > 0 && marginDelta > freeMargin) {
                throw PaperMarginException(
                    "Insufficient margin for ${order.symbol}: need ${marginDelta.toPlainString()} more, " +
                        "only ${freeMargin.toPlainString()} free (at ${newLeverage}x leverage)"
                )
            }
        }

        positions[order.symbol] = newPosition

        return OrderResult(
            clientOid = order.clientOid,
            exchangeOrderId = "paper-${System.nanoTime()}",
            symbol = order.symbol,
            side = order.side,
            filledQuantity = order.quantity,
            avgPrice = price,
            status = OrderStatus.FILLED,
            timestamp = Instant.now(),
        )
    }

    override suspend fun cancel(clientOid: String, symbol: Symbol) {
        // No resting orders in paper mode.
    }

    private data class SimulatedStop(val id: String, val triggerPrice: BigDecimal, val quantity: BigDecimal)

    private val stops = ConcurrentHashMap<Symbol, SimulatedStop>()

    override suspend fun placeStopLoss(symbol: Symbol, triggerPrice: BigDecimal, quantity: BigDecimal): String? {
        val id = "paper-stop-${System.nanoTime()}"
        stops[symbol] = SimulatedStop(id, triggerPrice, quantity)
        return id
    }

    override suspend fun cancelStopLoss(symbol: Symbol, stopId: String) {
        stops.remove(symbol, stops[symbol]?.takeIf { it.id == stopId })
    }

    /**
     * Triggers any resting simulated stop that price has crossed, then reports positions.
     *
     * Hooked into the read path rather than driven by a clock because the engine calls
     * [fetchAccount] on every tick, which makes it the paper exchange's natural equivalent of "the
     * exchange saw a new price". Without this the demo-mode stop would be recorded and never fire,
     * and the whole point of simulating it is that the protected path gets exercised before it runs
     * on real money.
     */
    private fun triggerStopsIfCrossed() {
        val price = market.price
        for ((symbol, stop) in stops) {
            val position = positions[symbol] ?: continue
            if (position.side == PositionSide.FLAT) {
                stops.remove(symbol)
                continue
            }
            val crossed = when (position.side) {
                PositionSide.LONG -> price < stop.triggerPrice
                PositionSide.SHORT -> price > stop.triggerPrice
                PositionSide.FLAT -> false
            }
            if (!crossed) continue

            val qty = stop.quantity.min(position.quantity)
            val pnlPerUnit =
                if (position.side == PositionSide.LONG) price - position.entryPrice else position.entryPrice - price
            cash += pnlPerUnit * qty
            val remaining = position.quantity - qty
            if (remaining.signum() > 0) {
                positions[symbol] = position.copy(quantity = remaining, markPrice = price)
            } else {
                positions[symbol] = position.copy(side = PositionSide.FLAT, quantity = BigDecimal.ZERO, markPrice = price)
            }
            stops.remove(symbol)
        }
    }

    override suspend fun fetchPositions(): List<Position> {
        triggerStopsIfCrossed()
        return positions.values
            .filter { it.side != PositionSide.FLAT }
            .map { it.copy(markPrice = market.price) }
    }

    override suspend fun fetchAccount(): AccountState {
        val marked = fetchPositions()
        val upnl = marked.sumOf { it.unrealizedPnl }
        return AccountState(equity = cash + upnl, availableBalance = cash - totalMarginReserved(), positions = marked)
    }

    private fun totalMarginReserved(): BigDecimal =
        positions.values.filter { it.side != PositionSide.FLAT }.sumOf { it.marginRequired() }

    /** Isolated margin, frozen at entry price like OKX's own frozenBal — not re-marked every tick. */
    private fun Position.marginRequired(): BigDecimal =
        if (leverage.signum() > 0) (quantity * entryPrice).divide(leverage, 8, RoundingMode.HALF_UP) else quantity * entryPrice

    private fun Position.signedQuantity(): BigDecimal =
        if (side == PositionSide.SHORT) quantity.negate() else quantity
}
