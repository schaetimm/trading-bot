package io.cryptobot.core.engine

import io.cryptobot.core.domain.LiquidityBias
import io.cryptobot.core.port.MacroLiquidityPort
import org.slf4j.LoggerFactory
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

/**
 * Caches the current [LiquidityBias] and only re-pulls the M2 series every
 * [refreshInterval] — M2 is a slow series, so there's no point recomputing it
 * on every price tick. Safe to call [current] from the hot path: it does I/O at
 * most once per interval and otherwise returns the cached value.
 *
 * Fails safe: if the source throws, the last good bias is kept (or neutral if we
 * never got one), so a macro-data hiccup can never stall or distort the trading
 * pipeline. The refresh is triggered lazily from [current] rather than on its own
 * coroutine, so one dead source can't leak a background loop per instrument.
 */
class LiquidityBiasProvider(
    private val port: MacroLiquidityPort,
    private val calculator: LiquidityBiasCalculator,
    private val refreshInterval: Duration,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val cached = AtomicReference(LiquidityBias.neutral("macro liquidity not yet computed"))
    private val lastRefresh = AtomicReference<Instant?>(null)

    suspend fun current(): LiquidityBias {
        val now = clock.instant()
        val last = lastRefresh.get()
        if (last == null || Duration.between(last, now) >= refreshInterval) {
            lastRefresh.set(now) // set first so a slow/failing source doesn't hammer on every tick
            try {
                val bias = calculator.compute(port.m2Series(), now.atZone(clock.zone).toLocalDate())
                cached.set(bias)
                log.info("Liquidity bias refreshed: {}", bias.note)
            } catch (e: Exception) {
                log.warn("Liquidity bias refresh failed, keeping last value ({})", cached.get().note, e)
            }
        }
        return cached.get()
    }
}
