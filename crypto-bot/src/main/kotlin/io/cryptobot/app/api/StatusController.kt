package io.cryptobot.app.api

import io.cryptobot.app.InstrumentRuntime
import io.cryptobot.app.config.BotProperties
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

@RestController
@RequestMapping("/api")
class StatusController(
    private val runtimes: List<InstrumentRuntime>,
    private val props: BotProperties,
) {
    @GetMapping("/status")
    suspend fun status(): Map<String, Any?> = mapOf(
        "mode" to props.mode,
        "instruments" to runtimes.associate { it.name to instrumentStatus(it) },
    )

    private suspend fun instrumentStatus(rt: InstrumentRuntime): Map<String, Any?> {
        val s = rt.engine.status()
        val ks = rt.killSwitch.snapshot()
        val fills = rt.stateStore.recentFills(20)

        return mapOf(
            "running" to s.running,
            "lastTick" to s.lastTick?.toString(),
            "lastPrice" to s.lastPrice,
            "ordersPlaced" to s.ordersPlaced,
            "ordersRejected" to s.ordersRejected,
            "killSwitch" to mapOf(
                "armed" to ks.armed,
                "reason" to ks.reason,
                "since" to ks.since?.toString(),
            ),
            "account" to s.account?.let { acc ->
                mapOf(
                    "equity" to acc.equity,
                    "availableBalance" to acc.availableBalance,
                    "positions" to acc.positions.map { p ->
                        mapOf(
                            "symbol" to p.symbol.value,
                            "side" to p.side.name,
                            "quantity" to p.quantity,
                            "entryPrice" to p.entryPrice,
                            "markPrice" to p.markPrice,
                            "unrealizedPnl" to p.unrealizedPnl,
                            "leverage" to p.leverage,
                        )
                    },
                )
            },
            "fills" to fills.map { f ->
                mapOf(
                    "symbol" to f.symbol.value,
                    "side" to f.side.name,
                    "quantity" to f.quantity,
                    "price" to f.price,
                    "timestamp" to f.timestamp.toString(),
                )
            },
            "indicators" to s.indicators?.let { ind ->
                mapOf(
                    "fundingRate" to ind.fundingRate,
                    "openInterest" to ind.openInterest,
                    "cvd" to ind.cvd,
                    "intervalVolume" to ind.intervalVolume,
                    "monthlyVwap" to ind.monthlyVwap,
                    "sessionProfile" to ind.sessionProfile?.let { p ->
                        mapOf("poc" to p.poc, "valueAreaHigh" to p.valueAreaHigh, "valueAreaLow" to p.valueAreaLow)
                    },
                    "structuralStopLong" to ind.structuralStopLong,
                    "structuralStopShort" to ind.structuralStopShort,
                    "dailyEma50" to ind.dailyEma50,
                    "dailyVwap" to ind.dailyVwap,
                    "goldenPocket" to ind.goldenPocket?.let { g ->
                        mapOf("low" to g.low, "high" to g.high)
                    },
                )
            },
            "liquidityBias" to s.liquidityBias?.let { b ->
                mapOf(
                    "multiplier" to b.multiplier,
                    "m2ChangePct" to b.m2ChangePct,
                    "shiftDays" to b.shiftDays,
                    "referenceDate" to b.referenceDate?.toString(),
                    "note" to b.note,
                )
            },
        )
    }
}
