package io.cryptobot.core.strategy

import io.cryptobot.core.domain.IndicatorSnapshot
import io.cryptobot.core.domain.Position
import io.cryptobot.core.domain.Side
import io.cryptobot.core.domain.Signal
import io.cryptobot.core.domain.Symbol
import io.cryptobot.core.domain.Tick
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.ArrayDeque

/**
 * Pure trading logic: receives ticks (and the latest known order-flow context
 * and current position), emits signals. Must not call exchanges or touch
 * persistence — that keeps strategies trivial to unit-test and swap.
 * [indicators] is null until the source has produced its first snapshot;
 * [position] is null while flat. Strategies that don't need either can ignore
 * the parameters entirely. [position] reflects what the exchange last
 * reported, not what the strategy itself believes it has done — a rejected
 * or still-pending order simply won't show up here yet.
 */
interface Strategy {
    fun onTick(tick: Tick, indicators: IndicatorSnapshot?, position: Position?): Signal
}

/**
 * Example only. Enters LONG when the fast SMA crosses above the slow SMA and
 * exits when it crosses back below. Swap this out for your own logic —
 * the engine doesn't care which Strategy it runs.
 */
class SmaCrossoverStrategy(
    private val symbol: Symbol,
    private val fastPeriod: Int = 10,
    private val slowPeriod: Int = 30,
) : Strategy {

    private val prices = ArrayDeque<BigDecimal>()
    private var lastFastAboveSlow: Boolean? = null

    override fun onTick(tick: Tick, indicators: IndicatorSnapshot?, position: Position?): Signal {
        if (tick.symbol != symbol) return Signal.Hold

        prices.addLast(tick.price)
        while (prices.size > slowPeriod) prices.removeFirst()
        if (prices.size < slowPeriod) return Signal.Hold

        val fastAbove = sma(fastPeriod) > sma(slowPeriod)
        val signal = when (lastFastAboveSlow) {
            null -> Signal.Hold
            false -> if (fastAbove) Signal.Enter(symbol, Side.BUY) else Signal.Hold
            true -> if (!fastAbove) Signal.Exit(symbol) else Signal.Hold
        }
        lastFastAboveSlow = fastAbove
        return signal
    }

    private fun sma(period: Int): BigDecimal {
        val window = prices.toList().takeLast(period)
        return window.reduce(BigDecimal::add)
            .divide(BigDecimal(window.size), 8, RoundingMode.HALF_UP)
    }
}
