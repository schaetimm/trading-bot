package io.cryptobot.app.config

import org.springframework.boot.context.properties.ConfigurationProperties

@ConfigurationProperties(prefix = "bot")
data class BotProperties(
    /** "demo" wires paper execution; "live" places real orders. Price and indicators come from OKX either way. */
    val mode: String = "demo",
    /** How often to poll price/indicators, in seconds. */
    val pollSeconds: Long = 5,
    val startingBalance: String = "10000",
    val riskFractionPerTrade: String = "0.10",
    val maxPositionValue: String = "5000",
    val maxOpenPositions: Int = 1,
    val maxDailyLossPct: String = "0.05",
    /**
     * Stop trading for the day once equity is this far above the day's starting equity — the bot
     * flattens every open position and arms the kill switch. "0" disables the target.
     * Resets automatically at 00:00 UTC, which also releases a kill switch armed by this.
     */
    val maxDailyProfitPct: String = "0",
    val fastPeriod: Int = 10,
    val slowPeriod: Int = 30,
    /** "sma" (sample crossover) | "orderflow" (VWAP/CVD/OI/funding/session-profile). */
    val strategy: String = "orderflow",
    val orderFlow: OrderFlow = OrderFlow(),
    val macroLiquidity: MacroLiquidity = MacroLiquidity(),
    val okx: Okx = Okx(),
    /** One independent TradingEngine pipeline per entry — own strategy state, risk gate, kill switch. */
    val instruments: List<Instrument> = emptyList(),
) {
    /** Starting points only — not backtested/tuned, expect to adjust from paper-trading behavior. */
    data class OrderFlow(
        /** Tick window split in half to compare "previous" vs "current" swing low/high for CVD divergence. */
        val lookback: Int = 40,
        /** How close price must be to VAL/VAH/POC to count as "testing" it, as a fraction of the level (0.0015 = 0.15%). */
        val valueAreaTolerance: String = "0.0015",
        /** Funding rate beyond which new entries on the crowded side are blocked. */
        val fundingExtreme: String = "0.0005",
        /** Open-interest drop over the lookback window (as a fraction) beyond which a setup is treated as unwinding, not new conviction. */
        val oiDropThreshold: String = "0.01",
        /** Minimum price move (as a fraction) for a swing high/low to count at all — filters tick noise from being read as a "divergence". */
        val minSwingMovePct: String = "0.001",
        /** Entries also require price to sit near a Fibonacci retracement level (23.6/38.2/50/61.8/78.6%) of the lookback window's range, using valueAreaTolerance as the proximity band. */
        val fibConfluence: Boolean = true,
        /** Minimum time between two Enter signals — the risk gate already blocks a second position while one is open, this also stops immediate re-entry right after a close. */
        val entryCooldownSeconds: Long = 300,
        /** Anti-churn: mean-reversion entries need the value area (VAH-VAL) at least this wide, as a fraction of price. Too tight = entry zone collides with the POC exit target = breakeven churn. */
        val minValueAreaWidthPct: String = "0.005",
        /** Anti-churn: soft exits (POC / adverse divergence) are held off until a position has been open this long. The hard 4H structural stop is never delayed. */
        val minHoldSeconds: Long = 600,
        /** How many times above the lookback window's average traded size counts as a volume surge (momentum-breakout signal, separate from the mean-reversion trigger above). */
        val volumeSurgeMultiplier: String = "2.5",
        /** Enable the value-area breakout/acceptance path: long when a candle closes above VAH and holds, short below VAL. Continuation momentum, opposite of fading VAH/VAL. */
        val valueAreaBreakout: Boolean = true,
        /** Only take a breakout within this distance (fraction of price) beyond VAH/VAL — enter on the break, don't chase already-extended price. */
        val maxBreakoutDistancePct: String = "0.005",
        /** Require price on the with-trend side of the daily 50 EMA for a value-area breakout (long only above, short only below); an unknown EMA blocks it. Breakout path only. */
        val breakoutRequiresDailyEmaTrend: Boolean = true,
        /** Leverage for a fresh entry (mean-reversion or volume-surge). Real-money risk knob — see CLAUDE.md. */
        val baseLeverage: String = "3",
        /** Hard cap: used for a chart-pattern-confirmed "strong" bounce entry, and never exceeded by pyramiding. */
        val maxLeverage: String = "10",
        /** Leverage added per pyramiding step (baseLeverage + this * step, capped at maxLeverage). */
        val leverageStepIncrement: String = "3",
        /**
         * Unrealized profit an open position needs before it's eligible to scale in, as a fraction of the
         * **margin** backing it — not of price. At 3x, 0.30 is a 10% price move; at 10x, 3%.
         * Renamed from the old price-based `scale-in-profit-threshold` (0.01), whose meaning differed by ~30x —
         * if you had that key set, re-tune it here rather than copying the number across.
         */
        val scaleInProfitThresholdOnMargin: String = "0.30",
        /**
         * Fixed leverage for every scale-in, overriding the leverage-step-increment ramp. Blank/absent keeps the
         * stepped behaviour. Always clamped to max-leverage.
         *
         * REAL-MONEY RISK: leverage on OKX is a per-instrument account setting, not a per-order one, so this
         * re-levers the *whole* position — including the legs already in profit — and moves the liquidation
         * price closer to spot. There is no liquidation-price guard in the codebase yet.
         */
        val scaleInLeverage: String = "",
        /** Share of the position closed when price reaches the golden pocket (0.35 = take a third off, leave the rest running). */
        val takeProfitFraction: String = "0.35",
        /** Where the breakeven stop sits after a partial take-profit, as a fraction above (long) / below (short) entry. */
        val breakevenStopOffsetPct: String = "0.005",
        /** Candle size the golden-pocket swing leg is measured on. "1D" gives a macro target, "4H" a near-term one. */
        val goldenPocketBar: String = "1D",
        /** Retracement band of the swing leg treated as the golden pocket. */
        val goldenPocketLowRatio: String = "0.618",
        val goldenPocketHighRatio: String = "0.65",
        /** Max additional entries added to a single position via pyramiding (3 total = 1 open + this many). */
        val maxScaleSteps: Int = 2,
        /** Wick-to-body ratio required for the latest completed candle to count as a pin bar/hammer. */
        val pinBarMinWickToBodyRatio: String = "2",
        /** Max body size (as a fraction of the candle's full high-low range) for a pin bar/hammer. */
        val pinBarMaxBodyToRangeRatio: String = "0.35",
    )

    /**
     * Slow global-M2 liquidity bias on fresh-entry position size. OFF by default
     * ([enabled] = false → the engine gets no provider and sizing is untouched).
     * A real-money-risk knob — see CLAUDE.md. Defaults are untuned starting points.
     */
    data class MacroLiquidity(
        /** Master switch. False = feature entirely off, bias is always the neutral 1.0. */
        val enabled: Boolean = false,
        /** Where M2 comes from: "fred" (live, keyless FRED pull) or "static" (the [series] below). */
        val source: String = "static",
        /** Days M2 is shifted forward (its assumed lead over crypto). 93 matches the ColinTalksCrypto overlay. */
        val shiftDays: Int = 93,
        /** Window (days) over which lagged-M2 momentum is measured. */
        val momentumWindowDays: Int = 90,
        /** How hard a given M2 rate-of-change moves the multiplier (1 + sensitivity·roc). */
        val sensitivity: String = "10",
        /** Hard clamp on the resulting fresh-entry size multiplier. */
        val minMultiplier: String = "0.5",
        val maxMultiplier: String = "1.5",
        /** How often to re-pull the M2 series and recompute (M2 moves weekly/monthly). */
        val refreshMinutes: Long = 360,
        /** FRED series id for source="fred". WM2NS = US M2 weekly, the dominant global-liquidity driver. */
        val fredSeriesId: String = "WM2NS",
        /** FRED base URL (the keyless fredgraph.csv download endpoint lives here). */
        val fredBaseUrl: String = "https://fred.stlouisfed.org",
        /** Trailing global-M2 observations (USD), oldest→newest, for source="static". Empty = neutral. */
        val series: List<M2Point> = emptyList(),
    )

    /** One M2 observation for [MacroLiquidity.series]: ISO date + value. */
    data class M2Point(
        val date: String,
        val value: String,
    )

    /** Credentials come from env vars only (see application.yml) — never set these inline. */
    data class Okx(
        val apiKey: String = "",
        val apiSecret: String = "",
        val passphrase: String = "",
        val baseUrl: String = "https://www.okx.com",
        /** OKX's own demo-trading flag (adds the x-simulated-trading header). Independent of bot.mode. */
        val simulatedTrading: Boolean = false,
        /** SPOT | FUTURES | SWAP. Determines whether order size means base-asset units or contracts. Shared across all instruments. */
        val instType: String = "FUTURES",
        /** "cash" for spot. "isolated"/"cross" for margin/futures/swap. Shared across all instruments. */
        val tdMode: String = "isolated",
        /** Currency reported as availableBalance to the dashboard and RiskManager (e.g. "USDC"). */
        val marginCcy: String = "USDC",
    )

    data class Instrument(
        /** Short key used in API paths / dashboard labels, e.g. "btc". */
        val name: String,
        /** Internal label only (strategy state) — the traded OKX instrument is instId. */
        val symbol: String,
        /** Explicit OKX instrument id, e.g. "BTC-USD_UM_XPERP-310404" — can't be derived automatically for futures/SWAP. */
        val instId: String,
        /** Initial paper-account mark price until the first real OKX tick arrives, seconds after startup. */
        val startPrice: String = "100",
        val enabled: Boolean = true,
    )
}
