package io.cryptobot.core.engine

import io.cryptobot.core.domain.AccountState
import io.cryptobot.core.domain.Fill
import io.cryptobot.core.domain.IndicatorSnapshot
import io.cryptobot.core.domain.LiquidityBias
import io.cryptobot.core.domain.OrderRequest
import io.cryptobot.core.domain.OrderResult
import io.cryptobot.core.domain.OrderStatus
import io.cryptobot.core.domain.Position
import io.cryptobot.core.domain.PositionSide
import io.cryptobot.core.domain.Side
import io.cryptobot.core.domain.Signal
import io.cryptobot.core.domain.Symbol
import io.cryptobot.core.domain.Tick
import io.cryptobot.core.port.ExecutionPort
import io.cryptobot.core.port.IndicatorPort
import io.cryptobot.core.port.MarketDataPort
import io.cryptobot.core.port.StateStore
import io.cryptobot.core.risk.DayCheck
import io.cryptobot.core.risk.KillSwitch
import io.cryptobot.core.risk.RiskDecision
import io.cryptobot.core.risk.RiskManager
import io.cryptobot.core.strategy.Strategy
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * The pipeline:  tick -> strategy -> signal -> sizing -> RISK GATE -> execution -> fill.
 *
 * Runs until the surrounding coroutine scope is cancelled. A watchdog coroutine
 * arms the kill switch if the market feed goes stale. Order-flow indicators are
 * collected on their own coroutine and cached — the strategy always sees the
 * latest known snapshot rather than blocking price ticks on an indicator refresh.
 */
