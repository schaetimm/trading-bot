package io.cryptobot.adapter.macro

import io.cryptobot.core.domain.M2Observation
import io.cryptobot.core.port.MacroLiquidityPort

/**
 * A [MacroLiquidityPort] backed by a fixed series pasted into config
 * (`bot.macro-liquidity.series`), no external dependency or secret required.
 *
 * Global M2 (in USD) isn't served by a clean free, no-auth endpoint, so the
 * offline-friendly default is: keep a short trailing series in `application.yml`
 * and refresh it by hand every so often — M2 only updates weekly/monthly, and
 * this feeds a deliberately slow bias, so a stale-by-days series is fine.
 *
 * To make it live instead, implement [MacroLiquidityPort] against a real source
 * (e.g. a `FredM2DataPort` hitting FRED's `WM2NS`/`M2SL` series with a free API
 * key, or a global-M2 aggregate) and swap the `@Bean` in `BotConfig`. The core
 * calculator and the rest of the engine stay unchanged — same seam as adding a
 * live exchange.
 */
class StaticM2DataPort(private val series: List<M2Observation>) : MacroLiquidityPort {
    override suspend fun m2Series(): List<M2Observation> = series
}
