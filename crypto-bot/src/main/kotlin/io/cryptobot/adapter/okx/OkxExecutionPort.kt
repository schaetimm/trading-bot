package io.cryptobot.adapter.okx

import io.cryptobot.core.domain.AccountState
import io.cryptobot.core.domain.OrderRequest
import io.cryptobot.core.domain.OrderResult
import io.cryptobot.core.domain.OrderStatus
import io.cryptobot.core.domain.OrderType
import io.cryptobot.core.domain.Position
import io.cryptobot.core.domain.PositionSide
import io.cryptobot.core.domain.Side
import io.cryptobot.core.domain.Symbol
import io.cryptobot.core.port.ExecutionPort
import kotlinx.coroutines.delay
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.time.Instant

/**
 * Live OKX v5 execution adapter for a single configured instrument.
 *
 * [OrderRequest.quantity] is always base-asset units (BTC, etc.), matching the
 * rest of core (RiskManager's notional check assumes quantity * price). Spot
 * (instType="SPOT") sends that straight through as `sz`. Futures/SWAP send
 * `sz` in contracts instead — the conversion via the instrument's `ctVal`
 * happens only here, at the adapter boundary, so core never needs to know
 * what a "contract" is.
 *
 * [clientOid] is sent as OKX's `clOrdId` (hyphens stripped — OKX only allows
 * alphanumerics) so retries stay idempotent on the exchange side too.
 */
