package io.cryptobot.core.strategy

import io.cryptobot.core.domain.Candle
import io.cryptobot.core.domain.IndicatorSnapshot
import io.cryptobot.core.domain.Position
import io.cryptobot.core.domain.PositionSide
import io.cryptobot.core.domain.PriceZone
import io.cryptobot.core.domain.SessionProfile
import io.cryptobot.core.domain.Side
import io.cryptobot.core.domain.Signal
import io.cryptobot.core.domain.Symbol
import io.cryptobot.core.domain.Tick
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.Instant

class OrderFlowStrategyTest {

    private val symbol = Symbol("BTCUSDC")

    private fun tick(price: String) = Tick(symbol, BigDecimal(price), Instant.now())

    private fun tickAt(price: String, at: Instant) = Tick(symbol, BigDecimal(price), at)

    private fun indicators(
        cvd: String,
        funding: String = "0.0001",
        openInterest: String = "1000",
        vwap: String = "90",
        val_: String = "100",
        vah: String = "110",
        poc: String = "200", // far from the test price range so it doesn't force an exit on its own
        intervalVolume: String = "10",
        candle: Candle? = null,
        structuralStopLong: String? = null,
        structuralStopShort: String? = null,
        dailyEma50: String? = null,
        dailyVwap: String? = null,
        goldenPocket: PriceZone? = null,
    ) = IndicatorSnapshot(
        symbol = symbol,
        fundingRate = BigDecimal(funding),
        openInterest = BigDecimal(openInterest),
        cvd = BigDecimal(cvd),
        intervalVolume = BigDecimal(intervalVolume),
        monthlyVwap = BigDecimal(vwap),
        sessionProfile = SessionProfile(
            poc = BigDecimal(poc),
            valueAreaHigh = BigDecimal(vah),
            valueAreaLow = BigDecimal(val_),
        ),
        recentCandle = candle,
        structuralStopLong = structuralStopLong?.let { BigDecimal(it) },
        structuralStopShort = structuralStopShort?.let { BigDecimal(it) },
        dailyEma50 = dailyEma50?.let { BigDecimal(it) },
        dailyVwap = dailyVwap?.let { BigDecimal(it) },
        goldenPocket = goldenPocket,
        timestamp = Instant.now(),
    )

    private fun zone(low: String, high: String) = PriceZone(BigDecimal(low), BigDecimal(high))

    private fun position(side: PositionSide, entryPrice: String, quantity: String = "10", leverage: String = "3") = Position(
        symbol = symbol,
        side = side,
        quantity = BigDecimal(quantity),
        entryPrice = BigDecimal(entryPrice),
        markPrice = BigDecimal(entryPrice),
        leverage = BigDecimal(leverage),
    )

