package io.cryptobot.adapter.okx

import java.math.BigDecimal

data class OkxCurrencyBalance(
    val ccy: String,
    val availableBalance: BigDecimal,
    val frozenBalance: BigDecimal,
    val equity: BigDecimal,
)

data class OkxPositionSummary(
    val instId: String,
    val instType: String,
    val side: String,
    /** Size in **contracts**, as the exchange reports it — not base-asset units. See [notionalUsd]. */
    val quantity: BigDecimal,
    val entryPrice: BigDecimal,
    val markPrice: BigDecimal,
    val unrealizedPnl: BigDecimal,
    val leverage: BigDecimal,
    val marginMode: String,
    /**
     * What the position is actually worth in USD. A contract count is meaningless on its own —
     * 3 ETH contracts and 3 BTC contracts differ by orders of magnitude — so this is the number
     * that answers "how big is this position". Null when the exchange doesn't report it.
     */
    val notionalUsd: BigDecimal?,
    /** Margin actually locked up for this position. */
    val marginUsd: BigDecimal?,
    /** Liquidation price. There is no pre-trade liquidation guard yet, so showing it matters. */
    val liquidationPrice: BigDecimal?,
)

data class OkxAccountOverview(
    val totalEquityUsd: BigDecimal,
    val currencies: List<OkxCurrencyBalance>,
    val positions: List<OkxPositionSummary>,
)

/**
 * Read-only OKX account view: unified-account equity/balances plus open
 * margin/futures/swap positions. Deliberately outside the ExecutionPort
 * abstraction — this exposes exchange-native detail (per-currency frozen
 * balance, leverage) that the generic AccountState/Position domain model
 * doesn't carry, purely for dashboard reporting. Never places or cancels orders.
 */
class OkxAccountReporter(private val client: OkxRestClient) {

    suspend fun fetchOverview(): OkxAccountOverview {
        val balance = client.get("/api/v5/account/balance")
        val balanceData = balance["data"]?.firstOrNull()
        val totalEq = balanceData?.get("totalEq")?.asText()?.toBigDecimalOrNull() ?: BigDecimal.ZERO
        val currencies = balanceData?.get("details").orEmpty()
            .map {
                OkxCurrencyBalance(
                    ccy = it["ccy"].asText(),
                    availableBalance = it["availBal"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
                    frozenBalance = it["frozenBal"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
                    equity = it["eq"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
                )
            }
            .filter { it.equity.signum() != 0 || it.availableBalance.signum() != 0 || it.frozenBalance.signum() != 0 }
            .sortedByDescending { it.equity }

        val positionsResp = client.get("/api/v5/account/positions")
        val positions = positionsResp["data"].orEmpty()
            .map {
                OkxPositionSummary(
                    instId = it["instId"].asText(),
                    instType = it["instType"].asText(),
                    side = it["posSide"].asText(),
                    quantity = it["pos"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
                    entryPrice = it["avgPx"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
                    markPrice = it["markPx"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
                    unrealizedPnl = it["upl"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
                    leverage = it["lever"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
                    marginMode = it["mgnMode"].asText(),
                    // Left null rather than defaulted to zero when absent: "unknown size" must not
                    // render as "worth nothing" on a dashboard used to judge exposure.
                    notionalUsd = it["notionalUsd"]?.asText()?.toBigDecimalOrNull(),
                    marginUsd = it["margin"]?.asText()?.toBigDecimalOrNull(),
                    liquidationPrice = it["liqPx"]?.asText()?.toBigDecimalOrNull(),
                )
            }
            .filter { it.quantity.signum() != 0 }

        return OkxAccountOverview(totalEq, currencies, positions)
    }
}

private fun com.fasterxml.jackson.databind.JsonNode?.orEmpty(): List<com.fasterxml.jackson.databind.JsonNode> =
    this?.toList() ?: emptyList()

private fun String.toBigDecimalOrNull(): BigDecimal? = try {
    if (isBlank()) null else BigDecimal(this)
} catch (e: NumberFormatException) {
    null
}