class TradingEngine(
    private val symbols: List<Symbol>,
    private val marketData: MarketDataPort,
    private val indicators: IndicatorPort,
    private val execution: ExecutionPort,
    private val strategy: Strategy,
    private val risk: RiskManager,
    private val sizer: PositionSizer,
    private val store: StateStore,
    private val killSwitch: KillSwitch,
    /** Optional slow macro-liquidity bias on fresh-entry size. Null = always neutral (feature off). */
    private val liquidityBias: LiquidityBiasProvider? = null,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    data class Status(
        val running: Boolean,
        val lastTick: Instant?,
        val lastPrice: BigDecimal?,
        val account: AccountState?,
        val ordersPlaced: Long,
        val ordersRejected: Long,
        val indicators: IndicatorSnapshot?,
        val liquidityBias: LiquidityBias?,
    )

    private val status = AtomicReference(
        Status(false, null, null, null, 0, 0, null, null)
    )
    private val latestIndicators = AtomicReference<IndicatorSnapshot?>(null)

    /** Exchange-side stop currently protecting each symbol's position, so it can be replaced or reaped. */
    private val activeStops = ConcurrentHashMap<Symbol, String>()

    /** Latches the day-stop so it flattens and logs once, not on every tick that stays past the limit. */
    @Volatile
    private var dayStopHandled = false

    fun status(): Status = status.get()

    suspend fun run() = coroutineScope {
        reconcile()
        status.updateAndGet { it.copy(running = true) }
        launch { watchdog() }
        launch {
            indicators.stream(symbols)
                .conflate()
                .collect {
                    latestIndicators.set(it)
                    status.updateAndGet { s -> s.copy(indicators = it) }
                }
        }
        marketData.stream(symbols)
            .conflate() // always act on the freshest price; drop stale backlog
            .collect { tick -> handleTick(tick) }
    }

    /** On startup the exchange is the source of truth, not local memory. */
    private suspend fun reconcile() {
        val account = execution.fetchAccount()
        status.updateAndGet { it.copy(account = account) }
        val open = account.positions.count { it.side != PositionSide.FLAT }
        log.info("Reconciled with exchange: equity={}, open positions={}", account.equity, open)
    }

    private suspend fun watchdog() {
        while (true) {
            delay(WATCHDOG_INTERVAL.toMillis())
            val last = status.get().lastTick ?: continue
            if (Duration.between(last, Instant.now()) > STALE_FEED_LIMIT && !killSwitch.isArmed()) {
                killSwitch.arm("market feed stale (>${STALE_FEED_LIMIT.seconds}s)")
                log.error("Watchdog: market feed stale, kill switch armed")
            }
        }
    }

    private suspend fun handleTick(tick: Tick) {
        status.updateAndGet { it.copy(lastTick = tick.timestamp, lastPrice = tick.price) }

        // Fetched every tick (not just when a signal fires) so strategies that scale
        // into an existing position — pyramiding — always see the exchange's current
        // truth, never their own guess about what an earlier order did.
        val account = execution.fetchAccount()
        status.updateAndGet { it.copy(account = account) }
        val currentPosition = account.positions.firstOrNull { it.symbol == tick.symbol && it.side != PositionSide.FLAT }

        // A stop outliving the position it protected is not harmless: it would sit at the exchange
        // and fire against whatever position opens next. Reap it as soon as the exchange says flat.
        if (currentPosition == null) releaseStop(tick.symbol)

        // Daily limits are checked here, on every tick, not just when a signal fires — a profit
        // target that is only noticed on the next Enter/Exit could sit crossed for hours.
        when (val day = risk.checkDay(account)) {
            is DayCheck.ProfitTargetReached -> {
                // Flatten, because equity includes unrealised P&L: hitting +x% with a position
                // still open means the gain exists on paper only and can evaporate on the next
                // tick. Banking it is the entire point of having a target.
                if (!dayStopHandled) {
                    dayStopHandled = true
                    log.warn(
                        "Daily profit target reached: equity {} (+{}%) — closing out and standing down for the day.",
                        day.equity, day.changePct.movePointRight(2),
                    )
                    flatten().forEach { log.warn("  day-stop: {}", it) }
                }
                return
            }
            is DayCheck.LossLimitHit -> {
                // Deliberately does NOT flatten: forcing a loss to be realised is a bigger call
                // than declining to open more, and this limit has always only stopped new trades.
                if (!dayStopHandled) {
                    dayStopHandled = true
                    log.error(
                        "Daily loss limit hit: equity {} ({}%) — no new trades today, open positions left as they are.",
                        day.equity, day.changePct.movePointRight(2),
                    )
                }
                return
            }
            DayCheck.Continue -> dayStopHandled = false
        }

        val signal = strategy.onTick(tick, latestIndicators.get(), currentPosition)
        if (signal is Signal.Hold) return

        // Slow macro-liquidity bias on fresh-entry size only (cached; refreshes rarely).
        // Neutral 1.0 when the feature is off, so nothing else in the pipeline changes.
        val bias = liquidityBias?.current() ?: LiquidityBias.neutral("macro liquidity off")
        status.updateAndGet { it.copy(liquidityBias = bias) }

        val request = toOrderRequest(signal, account, tick.price, bias.multiplier) ?: return

        when (val decision = risk.evaluate(request, account, tick.price)) {
            is RiskDecision.Rejected -> {
                status.updateAndGet { it.copy(ordersRejected = it.ordersRejected + 1) }
                log.warn("Order rejected by risk gate: {}", decision.reason)
            }
            is RiskDecision.Approved -> {
                val result = execute(decision.order)
                val protectAt = (signal as? Signal.Exit)?.protectRemainderAt
                if (protectAt != null && result != null) {
                    protectRemainder(tick.symbol, protectAt, currentPosition, result)
                }
            }
        }
    }

    /**
     * Parks an exchange-side stop on whatever is left after a partial exit.
     *
     * Only ever called off the back of a *filled* reduce-only order, so the remainder is known
     * rather than assumed: the position as the exchange last reported it, minus what just closed.
     * A fully-closed position leaves nothing to protect and no stop is placed. Any previous stop is
     * released first — two live stops on one position would double-close it.
     */
    private suspend fun protectRemainder(
        symbol: Symbol,
        triggerPrice: BigDecimal,
        positionBeforeExit: Position?,
        result: OrderResult,
    ) {
        val before = positionBeforeExit?.quantity ?: return
        val remaining = before - result.filledQuantity
        if (remaining.signum() <= 0) {
            log.info("Nothing left of {} after the partial exit — no stop needed", symbol)
            return
        }
        releaseStop(symbol)
        try {
            val stopId = execution.placeStopLoss(symbol, triggerPrice, remaining)
            if (stopId != null) {
                activeStops[symbol] = stopId
            } else {
                log.error("No exchange-side stop for {} — {} remains UNPROTECTED at the exchange", symbol, remaining)
            }
        } catch (e: Exception) {
            log.error("Failed to place exchange-side stop for {} at {}", symbol, triggerPrice, e)
        }
    }

    private suspend fun releaseStop(symbol: Symbol) {
        val stopId = activeStops.remove(symbol) ?: return
        try {
            execution.cancelStopLoss(symbol, stopId)
        } catch (e: Exception) {
            log.warn("Failed to cancel exchange-side stop {} for {}", stopId, symbol, e)
        }
    }

    private fun toOrderRequest(
        signal: Signal,
        account: AccountState,
        price: BigDecimal,
        biasMultiplier: BigDecimal,
    ): OrderRequest? =
        when (signal) {
            // The macro bias scales fresh entries only. Scale-ins mirror the existing
            // position's notional (that's how the blended entry math works — below), so
            // biasing them would break it; the bias already shaped the base they build on.
            is Signal.Enter -> OrderRequest(
                clientOid = UUID.randomUUID().toString(),
                symbol = signal.symbol,
                side = signal.side,
                quantity = sizer.quantityFor(account, price, biasMultiplier),
                leverage = signal.leverage,
            ).takeIf { it.quantity.signum() > 0 }

            is Signal.ScaleIn -> {
                val pos = account.positions
                    .firstOrNull { it.symbol == signal.symbol && it.side != PositionSide.FLAT }
                    ?: return null
                // Same notional as the existing position at the current price, so the
                // blended (quantity-weighted) entry the exchange reports lands at the
                // simple average of the old entry and this fill — see OrderFlowStrategy.
                val existingNotional = pos.quantity * pos.entryPrice
                val addQuantity = if (price.signum() > 0) {
                    existingNotional.divide(price, 8, RoundingMode.HALF_UP)
                } else {
                    BigDecimal.ZERO
                }
                OrderRequest(
                    clientOid = UUID.randomUUID().toString(),
                    symbol = signal.symbol,
                    side = if (pos.side == PositionSide.LONG) Side.BUY else Side.SELL,
                    quantity = addQuantity,
                    leverage = signal.leverage,
                ).takeIf { it.quantity.signum() > 0 }
            }

            is Signal.Exit -> {
                val pos = account.positions
                    .firstOrNull { it.symbol == signal.symbol && it.side != PositionSide.FLAT }
                    ?: return null
                OrderRequest(
                    clientOid = UUID.randomUUID().toString(),
                    symbol = signal.symbol,
                    side = if (pos.side == PositionSide.LONG) Side.SELL else Side.BUY,
                    quantity = exitQuantity(pos.quantity, signal.fraction),
                    reduceOnly = true,
                )
            }

            Signal.Hold -> null
        }

    /**
     * Quantity for a (possibly partial) exit.
     *
     * [fraction] is clamped to (0, 1]: a nonsensical value must never silently become a
     * larger-than-position order, and a zero/negative one closes everything rather than
     * placing nothing — for an exit, doing too much is safe and doing nothing is not.
     *
     * The exchange's own lot-size floor is deliberately *not* applied here — core doesn't know
     * what a contract is (see OkxExecutionPort's class doc). A partial that floors below the
     * exchange minimum is handled at that boundary instead.
     */
    private fun exitQuantity(positionQuantity: BigDecimal, fraction: BigDecimal): BigDecimal {
        if (fraction.signum() <= 0 || fraction >= BigDecimal.ONE) return positionQuantity
        val partial = (positionQuantity * fraction).setScale(8, RoundingMode.DOWN)
        return if (partial.signum() > 0) partial else positionQuantity
    }

    /**
     * Closes the open position for [symbol] at market, on request rather than on a signal.
     *
     * Goes through the ordinary pipeline — reduce-only order, risk gate, execution, fill recorded —
     * so a manual close is audited exactly like a strategy-driven one and any exchange-side stop is
     * reaped with it. It deliberately does *not* consult the strategy: this is the operator
     * overriding it, which is the whole point of having the control.
     *
     * Note the kill switch does not block this (reduce-only orders pass by design), so an armed
     * bot can still be flattened — the situation where you most want to.
     *
     * Returns a human-readable outcome for the API to relay.
     */
    suspend fun flatten(): List<String> = symbols.map { flatten(it) }

    private suspend fun flatten(symbol: Symbol): String {
        val account = execution.fetchAccount()
        val position = account.positions.firstOrNull { it.symbol == symbol && it.side != PositionSide.FLAT }
            ?: return "no open position for $symbol"
        val price = status.get().lastPrice
            ?: return "no price seen yet for $symbol — refusing to size a close blind"

        val request = OrderRequest(
            clientOid = UUID.randomUUID().toString(),
            symbol = symbol,
            side = if (position.side == PositionSide.LONG) Side.SELL else Side.BUY,
            quantity = position.quantity,
            reduceOnly = true,
        )
        log.warn("Manual flatten requested for {}: closing {} {} @ ~{}", symbol, position.side, position.quantity, price)

        return when (val decision = risk.evaluate(request, account, price)) {
            is RiskDecision.Rejected -> {
                status.updateAndGet { it.copy(ordersRejected = it.ordersRejected + 1) }
                "rejected by risk gate: ${decision.reason}"
            }
            is RiskDecision.Approved -> {
                val result = execute(decision.order)
                releaseStop(symbol)
                if (result == null) {
                    "close order for $symbol did not fill — check the log"
                } else {
                    "closed ${result.filledQuantity} ${symbol} @ ${result.avgPrice}"
                }
            }
        }
    }

    /** Returns the fill on success, or null when nothing filled — the caller may need to react to it. */
    private suspend fun execute(order: OrderRequest): OrderResult? {
        try {
            val result = execution.place(order)
            if (result.status == OrderStatus.FILLED || result.status == OrderStatus.PARTIALLY_FILLED) {
                store.recordFill(
                    Fill(
                        clientOid = order.clientOid,
                        symbol = result.symbol,
                        side = result.side,
                        quantity = result.filledQuantity,
                        price = result.avgPrice,
                        timestamp = result.timestamp,
                    )
                )
                status.updateAndGet { it.copy(ordersPlaced = it.ordersPlaced + 1) }
                log.info("Filled {} {} {} @ {}", result.side, result.filledQuantity, result.symbol, result.avgPrice)
                return result
            }
            // An order the exchange (or the adapter, e.g. below one contract) refused is a
            // rejection and must show up as one — otherwise the dashboard reads 0/0 while the
            // strategy is signalling repeatedly and nothing is reaching the market.
            if (result.status == OrderStatus.REJECTED) {
                status.updateAndGet { it.copy(ordersRejected = it.ordersRejected + 1) }
            }
            log.warn("Order not filled (status={})", result.status)
            return null
        } catch (e: Exception) {
            // A production engine tracks consecutive failures and arms the kill switch.
            log.error("Execution failed for clientOid={}", order.clientOid, e)
            return null
        }
    }

    companion object {
        private val WATCHDOG_INTERVAL: Duration = Duration.ofSeconds(5)
        private val STALE_FEED_LIMIT: Duration = Duration.ofSeconds(30)
    }
}
