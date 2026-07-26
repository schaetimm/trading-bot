package io.cryptobot.app.api

import io.cryptobot.adapter.okx.OkxAccountReporter
import org.slf4j.LoggerFactory
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** Read-only OKX account view for the dashboard — independent of bot.mode, never trades. */
@RestController
@RequestMapping("/api/okx")
class OkxAccountController(private val reporter: OkxAccountReporter?) {

    private val log = LoggerFactory.getLogger(javaClass)

    @GetMapping("/account")
    suspend fun account(): Map<String, Any?> {
        if (reporter == null) {
            return mapOf("connected" to false)
        }
        return try {
            val overview = reporter.fetchOverview()
            mapOf(
                "connected" to true,
                "totalEquityUsd" to overview.totalEquityUsd,
                "currencies" to overview.currencies.map {
                    mapOf(
                        "ccy" to it.ccy,
                        "available" to it.availableBalance,
                        "frozen" to it.frozenBalance,
                        "equity" to it.equity,
                    )
                },
                "positions" to overview.positions.map {
                    mapOf(
                        "instId" to it.instId,
                        "instType" to it.instType,
                        "side" to it.side,
                        "quantity" to it.quantity,
                        "entryPrice" to it.entryPrice,
                        "markPrice" to it.markPrice,
                        "unrealizedPnl" to it.unrealizedPnl,
                        "leverage" to it.leverage,
                        "marginMode" to it.marginMode,
                        "notionalUsd" to it.notionalUsd,
                        "marginUsd" to it.marginUsd,
                        "liquidationPrice" to it.liquidationPrice,
                    )
                },
            )
        } catch (e: Exception) {
            log.warn("OKX account fetch failed: {}", e.message)
            mapOf("connected" to true, "error" to e.message)
        }
    }
}
