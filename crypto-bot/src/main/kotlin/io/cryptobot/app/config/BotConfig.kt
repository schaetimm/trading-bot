package io.cryptobot.app.config

import io.cryptobot.adapter.okx.OkxAccountReporter
import io.cryptobot.adapter.okx.OkxExecutionPort
import io.cryptobot.adapter.okx.OkxIndicatorPort
import io.cryptobot.adapter.okx.OkxMarketDataPort
import io.cryptobot.adapter.okx.OkxRestClient
import io.cryptobot.adapter.macro.FredM2DataPort
import io.cryptobot.adapter.macro.StaticM2DataPort
import io.cryptobot.adapter.paper.InMemoryStateStore
import io.cryptobot.adapter.paper.PaperExecutionPort
import io.cryptobot.adapter.paper.PaperMarket
import io.cryptobot.app.InstrumentRuntime
import io.cryptobot.core.domain.Symbol
import io.cryptobot.core.domain.M2Observation
import io.cryptobot.core.engine.LiquidityBiasCalculator
import io.cryptobot.core.engine.LiquidityBiasProvider
import io.cryptobot.core.engine.PositionSizer
import io.cryptobot.core.engine.TradingEngine
import io.cryptobot.core.port.ExecutionPort
import io.cryptobot.core.port.IndicatorPort
import io.cryptobot.core.port.MarketDataPort
import io.cryptobot.core.risk.KillSwitch
import io.cryptobot.core.risk.RiskLimits
import io.cryptobot.core.risk.RiskManager
import io.cryptobot.core.strategy.OrderFlowStrategy
import io.cryptobot.core.strategy.SmaCrossoverStrategy
import io.cryptobot.core.strategy.Strategy
import org.slf4j.LoggerFactory
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDate

@Configuration
@EnableConfigurationProperties(BotProperties::class)
class BotConfig(private val props: BotProperties) {

    private val log = LoggerFactory.getLogger(javaClass)

    /**
     * Non-null whenever OKX credentials are configured — independent of bot.mode,
     * so the read-only account dashboard works without arming live trading.
     * The live *execution* path (below) additionally fails fast if this is null.
     */
    @Bean
    fun okxRestClient(): OkxRestClient? {
        val missing = buildList {
            if (props.okx.apiKey.isBlank()) add("OKX_API_KEY")
            if (props.okx.apiSecret.isBlank()) add("OKX_API_SECRET")
            if (props.okx.passphrase.isBlank()) add("OKX_API_PASSPHRASE")
        }
        if (missing.isNotEmpty()) {
            // Without this the misconfiguration is completely silent: the dashboard just shows
            // "Not connected" forever with nothing in the log to explain why. Only variable NAMES
            // are logged, never any value (CLAUDE.md invariant 6).
            log.warn(
                "OKX credentials missing ({}) — the read-only OKX account view stays empty. " +
                    "`./gradlew bootRun` does NOT read .env by itself; see README (Local run with " +
                    "the OKX account view). Trading is unaffected: bot.mode={}.",
                missing.joinToString(", "), props.mode,
            )
            return null
        }
        log.info("OKX credentials present — read-only account view enabled against {} (bot.mode={}).", props.okx.baseUrl, props.mode)
        return OkxRestClient(
            baseUrl = props.okx.baseUrl,
            apiKey = props.okx.apiKey,
            apiSecret = props.okx.apiSecret,
            passphrase = props.okx.passphrase,
            simulatedTrading = props.okx.simulatedTrading,
        )
    }

    /** Read-only OKX equity/balance/positions reporter for the dashboard. Never places orders. */
    @Bean
    fun okxAccountReporter(okxRestClient: OkxRestClient?): OkxAccountReporter? =
        okxRestClient?.let { OkxAccountReporter(it) }

    /**
     * One independent TradingEngine pipeline per configured instrument, all running
     * inside this single application/process — own strategy state, risk gate and
     * kill switch each, so one instrument crashing or getting armed never touches
     * the others. Same OKX credentials (and REST client) are shared across all of them.
     */
    @Bean
    fun instrumentRuntimes(okxRestClient: OkxRestClient?): List<InstrumentRuntime> {
        val active = props.instruments.filter { it.enabled }
        require(active.isNotEmpty()) { "bot.instruments must configure at least one enabled instrument" }
        // One shared macro-liquidity provider (M2 is global, not per-instrument) — refreshed
        // and cached once, read by every engine. Null when the feature is off (the default).
        val liquidityBias = buildLiquidityBiasProvider()
        return active.map { buildRuntime(it, okxRestClient, liquidityBias) }
    }

