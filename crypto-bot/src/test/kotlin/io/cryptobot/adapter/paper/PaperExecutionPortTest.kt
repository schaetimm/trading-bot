package io.cryptobot.adapter.paper

import io.cryptobot.core.domain.OrderRequest
import io.cryptobot.core.domain.PositionSide
import io.cryptobot.core.domain.Side
import io.cryptobot.core.domain.Symbol
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

/**
 * Covers the two behaviours the golden-pocket take-profit depends on: a reduce-only order that
 * closes *part* of a position, and an exchange-side stop that fires on the remainder. Demo mode is
 * where both get exercised before they ever run on real money, so the simulation has to be honest
 * about them.
 */
class PaperExecutionPortTest {

    private val symbol = Symbol("BTCUSDC")

    private fun order(side: Side, quantity: String, reduceOnly: Boolean = false, leverage: String? = null) =
        OrderRequest(
            clientOid = "oid-${side}-$quantity-$reduceOnly",
            symbol = symbol,
            side = side,
            quantity = BigDecimal(quantity),
            reduceOnly = reduceOnly,
            leverage = leverage?.let { BigDecimal(it) },
        )

    @Test
    fun `a partial reduce-only order leaves the remainder and keeps the cost basis`() = runTest {
        val market = PaperMarket(BigDecimal("100"))
        val port = PaperExecutionPort(market, BigDecimal("10000"))
        port.place(order(Side.BUY, "10", leverage = "3"))

        market.price = BigDecimal("120")
        port.place(order(Side.SELL, "3.5", reduceOnly = true))

        val position = port.fetchPositions().single()
        assertEquals(PositionSide.LONG, position.side)
        assertEquals(0, BigDecimal("6.5").compareTo(position.quantity), "quantity was ${position.quantity}")
        // Reducing without crossing zero must not re-mark the entry — the remainder is still the
        // original trade, and a moved cost basis would silently rewrite its P&L.
        assertEquals(0, BigDecimal("100").compareTo(position.entryPrice), "entry was ${position.entryPrice}")
    }

    @Test
    fun `a partial reduce realizes profit on the closed portion only`() = runTest {
        val market = PaperMarket(BigDecimal("100"))
        val port = PaperExecutionPort(market, BigDecimal("10000"))
        port.place(order(Side.BUY, "10", leverage = "3"))

        market.price = BigDecimal("120")
        port.place(order(Side.SELL, "3.5", reduceOnly = true))

        // 3.5 units closed at +20 each = +70 realized; the remaining 6.5 stays unrealized.
        val account = port.fetchAccount()
        val realized = account.equity - account.positions.single().unrealizedPnl
        assertEquals(0, BigDecimal("10070").compareTo(realized), "realized equity was $realized")
    }

    @Test
    fun `a resting stop fires once price crosses it and closes the position`() = runTest {
        val market = PaperMarket(BigDecimal("100"))
        val port = PaperExecutionPort(market, BigDecimal("10000"))
        port.place(order(Side.BUY, "10", leverage = "3"))

        val stopId = port.placeStopLoss(symbol, BigDecimal("100.5"), BigDecimal("10"))
        assertNotNull(stopId)

        market.price = BigDecimal("100.4")
        assertTrue(port.fetchPositions().isEmpty(), "stop should have closed the position")
    }

    @Test
    fun `a resting stop does not fire while price stays above it`() = runTest {
        val market = PaperMarket(BigDecimal("100"))
        val port = PaperExecutionPort(market, BigDecimal("10000"))
        port.place(order(Side.BUY, "10", leverage = "3"))
        port.placeStopLoss(symbol, BigDecimal("100.5"), BigDecimal("10"))

        market.price = BigDecimal("100.6")
        assertEquals(1, port.fetchPositions().size)
    }

    @Test
    fun `a cancelled stop no longer fires`() = runTest {
        val market = PaperMarket(BigDecimal("100"))
        val port = PaperExecutionPort(market, BigDecimal("10000"))
        port.place(order(Side.BUY, "10", leverage = "3"))
        val stopId = port.placeStopLoss(symbol, BigDecimal("100.5"), BigDecimal("10"))!!

        port.cancelStopLoss(symbol, stopId)
        market.price = BigDecimal("100.4")
        assertEquals(1, port.fetchPositions().size, "cancelled stop must not close the position")
    }

    /** A stop for less than the whole position leaves the rest open, as a partial protection would. */
    @Test
    fun `a stop sized below the position reduces it rather than closing it`() = runTest {
        val market = PaperMarket(BigDecimal("100"))
        val port = PaperExecutionPort(market, BigDecimal("10000"))
        port.place(order(Side.BUY, "10", leverage = "3"))
        port.placeStopLoss(symbol, BigDecimal("100.5"), BigDecimal("4"))

        market.price = BigDecimal("100.4")
        val position = port.fetchPositions().single()
        assertEquals(0, BigDecimal("6").compareTo(position.quantity), "quantity was ${position.quantity}")
    }
}