    @Test
    fun `holds while indicators are unknown`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        assertEquals(Signal.Hold, strategy.onTick(tick("100"), null, null))
    }

    @Test
    fun `holds while session profile hasn't been built yet`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val noProfile = indicators(cvd = "10").copy(sessionProfile = null)
        assertEquals(Signal.Hold, strategy.onTick(tick("100"), noProfile, null))
    }

    @Test
    fun `holds until the lookback window fills up`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // Only 3 of 4 required points fed in — must not fire yet regardless of values.
        assertEquals(Signal.Hold, strategy.onTick(tick("100"), indicators(cvd = "10"), null))
        assertEquals(Signal.Hold, strategy.onTick(tick("101"), indicators(cvd = "11"), null))
        assertEquals(Signal.Hold, strategy.onTick(tick("99"), indicators(cvd = "15"), null))
    }

    /**
     * older=[100,101], newer=[99,100] -> price makes a lower low (99<100) while CVD
     * makes a higher low (15>10): bullish divergence. Regime bullish (price>vwap=90),
     * price sits at VAL=100. Should enter long, at the default base leverage (3x),
     * on the tick the window first completes.
     */
    @Test
    fun `enters long on bullish CVD divergence at the value area low`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        strategy.onTick(tick("100"), indicators(cvd = "10"), null)
        strategy.onTick(tick("101"), indicators(cvd = "11"), null)
        strategy.onTick(tick("99"), indicators(cvd = "15"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20"), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `does not re-fire Enter every tick while the condition keeps holding`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        strategy.onTick(tick("100"), indicators(cvd = "10"), null)
        strategy.onTick(tick("101"), indicators(cvd = "11"), null)
        strategy.onTick(tick("99"), indicators(cvd = "15"), null)
        val first = strategy.onTick(tick("100"), indicators(cvd = "20"), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), first)

        // Same tick fed again (condition still true), still flat — must not be another Enter.
        val second = strategy.onTick(tick("100"), indicators(cvd = "20"), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), second)
    }

    @Test
    fun `extreme funding blocks a new long even with a valid divergence`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val extremeFunding = "0.01" // well above the default 0.0005 threshold
        strategy.onTick(tick("100"), indicators(cvd = "10", funding = extremeFunding), null)
        strategy.onTick(tick("101"), indicators(cvd = "11", funding = extremeFunding), null)
        strategy.onTick(tick("99"), indicators(cvd = "15", funding = extremeFunding), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20", funding = extremeFunding), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `sharply dropping open interest blocks entry (unwind, not new conviction)`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        strategy.onTick(tick("100"), indicators(cvd = "10", openInterest = "1000"), null)
        strategy.onTick(tick("101"), indicators(cvd = "11", openInterest = "1000"), null)
        strategy.onTick(tick("99"), indicators(cvd = "15", openInterest = "500"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20", openInterest = "500"), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `tiny swings below minSwingMovePct don't count as divergence`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // Same shape as the passing entry test, but the low is only 0.02% below the
        // prior low — noise, not a real swing (default minSwingMovePct is 0.1%).
        strategy.onTick(tick("100"), indicators(cvd = "10"), null)
        strategy.onTick(tick("100.05"), indicators(cvd = "11"), null)
        strategy.onTick(tick("99.98"), indicators(cvd = "15"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20"), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `fib confluence blocks entry when price isn't near a retracement level`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // Wide window (80-101): the fib levels land around 84-96, nowhere near the
        // VAL=100 the price is testing, so confluence should reject this entry.
        strategy.onTick(tick("100"), indicators(cvd = "10", val_ = "100"), null)
        strategy.onTick(tick("101"), indicators(cvd = "11", val_ = "100"), null)
        strategy.onTick(tick("80"), indicators(cvd = "15", val_ = "100"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20", val_ = "100"), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `disabling fib confluence allows the same setup to enter`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4, fibConfluence = false)
        strategy.onTick(tick("100"), indicators(cvd = "10", val_ = "100"), null)
        strategy.onTick(tick("101"), indicators(cvd = "11", val_ = "100"), null)
        strategy.onTick(tick("80"), indicators(cvd = "15", val_ = "100"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20", val_ = "100"), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `enters long on a monthly VWAP pullback even when price is nowhere near VAL`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // VAL/VAH pushed far away so only VWAP proximity can qualify the entry zone.
        strategy.onTick(tick("100"), indicators(cvd = "10", val_ = "50", vah = "200", vwap = "99.95"), null)
        strategy.onTick(tick("101"), indicators(cvd = "11", val_ = "50", vah = "200", vwap = "99.95"), null)
        strategy.onTick(tick("99"), indicators(cvd = "15", val_ = "50", vah = "200", vwap = "99.95"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20", val_ = "50", vah = "200", vwap = "99.95"), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    /**
     * Same setup as the plain VAL entry, but the latest completed candle is also a
     * bullish pin bar (long lower wick, small body near the top) — a chart-pattern
     * confirmed "strong low". Should open at max leverage (10x) instead of base (3x).
     */
    @Test
    fun `a bullish pin bar upgrades a qualifying long entry to max leverage`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val pinBar = Candle(open = BigDecimal("100"), high = BigDecimal("100.5"), low = BigDecimal("95"), close = BigDecimal("100.3"))
        strategy.onTick(tick("100"), indicators(cvd = "10"), null)
        strategy.onTick(tick("101"), indicators(cvd = "11"), null)
        strategy.onTick(tick("99"), indicators(cvd = "15"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20", candle = pinBar), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("10")), signal)
    }

    @Test
    fun `a small-wick candle does not qualify as a pin bar and stays at base leverage`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // Ordinary candle: no dominant wick either side.
        val plain = Candle(open = BigDecimal("100"), high = BigDecimal("100.6"), low = BigDecimal("99.7"), close = BigDecimal("100.3"))
        strategy.onTick(tick("100"), indicators(cvd = "10"), null)
        strategy.onTick(tick("101"), indicators(cvd = "11"), null)
        strategy.onTick(tick("99"), indicators(cvd = "15"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20", candle = plain), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    /**
     * Flat price, bearish regime (vwap far above price), VAL/VAH far away — none of
     * the mean-reversion conditions can fire. A sudden 10x volume spike with a
     * buy-heavy CVD jump should still trigger a momentum long on its own, at base leverage.
     */
    @Test
    fun `volume surge with bullish CVD delta triggers a momentum long`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10"), null)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10"), null)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "30", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "100"), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `volume surge without a clear CVD skew does not trigger a momentum entry`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10"), null)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10"), null)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10"), null)
        // Volume spikes but CVD doesn't move at all — no clear direction, no entry.
        val signal = strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "100"), null)
        assertEquals(Signal.Hold, signal)
    }

    @Test
    fun `a CVD jump without an accompanying volume surge does not trigger a momentum entry`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10"), null)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10"), null)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10"), null)
        // 12 vs. baseline 10 is nowhere near the default 2.5x multiplier.
        val signal = strategy.onTick(tick("100"), indicators(cvd = "30", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "12"), null)
        assertEquals(Signal.Hold, signal)
    }

    @Test
    fun `extreme funding also blocks a volume-surge momentum entry`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val extreme = "0.01"
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10", funding = extreme), null)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10", funding = extreme), null)
        strategy.onTick(tick("100"), indicators(cvd = "10", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "10", funding = extreme), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "30", vwap = "500", val_ = "1", vah = "2", poc = "1000", intervalVolume = "100", funding = extreme), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    /**
     * Already long from 57, price now testing VAL=100 again (same divergence window
     * as the plain entry test) — in profit by far more than the 1% threshold. Should
     * scale in (not open a fresh Enter) at the first step-up leverage (3 base + 3 = 6x).
     */
    @Test
    fun `scales into a profitable long when price pulls back to a fib level of its own up-leg`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // Entry 100 at 3x. Price runs to 120, so the move's fib grid is 120 - 20*ratio:
        // 115.28 / 112.36 / 110 / 107.64 / 104.28. The pullback to 110 lands exactly on the 0.5
        // level, and (110-100)/100 * 3x = +30% on margin, meeting the threshold.
        val existingLong = position(PositionSide.LONG, entryPrice = "100")
        strategy.onTick(tick("118"), indicators(cvd = "10", poc = "500"), existingLong)
        strategy.onTick(tick("120"), indicators(cvd = "11", poc = "500"), existingLong)
        strategy.onTick(tick("115"), indicators(cvd = "12", poc = "500"), existingLong)
        val signal = strategy.onTick(tick("110"), indicators(cvd = "13", poc = "500"), existingLong)
        assertEquals(Signal.ScaleIn(symbol, Side.BUY, BigDecimal("6")), signal)
    }

    /** The other half of "a retest is a level, not a percentage": the daily VWAP counts too. */
    @Test
    fun `scales into a profitable long when price retests the daily VWAP`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "100")
        // Fib grid of 100->120 is 115.28/112.36/110/107.64/104.28 — 112 is on none of them
        // (112.36 is 0.32% away, outside the 0.15% band), so only the VWAP can be the trigger.
        val ind = { cvd: String -> indicators(cvd = cvd, poc = "500", dailyVwap = "112") }
        strategy.onTick(tick("118"), ind("10"), existingLong)
        strategy.onTick(tick("120"), ind("11"), existingLong)
        strategy.onTick(tick("116"), ind("12"), existingLong)
        val signal = strategy.onTick(tick("112"), ind("13"), existingLong)
        assertEquals(Signal.ScaleIn(symbol, Side.BUY, BigDecimal("6")), signal)
    }

    /**
     * The whole point of measuring profit on margin: the same 5% price move is below the 30%
     * threshold at 3x and above it at 10x. These two tests differ only in the position's leverage.
     */
    @Test
    fun `a 5 percent move at 3x is not enough profit on margin to scale in`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "100", leverage = "3")
        val ind = { cvd: String -> indicators(cvd = cvd, poc = "500", dailyVwap = "105") }
        strategy.onTick(tick("108"), ind("10"), existingLong)
        strategy.onTick(tick("110"), ind("11"), existingLong)
        strategy.onTick(tick("107"), ind("12"), existingLong)
        // 105 is both the 0.5 fib of 100->110 and the daily VWAP, so the retest is satisfied —
        // only (105-100)/100 * 3x = +15% on margin holds it back.
        val signal = strategy.onTick(tick("105"), ind("13"), existingLong)
        assertNotEquals(Signal.ScaleIn(symbol, Side.BUY, BigDecimal("6")), signal)
    }

    @Test
    fun `the same 5 percent move at 10x is enough profit on margin to scale in`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "100", leverage = "10")
        val ind = { cvd: String -> indicators(cvd = cvd, poc = "500", dailyVwap = "105") }
        strategy.onTick(tick("108"), ind("10"), existingLong)
        strategy.onTick(tick("110"), ind("11"), existingLong)
        strategy.onTick(tick("107"), ind("12"), existingLong)
        // (105-100)/100 * 10x = +50% on margin.
        val signal = strategy.onTick(tick("105"), ind("13"), existingLong)
        assertEquals(Signal.ScaleIn(symbol, Side.BUY, BigDecimal("6")), signal)
    }

    @Test
    fun `does not scale in once the 4H structural stop has broken`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "100")
        // structuralStopLong 115 sits ABOVE the 110 pullback — the higher-low structure is gone,
        // so the move that justified the position is over and adding leverage into it is refused.
        val ind = { cvd: String -> indicators(cvd = cvd, poc = "500", structuralStopLong = "115") }
        strategy.onTick(tick("118"), ind("10"), existingLong)
        strategy.onTick(tick("120"), ind("11"), existingLong)
        strategy.onTick(tick("116"), ind("12"), existingLong)
        val signal = strategy.onTick(tick("110"), ind("13"), existingLong)
        assertNotEquals(Signal.ScaleIn(symbol, Side.BUY, BigDecimal("6")), signal)
    }

    @Test
    fun `scaleInLeverage overrides the stepped ramp and is clamped to maxLeverage`() {
        val strategy = OrderFlowStrategy(
            symbol,
            lookback = 4,
            scaleInLeverage = BigDecimal("25"), // absurd on purpose — maxLeverage must still win
            maxLeverage = BigDecimal("10"),
        )
        val existingLong = position(PositionSide.LONG, entryPrice = "100")
        strategy.onTick(tick("118"), indicators(cvd = "10", poc = "500"), existingLong)
        strategy.onTick(tick("120"), indicators(cvd = "11", poc = "500"), existingLong)
        strategy.onTick(tick("115"), indicators(cvd = "12", poc = "500"), existingLong)
        val signal = strategy.onTick(tick("110"), indicators(cvd = "13", poc = "500"), existingLong)
        assertEquals(Signal.ScaleIn(symbol, Side.BUY, BigDecimal("10")), signal)
    }

    @Test
    fun `does not scale in when the existing position isn't profitable enough yet`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // Entry at 99.5 — current price 100 is only ~0.5% above, below the 1% profit threshold.
        val existingLong = position(PositionSide.LONG, entryPrice = "99.5")
        strategy.onTick(tick("100"), indicators(cvd = "10"), existingLong)
        strategy.onTick(tick("101"), indicators(cvd = "11"), existingLong)
        strategy.onTick(tick("99"), indicators(cvd = "15"), existingLong)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20"), existingLong)
        assertNotEquals(Signal.ScaleIn(symbol, Side.BUY, BigDecimal("6")), signal)
    }

    @Test
    fun `does not scale in when maxScaleSteps is zero`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4, maxScaleSteps = 0)
        val existingLong = position(PositionSide.LONG, entryPrice = "57")
        strategy.onTick(tick("100"), indicators(cvd = "10"), existingLong)
        strategy.onTick(tick("101"), indicators(cvd = "11"), existingLong)
        strategy.onTick(tick("99"), indicators(cvd = "15"), existingLong)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20"), existingLong)
        assertNotEquals(Signal.ScaleIn(symbol, Side.BUY, BigDecimal("6")), signal)
    }

    @Test
    fun `never fires a fresh Enter while already holding a position`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4, maxScaleSteps = 0)
        // maxScaleSteps=0 isolates this from the scale-in path too — with a position
        // held and no scaling allowed, a qualifying setup must not re-Enter.
        val existingLong = position(PositionSide.LONG, entryPrice = "57")
        strategy.onTick(tick("100"), indicators(cvd = "10"), existingLong)
        strategy.onTick(tick("101"), indicators(cvd = "11"), existingLong)
        strategy.onTick(tick("99"), indicators(cvd = "15"), existingLong)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20"), existingLong)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `exits a long near the point of control`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "140")
        // Flat, boring window (no divergence, no regime edge) except price sitting on POC.
        strategy.onTick(tick("150"), indicators(cvd = "10", poc = "150"), existingLong)
        strategy.onTick(tick("150"), indicators(cvd = "10", poc = "150"), existingLong)
        strategy.onTick(tick("150"), indicators(cvd = "10", poc = "150"), existingLong)
        val signal = strategy.onTick(tick("150"), indicators(cvd = "10", poc = "150"), existingLong)
        assertEquals(Signal.Exit(symbol), signal)
    }

    @Test
    fun `nothing to exit while flat, even at the POC with a live divergence`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        strategy.onTick(tick("100"), indicators(cvd = "10", poc = "100"), null)
        strategy.onTick(tick("101"), indicators(cvd = "11", poc = "100"), null)
        strategy.onTick(tick("99"), indicators(cvd = "15", poc = "100"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20", poc = "100"), null)
        // Would be Exit if a position were open — this is the fresh-entry tick instead (flat).
        assertNotEquals(Signal.Exit(symbol), signal)
    }

    /**
     * Long position, bearish divergence forms (older=[100,101] high 101, newer=[150,151]
     * high 151 with falling CVD) — a reversal *against* the long. Must exit, even though
     * price (151) is nowhere near the POC (200).
     */
    @Test
    fun `a divergence against a long position exits it`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "90")
        strategy.onTick(tick("100"), indicators(cvd = "20", poc = "500"), existingLong)
        strategy.onTick(tick("101"), indicators(cvd = "19", poc = "500"), existingLong)
        strategy.onTick(tick("150"), indicators(cvd = "18", poc = "500"), existingLong)
        val signal = strategy.onTick(tick("151"), indicators(cvd = "17", poc = "500"), existingLong)
        assertEquals(Signal.Exit(symbol), signal)
    }

    /**
     * Same shape as the bullish "enters long" divergence (a reversal *for* an
     * eventual long, i.e. bullish), but this time a SHORT is already open. A
     * divergence that confirms the short's own direction (bearish) must not
     * close it — only a bullish (against-short) divergence should.
     */
    @Test
    fun `a divergence confirming a short's own direction does not exit it`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingShort = position(PositionSide.SHORT, entryPrice = "110")
        // older=[100,101], newer=[99,100] with rising cvd -> bullishDivergence (against the short: fine, would exit).
        // Flip it: use a bearish-divergence shape instead (older high < newer high, cvd falling) which *confirms* a short.
        strategy.onTick(tick("100"), indicators(cvd = "20", poc = "500"), existingShort)
        strategy.onTick(tick("101"), indicators(cvd = "19", poc = "500"), existingShort)
        strategy.onTick(tick("150"), indicators(cvd = "18", poc = "500"), existingShort)
        val signal = strategy.onTick(tick("151"), indicators(cvd = "17", poc = "500"), existingShort)
        assertNotEquals(Signal.Exit(symbol), signal)
    }

    @Test
    fun `breaking below the 4H structural stop exits a long even without a divergence or POC hit`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "90")
        // Flat, boring window (no divergence at all) — only the structural stop should matter.
        strategy.onTick(tick("95"), indicators(cvd = "10", poc = "500", structuralStopLong = "94"), existingLong)
        strategy.onTick(tick("95"), indicators(cvd = "10", poc = "500", structuralStopLong = "94"), existingLong)
        strategy.onTick(tick("95"), indicators(cvd = "10", poc = "500", structuralStopLong = "94"), existingLong)
        val signal = strategy.onTick(tick("93"), indicators(cvd = "10", poc = "500", structuralStopLong = "94"), existingLong)
        assertEquals(Signal.Exit(symbol), signal)
    }

    @Test
    fun `staying above the 4H structural stop does not exit a long`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "90")
        strategy.onTick(tick("95"), indicators(cvd = "10", poc = "500", structuralStopLong = "94"), existingLong)
        strategy.onTick(tick("95"), indicators(cvd = "10", poc = "500", structuralStopLong = "94"), existingLong)
        strategy.onTick(tick("95"), indicators(cvd = "10", poc = "500", structuralStopLong = "94"), existingLong)
        val signal = strategy.onTick(tick("94.5"), indicators(cvd = "10", poc = "500", structuralStopLong = "94"), existingLong)
        assertNotEquals(Signal.Exit(symbol), signal)
    }

    // --- Anti-churn ---

    @Test
    fun `a value area narrower than the minimum blocks a mean-reversion entry`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // Same bullish-divergence setup as the passing entry test, but VAH-VAL is only 0.3 wide
        // (~0.3% of price) — below the default 0.5% floor, so the entry zone would collide with POC.
        strategy.onTick(tick("100"), indicators(cvd = "10", val_ = "100", vah = "100.3"), null)
        strategy.onTick(tick("101"), indicators(cvd = "11", val_ = "100", vah = "100.3"), null)
        strategy.onTick(tick("99"), indicators(cvd = "15", val_ = "100", vah = "100.3"), null)
        val signal = strategy.onTick(tick("100"), indicators(cvd = "20", val_ = "100", vah = "100.3"), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `a soft POC exit is suppressed during the minimum hold time`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4, minHoldTime = java.time.Duration.ofMinutes(10))
        val t0 = Instant.parse("2026-07-21T00:00:00Z")
        // Enter long via the strategy so lastEntryAt is set to t0. POC=100 so the exit target sits
        // right at the entry — exactly the churn scenario. Value area 100-110 is wide enough to enter.
        strategy.onTick(tickAt("100", t0), indicators(cvd = "10", poc = "100"), null)
        strategy.onTick(tickAt("101", t0), indicators(cvd = "11", poc = "100"), null)
        strategy.onTick(tickAt("99", t0), indicators(cvd = "15", poc = "100"), null)
        val entry = strategy.onTick(tickAt("100", t0), indicators(cvd = "20", poc = "100"), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), entry)

        // 5 seconds later, holding the long, price sits on POC — must NOT exit yet (min hold not met).
        val existingLong = position(PositionSide.LONG, entryPrice = "100")
        val soon = strategy.onTick(tickAt("100", t0.plusSeconds(5)), indicators(cvd = "20", poc = "100"), existingLong)
        assertNotEquals(Signal.Exit(symbol), soon)

        // 11 minutes later, same POC condition — now the soft exit is allowed.
        val later = strategy.onTick(tickAt("100", t0.plusSeconds(11 * 60)), indicators(cvd = "20", poc = "100"), existingLong)
        assertEquals(Signal.Exit(symbol), later)
    }

    @Test
    fun `the hard structural stop fires immediately, ignoring the minimum hold time`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4, minHoldTime = java.time.Duration.ofMinutes(10))
        val t0 = Instant.parse("2026-07-21T00:00:00Z")
        strategy.onTick(tickAt("100", t0), indicators(cvd = "10", poc = "500", structuralStopLong = "98"), null)
        strategy.onTick(tickAt("101", t0), indicators(cvd = "11", poc = "500", structuralStopLong = "98"), null)
        strategy.onTick(tickAt("99", t0), indicators(cvd = "15", poc = "500", structuralStopLong = "98"), null)
        val entry = strategy.onTick(tickAt("100", t0), indicators(cvd = "20", poc = "500", structuralStopLong = "98"), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), entry)

        // 5 seconds later price breaks below the 4H structural stop (98) — a risk stop, exits at once.
        val existingLong = position(PositionSide.LONG, entryPrice = "100")
        val signal = strategy.onTick(tickAt("97", t0.plusSeconds(5)), indicators(cvd = "20", poc = "500", structuralStopLong = "98"), existingLong)
        assertEquals(Signal.Exit(symbol), signal)
    }

    // --- Value-area breakout / acceptance ---

    /**
     * Price accepts above the VAH (110): the last closed 5m candle closed at 110.5 (above VAH),
     * price still holds at 110.5, within 0.5% of VAH. Regime bullish (>vwap 90), CVD rising
     * (interval delta > 0), price above the daily EMA50 (100). Should open a momentum long at base
     * leverage — the opposite of the mean-reversion fade that would short the VAH.
     */
    @Test
    fun `accepting above the VAH opens a breakout long`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val closedAboveVah = Candle(open = BigDecimal("109.8"), high = BigDecimal("110.6"), low = BigDecimal("109.7"), close = BigDecimal("110.5"))
        // Fill the window with a rising-CVD sequence so intervalCvdDelta > 0 on the trigger tick.
        strategy.onTick(tick("110.5"), indicators(cvd = "10", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "11", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "12", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        val signal = strategy.onTick(tick("110.5"), indicators(cvd = "20", val_ = "90", vah = "110", poc = "500", candle = closedAboveVah, dailyEma50 = "100"), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `an intrabar wick above VAH that doesn't close above it is not accepted`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // Candle wicked to 110.6 but CLOSED back at 109.9 (below VAH 110) — a fakeout, not acceptance.
        val wickAboveClosedBelow = Candle(open = BigDecimal("109.8"), high = BigDecimal("110.6"), low = BigDecimal("109.5"), close = BigDecimal("109.9"))
        strategy.onTick(tick("110.5"), indicators(cvd = "10", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "11", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "12", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        val signal = strategy.onTick(tick("110.5"), indicators(cvd = "20", val_ = "90", vah = "110", poc = "500", candle = wickAboveClosedBelow, dailyEma50 = "100"), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `price already extended far above the VAH is not chased`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val closedAboveVah = Candle(open = BigDecimal("110.2"), high = BigDecimal("115"), low = BigDecimal("110.1"), close = BigDecimal("114.5"))
        // Price 114.5 is ~4% above VAH 110, well beyond the 0.5% chase cap.
        strategy.onTick(tick("114.5"), indicators(cvd = "10", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        strategy.onTick(tick("114.5"), indicators(cvd = "11", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        strategy.onTick(tick("114.5"), indicators(cvd = "12", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        val signal = strategy.onTick(tick("114.5"), indicators(cvd = "20", val_ = "90", vah = "110", poc = "500", candle = closedAboveVah, dailyEma50 = "100"), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `a VAH breakout below the monthly VWAP is not taken (with-trend only)`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val closedAboveVah = Candle(open = BigDecimal("109.8"), high = BigDecimal("110.6"), low = BigDecimal("109.7"), close = BigDecimal("110.5"))
        // vwap 500 is far ABOVE price 110.5, so regime is bearish — no counter-trend breakout long.
        strategy.onTick(tick("110.5"), indicators(cvd = "10", val_ = "90", vah = "110", poc = "50", vwap = "500", dailyEma50 = "100"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "11", val_ = "90", vah = "110", poc = "50", vwap = "500", dailyEma50 = "100"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "12", val_ = "90", vah = "110", poc = "50", vwap = "500", dailyEma50 = "100"), null)
        val signal = strategy.onTick(tick("110.5"), indicators(cvd = "20", val_ = "90", vah = "110", poc = "50", vwap = "500", candle = closedAboveVah, dailyEma50 = "100"), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `accepting below the VAL opens a breakout short`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // Price 89.7 is below VAL 90 but within the 0.5% chase cap (>= 89.55); candle closed at 89.8.
        val closedBelowVal = Candle(open = BigDecimal("90.1"), high = BigDecimal("90.2"), low = BigDecimal("89.6"), close = BigDecimal("89.8"))
        // Regime bearish (price < vwap 110), CVD falling (interval delta < 0), price below EMA50 (100).
        strategy.onTick(tick("89.7"), indicators(cvd = "20", val_ = "90", vah = "130", poc = "5", vwap = "110", dailyEma50 = "100"), null)
        strategy.onTick(tick("89.7"), indicators(cvd = "19", val_ = "90", vah = "130", poc = "5", vwap = "110", dailyEma50 = "100"), null)
        strategy.onTick(tick("89.7"), indicators(cvd = "18", val_ = "90", vah = "130", poc = "5", vwap = "110", dailyEma50 = "100"), null)
        val signal = strategy.onTick(tick("89.7"), indicators(cvd = "10", val_ = "90", vah = "130", poc = "5", vwap = "110", candle = closedBelowVal, dailyEma50 = "100"), null)
        assertEquals(Signal.Enter(symbol, Side.SELL, BigDecimal("3")), signal)
    }

    @Test
    fun `disabling valueAreaBreakout suppresses the breakout long`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4, valueAreaBreakout = false)
        val closedAboveVah = Candle(open = BigDecimal("109.8"), high = BigDecimal("110.6"), low = BigDecimal("109.7"), close = BigDecimal("110.5"))
        strategy.onTick(tick("110.5"), indicators(cvd = "10", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "11", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "12", val_ = "90", vah = "110", poc = "500", dailyEma50 = "100"), null)
        val signal = strategy.onTick(tick("110.5"), indicators(cvd = "20", val_ = "90", vah = "110", poc = "500", candle = closedAboveVah), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    // --- Daily EMA50 trend gate on the breakout path ---

    /**
     * The live case this gate was added for: a bounce inside a larger downtrend drags the monthly
     * VWAP (90) down under price (110.5) so the regime filter reads bullish, while the daily EMA50
     * (120) is still above price — the level that has capped every rally. Everything else about the
     * breakout is valid, so without the gate this opens a long straight into supply.
     */
    @Test
    fun `a VAH breakout below the daily EMA50 is not taken`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val closedAboveVah = Candle(open = BigDecimal("109.8"), high = BigDecimal("110.6"), low = BigDecimal("109.7"), close = BigDecimal("110.5"))
        strategy.onTick(tick("110.5"), indicators(cvd = "10", val_ = "90", vah = "110", poc = "500", dailyEma50 = "120"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "11", val_ = "90", vah = "110", poc = "500", dailyEma50 = "120"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "12", val_ = "90", vah = "110", poc = "500", dailyEma50 = "120"), null)
        val signal = strategy.onTick(tick("110.5"), indicators(cvd = "20", val_ = "90", vah = "110", poc = "500", candle = closedAboveVah, dailyEma50 = "120"), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    @Test
    fun `a VAL breakdown above the daily EMA50 is not taken`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val closedBelowVal = Candle(open = BigDecimal("90.1"), high = BigDecimal("90.2"), low = BigDecimal("89.6"), close = BigDecimal("89.8"))
        // Mirror of the long case: regime bearish via vwap 110, but price 89.7 is ABOVE the EMA50 (80).
        strategy.onTick(tick("89.7"), indicators(cvd = "20", val_ = "90", vah = "130", poc = "5", vwap = "110", dailyEma50 = "80"), null)
        strategy.onTick(tick("89.7"), indicators(cvd = "19", val_ = "90", vah = "130", poc = "5", vwap = "110", dailyEma50 = "80"), null)
        strategy.onTick(tick("89.7"), indicators(cvd = "18", val_ = "90", vah = "130", poc = "5", vwap = "110", dailyEma50 = "80"), null)
        val signal = strategy.onTick(tick("89.7"), indicators(cvd = "10", val_ = "90", vah = "130", poc = "5", vwap = "110", candle = closedBelowVal, dailyEma50 = "80"), null)
        assertNotEquals(Signal.Enter(symbol, Side.SELL, BigDecimal("3")), signal)
    }

    /** An unevaluable gate is not a passed gate — fewer than 50 daily candles blocks the breakout. */
    @Test
    fun `a VAH breakout is blocked while the daily EMA50 is unknown`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val closedAboveVah = Candle(open = BigDecimal("109.8"), high = BigDecimal("110.6"), low = BigDecimal("109.7"), close = BigDecimal("110.5"))
        strategy.onTick(tick("110.5"), indicators(cvd = "10", val_ = "90", vah = "110", poc = "500"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "11", val_ = "90", vah = "110", poc = "500"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "12", val_ = "90", vah = "110", poc = "500"), null)
        val signal = strategy.onTick(tick("110.5"), indicators(cvd = "20", val_ = "90", vah = "110", poc = "500", candle = closedAboveVah), null)
        assertNotEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    // --- Golden-pocket partial take-profit + breakeven stop ---

    /** Drives a long up into the golden pocket and returns the signal from the tick that reaches it. */
    private fun runIntoGoldenPocket(
        strategy: OrderFlowStrategy,
        existingLong: Position,
        pocket: PriceZone = zone("115", "118"),
    ): Signal {
        val ind = { cvd: String -> indicators(cvd = cvd, poc = "500", goldenPocket = pocket) }
        strategy.onTick(tick("110"), ind("10"), existingLong)
        strategy.onTick(tick("111"), ind("11"), existingLong)
        strategy.onTick(tick("112"), ind("12"), existingLong)
        return strategy.onTick(tick("115"), ind("13"), existingLong)
    }

    @Test
    fun `reaching the golden pocket takes partial profit and requests a stop above entry`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val signal = runIntoGoldenPocket(strategy, position(PositionSide.LONG, entryPrice = "100"))

        val exit = assertInstanceOf(Signal.Exit::class.java, signal)
        assertEquals(symbol, exit.symbol)
        assertEquals(0, BigDecimal("0.35").compareTo(exit.fraction), "fraction was ${exit.fraction}")
        // entry 100 * (1 + 0.005) — compared numerically, since BigDecimal equality is scale-sensitive.
        assertEquals(0, BigDecimal("100.5").compareTo(exit.protectRemainderAt), "stop was ${exit.protectRemainderAt}")
    }

    /** The zone stays true for as long as price sits in it — without the latch it would shave every tick. */
    @Test
    fun `the golden pocket only takes profit once per position`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "100")
        runIntoGoldenPocket(strategy, existingLong)

        val again = strategy.onTick(tick("116"), indicators(cvd = "14", poc = "500", goldenPocket = zone("115", "118")), existingLong)
        assertNotEquals(BigDecimal("0.35"), (again as? Signal.Exit)?.fraction)
    }

    @Test
    fun `the breakeven stop closes the remainder in full once price falls back through it`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "100")
        runIntoGoldenPocket(strategy, existingLong)

        // 100.4 is below the armed stop at 100.5 — a full exit, and never delayed by minHoldTime.
        val signal = strategy.onTick(tick("100.4"), indicators(cvd = "14", poc = "500"), existingLong)
        assertEquals(Signal.Exit(symbol), signal)
    }

    @Test
    fun `price still above the breakeven stop does not trigger it`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingLong = position(PositionSide.LONG, entryPrice = "100")
        runIntoGoldenPocket(strategy, existingLong)

        val signal = strategy.onTick(tick("100.6"), indicators(cvd = "14", poc = "500"), existingLong)
        assertNotEquals(Signal.Exit(symbol), signal)
    }

    /**
     * Documents the in-memory-state caveat rather than asserting it away: observing the position
     * flat clears the latch, so a *new* position may take profit into the same zone again. That is
     * correct for a genuinely new position, and is also why a restart mid-position can double-dip.
     */
    @Test
    fun `going flat resets the partial-profit latch for the next position`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val pocket = zone("115", "118")
        runIntoGoldenPocket(strategy, position(PositionSide.LONG, entryPrice = "100"), pocket)

        strategy.onTick(tick("112"), indicators(cvd = "14", poc = "500", goldenPocket = pocket), null)

        val reopened = position(PositionSide.LONG, entryPrice = "100")
        val signal = runIntoGoldenPocket(strategy, reopened, pocket)
        assertEquals(0, BigDecimal("0.35").compareTo((signal as Signal.Exit).fraction))
    }

    @Test
    fun `a short position is not touched by the long-side golden-pocket take-profit`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        val existingShort = position(PositionSide.SHORT, entryPrice = "130")
        val signal = runIntoGoldenPocket(strategy, existingShort)
        assertNotEquals(BigDecimal("0.35"), (signal as? Signal.Exit)?.fraction)
    }

    @Test
    fun `disabling breakoutRequiresDailyEmaTrend allows a breakout below the daily EMA50`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4, breakoutRequiresDailyEmaTrend = false)
        val closedAboveVah = Candle(open = BigDecimal("109.8"), high = BigDecimal("110.6"), low = BigDecimal("109.7"), close = BigDecimal("110.5"))
        strategy.onTick(tick("110.5"), indicators(cvd = "10", val_ = "90", vah = "110", poc = "500", dailyEma50 = "120"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "11", val_ = "90", vah = "110", poc = "500", dailyEma50 = "120"), null)
        strategy.onTick(tick("110.5"), indicators(cvd = "12", val_ = "90", vah = "110", poc = "500", dailyEma50 = "120"), null)
        val signal = strategy.onTick(tick("110.5"), indicators(cvd = "20", val_ = "90", vah = "110", poc = "500", candle = closedAboveVah, dailyEma50 = "120"), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }

    /** The gate is breakout-only: a volume surge below the daily EMA50 still fires. */
    @Test
    fun `the daily EMA50 gate does not block a volume-surge entry`() {
        val strategy = OrderFlowStrategy(symbol, lookback = 4)
        // Baseline volume 10, then a 5x surge with rising CVD — price 105 is below the EMA50 (120).
        strategy.onTick(tick("105"), indicators(cvd = "10", val_ = "90", vah = "110", poc = "500", intervalVolume = "10", dailyEma50 = "120"), null)
        strategy.onTick(tick("105"), indicators(cvd = "11", val_ = "90", vah = "110", poc = "500", intervalVolume = "10", dailyEma50 = "120"), null)
        strategy.onTick(tick("105"), indicators(cvd = "12", val_ = "90", vah = "110", poc = "500", intervalVolume = "10", dailyEma50 = "120"), null)
        val signal = strategy.onTick(tick("105"), indicators(cvd = "40", val_ = "90", vah = "110", poc = "500", intervalVolume = "50", dailyEma50 = "120"), null)
        assertEquals(Signal.Enter(symbol, Side.BUY, BigDecimal("3")), signal)
    }
}