    /** Null unless bot.macro-liquidity.enabled — a null provider leaves fresh-entry sizing untouched. */
    private fun buildLiquidityBiasProvider(): LiquidityBiasProvider? {
        val ml = props.macroLiquidity
        if (!ml.enabled) return null
        val port = when (ml.source.lowercase()) {
            "fred" -> FredM2DataPort(seriesId = ml.fredSeriesId, baseUrl = ml.fredBaseUrl)
            "static" -> StaticM2DataPort(ml.series.map { M2Observation(LocalDate.parse(it.date), BigDecimal(it.value)) })
            else -> throw IllegalArgumentException("bot.macro-liquidity.source must be 'fred' or 'static', was '${ml.source}'")
        }
        log.warn(
            "bot.macro-liquidity ENABLED (real-money-risk knob): source={}, shiftDays={}, window={}d, " +
                "sensitivity={}, clamp[{}, {}]. Fresh-entry size is scaled by lagged M2 momentum.",
            ml.source, ml.shiftDays, ml.momentumWindowDays, ml.sensitivity, ml.minMultiplier, ml.maxMultiplier,
        )
        if (ml.source.equals("fred", true)) {
            log.warn("bot.macro-liquidity source=fred: pulling {} from {} (keyless, no secret).", ml.fredSeriesId, ml.fredBaseUrl)
        } else if (ml.series.isEmpty()) {
            log.warn("bot.macro-liquidity source=static has no series — bias stays neutral (1.0) until you add M2 points.")
        }
        val calculator = LiquidityBiasCalculator(
            shiftDays = ml.shiftDays,
            momentumWindowDays = ml.momentumWindowDays,
            sensitivity = BigDecimal(ml.sensitivity),
            minMultiplier = BigDecimal(ml.minMultiplier),
            maxMultiplier = BigDecimal(ml.maxMultiplier),
        )
        return LiquidityBiasProvider(
            port = port,
            calculator = calculator,
            refreshInterval = Duration.ofMinutes(ml.refreshMinutes),
        )
    }

