package io.cryptobot.core.risk

import io.cryptobot.core.domain.AccountState
import io.cryptobot.core.domain.OrderRequest
import io.cryptobot.core.domain.Position
import io.cryptobot.core.domain.PositionSide
import io.cryptobot.core.domain.Side
import io.cryptobot.core.domain.Symbol
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit

class RiskManagerTest {

    private val btc = Symbol("BTCUSDC")
    private val eth = Symbol("ETHUSDC")
    private val price = BigDecimal("100")

    private fun manager(
        killSwitch: KillSwitch = KillSwitch(),
        maxPositionValue: String = "5000",
        maxOpenPositions: Int = 1,
        maxDailyLossPct: String = "0.05",
        maxDailyProfitPct: String = "0",
        clock: Clock = Clock.systemUTC(),
    ) = RiskManager(
        limits = RiskLimits(
            maxPositionValue = BigDecimal(maxPositionValue),
            maxOpenPositions = maxOpenPositions,
            maxDailyLossPct = BigDecimal(maxDailyLossPct),
            maxDailyProfitPct = BigDecimal(maxDailyProfitPct),
        ),
        killSwitch = killSwitch,
        clock = clock,
    )

    /** A clock whose day can be advanced, so the midnight rollover is testable in milliseconds. */
    private class MovableClock(private var instant: Instant) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId?): Clock = this
        override fun instant(): Instant = instant
        fun advanceDays(days: Long) { instant = instant.plus(days, ChronoUnit.DAYS) }
    }

    private fun order(
        symbol: Symbol = btc,
        quantity: String = "1",
        reduceOnly: Boolean = false,
    ) = OrderRequest(
        clientOid = "oid-$symbol-$quantity-$reduceOnly",
        symbol = symbol,
        side = Side.BUY,
        quantity = BigDecimal(quantity),
        reduceOnly = reduceOnly,
    )

    private fun account(equity: String = "10000", positions: List<Position> = emptyList()) =
        AccountState(BigDecimal(equity), BigDecimal(equity), positions)

    private fun position(symbol: Symbol = btc) = Position(
        symbol = symbol,
        side = PositionSide.LONG,
        quantity = BigDecimal("1"),
        entryPrice = price,
        markPrice = price,
    )

    // --- Kill switch: stops risk being taken, never risk being shed ---

    @Test
    fun `an armed kill switch rejects an opening order`() {
        val ks = KillSwitch().apply { arm("manual stop") }
        val decision = manager(ks).evaluate(order(), account(), price)
        val rejected = assertInstanceOf(RiskDecision.Rejected::class.java, decision)
        assertTrue(rejected.reason.contains("kill switch"), "got: ${rejected.reason}")
    }

    /**
     * The case that matters: the watchdog arms the switch by itself after 30s of stale feed, and
     * blocking reduce-only orders here used to leave an open position with no way for the bot to
     * close it, take profit, or honour a stop.
     */
    @Test
    fun `an armed kill switch still allows a reduce-only order through`() {
        val ks = KillSwitch().apply { arm("market feed stale") }
        val decision = manager(ks).evaluate(order(reduceOnly = true), account(), price)
        assertInstanceOf(RiskDecision.Approved::class.java, decision)
    }

    // --- Daily loss limit: same principle ---

    @Test
    fun `breaching the daily loss limit arms the switch and rejects an opening order`() {
        val ks = KillSwitch()
        val risk = manager(ks)
        risk.evaluate(order(), account(equity = "10000"), price) // establishes start-of-day equity
        val decision = risk.evaluate(order(), account(equity = "9000"), price) // -10% vs the 5% limit

        assertInstanceOf(RiskDecision.Rejected::class.java, decision)
        assertTrue(ks.isArmed(), "kill switch should have been armed")
    }

    @Test
    fun `breaching the daily loss limit still allows a reduce-only order through`() {
        val risk = manager()
        risk.evaluate(order(), account(equity = "10000"), price)
        val decision = risk.evaluate(order(reduceOnly = true), account(equity = "9000"), price)
        assertInstanceOf(RiskDecision.Approved::class.java, decision)
    }

    // --- Exposure caps (pre-existing behaviour, pinned so the reduce-only change can't loosen it) ---

    @Test
    fun `an opening order above the notional cap is rejected`() {
        // 60 * 100 = 6000, over the 5000 cap.
        val decision = manager().evaluate(order(quantity = "60"), account(), price)
        val rejected = assertInstanceOf(RiskDecision.Rejected::class.java, decision)
        assertTrue(rejected.reason.contains("exceeds cap"), "got: ${rejected.reason}")
    }

    @Test
    fun `the notional cap does not apply to a reduce-only order`() {
        val decision = manager().evaluate(order(quantity = "60", reduceOnly = true), account(), price)
        assertInstanceOf(RiskDecision.Approved::class.java, decision)
    }

    @Test
    fun `maxOpenPositions blocks a second symbol`() {
        val decision = manager().evaluate(order(symbol = eth), account(positions = listOf(position(btc))), price)
        val rejected = assertInstanceOf(RiskDecision.Rejected::class.java, decision)
        assertTrue(rejected.reason.contains("max open positions"), "got: ${rejected.reason}")
    }

    /** Adding to a symbol already held is a scale-in, not a new position — the cap must not block it. */
    @Test
    fun `maxOpenPositions does not block a scale-in on a symbol already held`() {
        val decision = manager().evaluate(order(symbol = btc), account(positions = listOf(position(btc))), price)
        assertInstanceOf(RiskDecision.Approved::class.java, decision)
    }

    // --- Daily profit target ---

    @Test
    fun `reaching the daily profit target reports it and arms the switch`() {
        val ks = KillSwitch()
        val risk = manager(ks, maxDailyProfitPct = "0.10")
        risk.checkDay(account(equity = "100")) // baseline
        val day = risk.checkDay(account(equity = "110"))

        val hit = assertInstanceOf(DayCheck.ProfitTargetReached::class.java, day)
        assertEquals(0, BigDecimal("0.10").compareTo(hit.changePct), "changePct was ${hit.changePct}")
        assertTrue(ks.isArmed())
    }

    @Test
    fun `below the daily profit target nothing happens`() {
        val ks = KillSwitch()
        val risk = manager(ks, maxDailyProfitPct = "0.10")
        risk.checkDay(account(equity = "100"))
        assertInstanceOf(DayCheck.Continue::class.java, risk.checkDay(account(equity = "109")))
        assertFalse(ks.isArmed())
    }

    /** "0" must mean off, not "any gain stops the bot". */
    @Test
    fun `a zero profit target is disabled`() {
        val ks = KillSwitch()
        val risk = manager(ks, maxDailyProfitPct = "0")
        risk.checkDay(account(equity = "100"))
        assertInstanceOf(DayCheck.Continue::class.java, risk.checkDay(account(equity = "1000")))
        assertFalse(ks.isArmed())
    }

    /** Closing out is exactly what the target wants — reduce-only must survive it. */
    @Test
    fun `reduce-only orders still pass after the profit target is reached`() {
        val risk = manager(maxDailyProfitPct = "0.10")
        risk.checkDay(account(equity = "100"))
        risk.checkDay(account(equity = "110"))

        assertInstanceOf(
            RiskDecision.Approved::class.java,
            risk.evaluate(order(reduceOnly = true), account(equity = "110"), price),
        )
        assertInstanceOf(
            RiskDecision.Rejected::class.java,
            risk.evaluate(order(), account(equity = "110"), price),
        )
    }

    // --- Midnight rollover ---

    @Test
    fun `the day rollover re-baselines equity and releases its own kill switch`() {
        val ks = KillSwitch()
        val clock = MovableClock(Instant.parse("2026-07-26T12:00:00Z"))
        val risk = manager(ks, maxDailyProfitPct = "0.10", clock = clock)

        risk.checkDay(account(equity = "100"))
        risk.checkDay(account(equity = "110"))
        assertTrue(ks.isArmed(), "target should have armed the switch")

        clock.advanceDays(1)
        assertInstanceOf(DayCheck.Continue::class.java, risk.checkDay(account(equity = "110")))
        assertFalse(ks.isArmed(), "a new day must release a switch armed by yesterday's target")

        // 110 is the new baseline: +10% now means 121, so 119 is not yet a hit.
        assertInstanceOf(DayCheck.Continue::class.java, risk.checkDay(account(equity = "119")))
        assertInstanceOf(DayCheck.ProfitTargetReached::class.java, risk.checkDay(account(equity = "121")))
    }

    /** A stale feed or a human pressing stop must outlive midnight — only our own arming is released. */
    @Test
    fun `the day rollover leaves a manually armed kill switch alone`() {
        val ks = KillSwitch()
        val clock = MovableClock(Instant.parse("2026-07-26T12:00:00Z"))
        val risk = manager(ks, maxDailyProfitPct = "0.10", clock = clock)
        risk.checkDay(account(equity = "100"))

        ks.arm("market feed stale")
        clock.advanceDays(1)
        risk.checkDay(account(equity = "100"))

        assertTrue(ks.isArmed(), "rollover must not disarm a switch it did not arm")
    }

    /** Re-arming every tick would silently undo an operator who deliberately resumed trading. */
    @Test
    fun `a manual disarm after the target is not overridden on the next tick`() {
        val ks = KillSwitch()
        val risk = manager(ks, maxDailyProfitPct = "0.10")
        risk.checkDay(account(equity = "100"))
        risk.checkDay(account(equity = "110"))

        ks.disarm()
        risk.checkDay(account(equity = "115"))
        assertFalse(ks.isArmed(), "operator override should stand until the next rollover")
    }

    @Test
    fun `the daily loss limit still arms through the day check`() {
        val ks = KillSwitch()
        val risk = manager(ks, maxDailyLossPct = "0.05")
        risk.checkDay(account(equity = "100"))
        assertInstanceOf(DayCheck.LossLimitHit::class.java, risk.checkDay(account(equity = "94")))
        assertTrue(ks.isArmed())
    }
}