class OkxExecutionPort(
    private val client: OkxRestClient,
    private val symbol: Symbol,
    private val instId: String,
    private val instType: String = "SPOT",
    private val tdMode: String = "cash",
    private val marginCcy: String = "USDT",
) : ExecutionPort {

    private val log = LoggerFactory.getLogger(javaClass)
    private val isDerivative = instType == "FUTURES" || instType == "SWAP"

    private data class ContractSpec(val ctVal: BigDecimal, val lotSz: BigDecimal, val minSz: BigDecimal)

    @Volatile
    private var cachedSpec: ContractSpec? = null

    override suspend fun place(order: OrderRequest): OrderResult {
        order.leverage?.let { ensureLeverage(it) }
        val clOrdId = toClOrdId(order.clientOid)
        val sz = toExchangeSize(order.quantity, allowRoundUp = order.reduceOnly)
        if (sz.signum() <= 0) {
            // Not an error condition: the account is simply too small to buy one contract at the
            // configured risk fraction. Throwing here produced a stack trace on every signal and
            // left ordersRejected reading 0, hiding how often the bot actually wanted to trade.
            // Report it as a rejection so the engine can count it and carry on.
            log.warn(
                "Order for {} rejected before sending: quantity {} is below one contract " +
                    "(ctVal={}, minSz={}). Free margin or bot.risk-fraction-per-trade is too small.",
                instId, order.quantity.toPlainString(),
                contractSpec().ctVal.toPlainString(), contractSpec().minSz.toPlainString(),
            )
            return OrderResult(
                clientOid = order.clientOid,
                exchangeOrderId = null,
                symbol = order.symbol,
                side = order.side,
                filledQuantity = BigDecimal.ZERO,
                avgPrice = BigDecimal.ZERO,
                status = OrderStatus.REJECTED,
                timestamp = Instant.now(),
            )
        }

        val body = client.newBody().apply {
            put("instId", instId)
            put("tdMode", tdMode)
            put("clOrdId", clOrdId)
            put("side", if (order.side == Side.BUY) "buy" else "sell")
            put("ordType", if (order.type == OrderType.MARKET) "market" else "limit")
            put("sz", sz.toPlainString())
            if (isDerivative) {
                put("posSide", "net")
            } else {
                put("tgtCcy", "base_ccy") // interpret sz as base-asset quantity for both buy and sell (spot only)
            }
            if (order.type == OrderType.LIMIT) order.price?.let { put("px", it.toPlainString()) }
            // reduceOnly is only valid for margin/futures/swap tdModes, not spot "cash"
            if (order.reduceOnly && tdMode != "cash") put("reduceOnly", true)
        }

        val placeResp = client.post("/api/v5/trade/order", body)
        val placed = placeResp["data"].first()
        if (placed["sCode"].asText() != "0") {
            throw OkxApiException("Order rejected: ${placed["sMsg"].asText()} (sCode=${placed["sCode"].asText()})")
        }
        val ordId = placed["ordId"].asText()

        repeat(5) { attempt ->
            val details = client.get("/api/v5/trade/order", mapOf("instId" to instId, "clOrdId" to clOrdId))
            val d = details["data"]?.firstOrNull()
            when (d?.get("state")?.asText()) {
                "filled", "partially_filled" -> return toOrderResult(order, ordId, d)
                "canceled" -> return OrderResult(
                    clientOid = order.clientOid,
                    exchangeOrderId = ordId,
                    symbol = order.symbol,
                    side = order.side,
                    filledQuantity = BigDecimal.ZERO,
                    avgPrice = BigDecimal.ZERO,
                    status = OrderStatus.REJECTED,
                    timestamp = Instant.now(),
                )
                else -> delay(200L * (attempt + 1))
            }
        }
        log.warn("Order {} not confirmed filled after retries; reporting NEW", ordId)
        return OrderResult(
            clientOid = order.clientOid,
            exchangeOrderId = ordId,
            symbol = order.symbol,
            side = order.side,
            filledQuantity = BigDecimal.ZERO,
            avgPrice = BigDecimal.ZERO,
            status = OrderStatus.NEW,
            timestamp = Instant.now(),
        )
    }

    /**
     * Explicitly sets leverage on OKX before an order that requests it (e.g. a
     * pyramiding scale-in) — leverage is a per-instrument/margin-mode account
     * setting, not an order field, and it applies to the *whole* current position,
     * not just the new fill. Logged clearly (WARN) every time it actually changes
     * something real about the account's risk, and skipped if already correct.
     */
    private suspend fun ensureLeverage(target: BigDecimal) {
        if (!isDerivative) return
        val current = fetchCurrentLeverage()
        if (current != null && current.compareTo(target) == 0) return
        log.warn(
            "Setting leverage for {} (mgnMode={}): {} -> {}x",
            instId, tdMode, current?.let { "${it}x" } ?: "unknown", target,
        )
        val body = client.newBody().apply {
            put("instId", instId)
            put("lever", target.toPlainString())
            put("mgnMode", tdMode)
        }
        client.post("/api/v5/account/set-leverage", body)
    }

    private suspend fun fetchCurrentLeverage(): BigDecimal? {
        val resp = client.get("/api/v5/account/leverage-info", mapOf("instId" to instId, "mgnMode" to tdMode))
        return resp["data"]?.firstOrNull()?.get("lever")?.asText()?.toBigDecimalOrNull()
    }

    /**
     * Parks a reduce-only stop-market order at OKX via the algo-order endpoint, so the level is
     * honoured by the exchange whether or not this process is alive.
     *
     * `slOrdPx = -1` means "fill at market when triggered" — a limit stop can be skipped straight
     * through in a fast move, which is precisely when it needs to fill. Spot has no algo orders or
     * reduce-only, so this is a no-op there rather than a misleading success.
     *
     * Size uses the reduce-only rounding path ([toExchangeSize] with `allowRoundUp`), so a small
     * remainder still produces a placeable stop instead of a zero-size rejection.
     */
    override suspend fun placeStopLoss(symbol: Symbol, triggerPrice: BigDecimal, quantity: BigDecimal): String? {
        if (!isDerivative) {
            log.warn("placeStopLoss ignored for {}: exchange-side stops need a derivative instrument, not {}", instId, instType)
            return null
        }
        val sz = toExchangeSize(quantity, allowRoundUp = true)
        if (sz.signum() <= 0) {
            log.warn("placeStopLoss for {} skipped: quantity {} has no placeable exchange size", instId, quantity)
            return null
        }
        // Closing side is the opposite of the position's own direction.
        val position = fetchDerivativePositions().firstOrNull()
        if (position == null || position.side == PositionSide.FLAT) {
            log.warn("placeStopLoss for {} skipped: no open position to protect", instId)
            return null
        }
        val body = client.newBody().apply {
            put("instId", instId)
            put("tdMode", tdMode)
            put("side", if (position.side == PositionSide.LONG) "sell" else "buy")
            put("posSide", "net")
            put("ordType", "conditional")
            put("sz", sz.toPlainString())
            put("slTriggerPx", triggerPrice.toPlainString())
            put("slOrdPx", "-1")
            put("reduceOnly", true)
        }
        val resp = client.post("/api/v5/trade/order-algo", body)
        val placed = resp["data"]?.firstOrNull()
        val sCode = placed?.get("sCode")?.asText()
        if (sCode != "0") {
            log.error(
                "Exchange-side stop REJECTED for {} at {}: {} (sCode={}) — the remainder is UNPROTECTED",
                instId, triggerPrice, placed?.get("sMsg")?.asText(), sCode,
            )
            return null
        }
        val algoId = placed["algoId"].asText()
        log.warn("Exchange-side stop placed for {}: {} contracts trigger {} (algoId={})", instId, sz.toPlainString(), triggerPrice, algoId)
        return algoId
    }

    override suspend fun cancelStopLoss(symbol: Symbol, stopId: String) {
        if (!isDerivative) return
        val body = client.newArray().apply {
            addObject().apply {
                put("instId", instId)
                put("algoId", stopId)
            }
        }
        try {
            client.post("/api/v5/trade/cancel-algos", body)
            log.info("Cancelled exchange-side stop {} for {}", stopId, instId)
        } catch (e: OkxApiException) {
            // Already triggered or already gone is the normal case here, not a failure worth
            // propagating — the contract is that cancelling a dead stop is a no-op.
            log.info("Exchange-side stop {} for {} was already gone: {}", stopId, instId, e.message)
        }
    }

    override suspend fun cancel(clientOid: String, symbol: Symbol) {
        val body = client.newBody().apply {
            put("instId", instId)
            put("clOrdId", toClOrdId(clientOid))
        }
        client.post("/api/v5/trade/cancel-order", body)
    }

    override suspend fun fetchPositions(): List<Position> =
        if (isDerivative) fetchDerivativePositions() else fetchSpotPositions()

    /** Futures/SWAP have a real position object with a tracked entry price — no approximation needed. */
    private suspend fun fetchDerivativePositions(): List<Position> {
        val resp = client.get("/api/v5/account/positions", mapOf("instId" to instId))
        val d = resp["data"]?.firstOrNull() ?: return emptyList()
        val contracts = d["pos"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO
        val side = when {
            contracts.signum() > 0 -> PositionSide.LONG
            contracts.signum() < 0 -> PositionSide.SHORT
            else -> return emptyList()
        }
        return listOf(
            Position(
                symbol = symbol,
                side = side,
                quantity = toBaseQty(contracts.abs()),
                entryPrice = d["avgPx"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
                markPrice = d["markPx"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
                leverage = d["lever"].asText().toBigDecimalOrNull() ?: BigDecimal.ONE,
            )
        )
    }

    /** Spot has no native "position" object — a non-zero base-asset balance stands in for one. */
    private suspend fun fetchSpotPositions(): List<Position> {
        val balance = client.get("/api/v5/account/balance")
        val details = balance["data"]?.firstOrNull()?.get("details") ?: return emptyList()

        val base = OkxSymbols.baseCcy(symbol)
        val bal = details.firstOrNull { it["ccy"].asText() == base } ?: return emptyList()
        val qty = (bal["availBal"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO) +
            (bal["frozenBal"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO)
        if (qty.signum() <= 0) return emptyList()
        val mark = fetchMarkPrice()
        // No cost-basis endpoint for spot balances: entryPrice is approximated with the
        // current mark price, so unrealizedPnl reads as ~0 rather than a tracked figure.
        return listOf(Position(symbol, PositionSide.LONG, qty, entryPrice = mark, markPrice = mark))
    }

    override suspend fun fetchAccount(): AccountState {
        val balance = client.get("/api/v5/account/balance")
        val data = balance["data"]?.firstOrNull()
        val equity = data?.get("totalEq")?.asText()?.toBigDecimalOrNull() ?: BigDecimal.ZERO
        val details = data?.get("details")
        val available = details?.firstOrNull { it["ccy"].asText() == marginCcy }
            ?.get("availBal")?.asText()?.toBigDecimalOrNull() ?: BigDecimal.ZERO

        return AccountState(equity = equity, availableBalance = available, positions = fetchPositions())
    }

    private suspend fun fetchMarkPrice(): BigDecimal {
        val ticker = client.get("/api/v5/market/ticker", mapOf("instId" to instId))
        return ticker["data"]?.firstOrNull()?.get("last")?.asText()?.toBigDecimalOrNull() ?: BigDecimal.ZERO
    }

    private suspend fun contractSpec(): ContractSpec {
        cachedSpec?.let { return it }
        val resp = client.get("/api/v5/public/instruments", mapOf("instType" to instType, "instId" to instId))
        val d = resp["data"]?.firstOrNull()
            ?: throw OkxApiException("Instrument $instId not found for instType=$instType")
        val loaded = ContractSpec(
            ctVal = d["ctVal"].asText().toBigDecimalOrNull() ?: BigDecimal.ONE,
            lotSz = d["lotSz"].asText().toBigDecimalOrNull() ?: BigDecimal.ONE,
            minSz = d["minSz"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO,
        )
        cachedSpec = loaded
        return loaded
    }

    /**
     * Base-asset quantity -> exchange order size: contracts (floored to lotSz) for derivatives,
     * unchanged for spot.
     *
     * [allowRoundUp] is for reduce-only orders, where flooring is the wrong failure mode. A partial
     * take-profit on a small position can floor below `minSz`, and returning zero there makes
     * [place] throw — turning "take a third off" into "the exit path crashes". A reduce-only order
     * can only ever shrink exposure, and the exchange clamps it to the actual position size, so
     * rounding *up* to the minimum is safe: worst case it closes slightly more than asked.
     */
    private suspend fun toExchangeSize(baseQty: BigDecimal, allowRoundUp: Boolean = false): BigDecimal {
        if (!isDerivative) return baseQty
        val s = contractSpec()
        val contracts = (baseQty / s.ctVal).divideToIntegralValue(s.lotSz) * s.lotSz
        if (contracts >= s.minSz) return contracts
        if (!allowRoundUp) return BigDecimal.ZERO
        log.info(
            "Reduce-only size {} contracts for {} is below minSz {} — rounding up to the minimum",
            contracts.toPlainString(), instId, s.minSz.toPlainString(),
        )
        return s.minSz
    }

    /** Exchange order size -> base-asset quantity, the inverse of [toExchangeSize]. */
    private suspend fun toBaseQty(exchangeSize: BigDecimal): BigDecimal =
        if (isDerivative) exchangeSize * contractSpec().ctVal else exchangeSize

    private suspend fun toOrderResult(order: OrderRequest, ordId: String, d: com.fasterxml.jackson.databind.JsonNode): OrderResult {
        val filledExchangeSize = d["accFillSz"].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO
        return OrderResult(
            clientOid = order.clientOid,
            exchangeOrderId = ordId,
            symbol = order.symbol,
            side = order.side,
            filledQuantity = toBaseQty(filledExchangeSize),
            avgPrice = d["avgPx"].asText().ifBlank { "0" }.toBigDecimalOrNull() ?: BigDecimal.ZERO,
            status = if (d["state"].asText() == "filled") OrderStatus.FILLED else OrderStatus.PARTIALLY_FILLED,
            timestamp = Instant.now(),
        )
    }

    // OKX clOrdId allows only alphanumerics, max 32 chars — UUIDs are 36 with hyphens.
    private fun toClOrdId(clientOid: String) = clientOid.replace("-", "").take(32)
}

private fun String.toBigDecimalOrNull(): BigDecimal? = try {
    if (isBlank()) null else BigDecimal(this)
} catch (e: NumberFormatException) {
    null
}