    private fun buildRuntime(
        cfg: BotProperties.Instrument,
        okxRestClient: OkxRestClient?,
        liquidityBias: LiquidityBiasProvider?,
    ): InstrumentRuntime {
        val symbol = Symbol(cfg.symbol)
        val killSwitch = KillSwitch()
        val paperMarket = PaperMarket(BigDecimal(cfg.startPrice))

        // Real OKX price always — it's a free public endpoint, no reason to fall back
        // to a simulated random walk. In demo mode it also updates paperMarket so
        // PaperExecutionPort fills at the real price instead of a fake one; in live
        // mode paperMarket is simply unused (execution goes to OkxExecutionPort instead).
        val marketData: MarketDataPort = OkxMarketDataPort(
            baseUrl = props.okx.baseUrl,
            pollMillis = props.pollSeconds * 1000,
            instId = cfg.instId,
            market = paperMarket,
        )

        val execution: ExecutionPort = if (props.mode == "live") {
            val client = requireNotNull(okxRestClient) {
                "bot.mode=live requires OKX_API_KEY, OKX_API_SECRET and OKX_API_PASSPHRASE to be set"
            }
            log.warn(
                "bot.mode=live: OKX {} execution active for [{}] {} (tdMode={}) — REAL ORDERS will be placed with REAL funds.",
                props.okx.instType, cfg.name, cfg.instId, props.okx.tdMode,
            )
            OkxExecutionPort(
                client = client,
                symbol = symbol,
                instId = cfg.instId,
                instType = props.okx.instType,
                tdMode = props.okx.tdMode,
                marginCcy = props.okx.marginCcy,
            )
        } else {
            PaperExecutionPort(paperMarket, BigDecimal(props.startingBalance))
        }

        // Public OKX endpoints, no auth needed — real order-flow data even in demo mode,
        // so the strategy can be paper-tested against real market conditions.
        val indicators: IndicatorPort = OkxIndicatorPort(
            baseUrl = props.okx.baseUrl,
            instId = cfg.instId,
            pollMillis = props.pollSeconds * 1000,
            goldenPocketBar = props.orderFlow.goldenPocketBar,
            goldenPocketLowRatio = BigDecimal(props.orderFlow.goldenPocketLowRatio),
            goldenPocketHighRatio = BigDecimal(props.orderFlow.goldenPocketHighRatio),
        )

        if (props.orderFlow.scaleInLeverage.isNotBlank()) {
            log.warn(
                "bot.order-flow.scale-in-leverage={} for {}: every scale-in will re-lever the WHOLE " +
                    "position (leverage is a per-instrument account setting on OKX, not per-order), " +
                    "moving the liquidation price toward spot. There is no liquidation-price guard yet.",
                props.orderFlow.scaleInLeverage, cfg.name,
            )
        }

        val strategy: Strategy = when (props.strategy) {
            "sma" -> SmaCrossoverStrategy(symbol, props.fastPeriod, props.slowPeriod)
            else -> OrderFlowStrategy(
                symbol = symbol,
                lookback = props.orderFlow.lookback,
                valueAreaTolerance = BigDecimal(props.orderFlow.valueAreaTolerance),
                fundingExtreme = BigDecimal(props.orderFlow.fundingExtreme),
                oiDropThreshold = BigDecimal(props.orderFlow.oiDropThreshold),
                minSwingMovePct = BigDecimal(props.orderFlow.minSwingMovePct),
                fibConfluence = props.orderFlow.fibConfluence,
                entryCooldown = Duration.ofSeconds(props.orderFlow.entryCooldownSeconds),
                minValueAreaWidthPct = BigDecimal(props.orderFlow.minValueAreaWidthPct),
                minHoldTime = Duration.ofSeconds(props.orderFlow.minHoldSeconds),
                volumeSurgeMultiplier = BigDecimal(props.orderFlow.volumeSurgeMultiplier),
                valueAreaBreakout = props.orderFlow.valueAreaBreakout,
                maxBreakoutDistancePct = BigDecimal(props.orderFlow.maxBreakoutDistancePct),
                breakoutRequiresDailyEmaTrend = props.orderFlow.breakoutRequiresDailyEmaTrend,
                baseLeverage = BigDecimal(props.orderFlow.baseLeverage),
                maxLeverage = BigDecimal(props.orderFlow.maxLeverage),
                leverageStepIncrement = BigDecimal(props.orderFlow.leverageStepIncrement),
                scaleInProfitThresholdOnMargin = BigDecimal(props.orderFlow.scaleInProfitThresholdOnMargin),
                // Blank = keep the stepped leverage ramp. A value re-levers the whole position on
                // every scale-in — logged loudly below because it changes real account risk.
                scaleInLeverage = props.orderFlow.scaleInLeverage.takeIf { it.isNotBlank() }?.let { BigDecimal(it) },
                takeProfitFraction = BigDecimal(props.orderFlow.takeProfitFraction),
                breakevenStopOffsetPct = BigDecimal(props.orderFlow.breakevenStopOffsetPct),
                maxScaleSteps = props.orderFlow.maxScaleSteps,
                pinBarMinWickToBodyRatio = BigDecimal(props.orderFlow.pinBarMinWickToBodyRatio),
                pinBarMaxBodyToRangeRatio = BigDecimal(props.orderFlow.pinBarMaxBodyToRangeRatio),
            )
        }

        val riskManager = RiskManager(
            limits = RiskLimits(
                maxPositionValue = BigDecimal(props.maxPositionValue),
                maxOpenPositions = props.maxOpenPositions,
                maxDailyLossPct = BigDecimal(props.maxDailyLossPct),
                maxDailyProfitPct = BigDecimal(props.maxDailyProfitPct),
            ),
            killSwitch = killSwitch,
        )
        val positionSizer = PositionSizer(BigDecimal(props.riskFractionPerTrade))
        val stateStore = InMemoryStateStore()

        val engine = TradingEngine(
            symbols = listOf(symbol),
            marketData = marketData,
            indicators = indicators,
            execution = execution,
            strategy = strategy,
            risk = riskManager,
            sizer = positionSizer,
            store = stateStore,
            killSwitch = killSwitch,
            liquidityBias = liquidityBias,
        )

        return InstrumentRuntime(cfg.name, engine, killSwitch, stateStore)
    }
}
