package io.cryptobot.adapter.okx

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import io.cryptobot.core.domain.Candle
import io.cryptobot.core.domain.IndicatorSnapshot
import io.cryptobot.core.domain.PriceZone
import io.cryptobot.core.domain.SessionProfile
import io.cryptobot.core.domain.Symbol
import io.cryptobot.core.port.IndicatorPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.math.RoundingMode
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.ZonedDateTime

/**
 * Public (no API key) OKX order-flow indicators for a single instrument: funding
 * rate, open interest, cumulative volume delta (plus the raw per-interval traded
 * size, for surge detection), monthly VWAP, and a daily session Value Area/POC.
 *
 * Two honest simplifications versus a "real" institutional feed:
 * - **CVD** accumulates from when this adapter started polling, not exchange
 *   lifetime — the standard practical definition anyway (a from-inception sum
 *   would be meaningless at this scale), but it means CVD resets on restart.
 * - **Session profile** (POC/Value Area) is approximated from 5-minute OHLCV
 *   candles (volume split across sub-points in each candle's high-low range),
 *   not a true tick-by-tick TPO profile. That would need a full trade-tape
 *   feed; this trades some precision for staying on cheap public REST polling,
 *   consistent with the rest of this project's market-data adapters.
 */
class OkxIndicatorPort(
    private val baseUrl: String,
    private val instId: String,
    private val pollMillis: Long = 5000,
    /**
     * Candle size the golden-pocket swing leg is measured on. Defaults to "1D" because the level is
     * used as a profit target: on live BTC the 4H leg put the pocket only ~1.8% above spot, close
     * enough that a partial take-profit would fire almost immediately, while the 1D leg put it ~13.6%
     * away — an actual destination. Use "4H" only if you want a fast, near-term target.
     */
    private val goldenPocketBar: String = "1D",
    private val goldenPocketLowRatio: BigDecimal = BigDecimal("0.618"),
    private val goldenPocketHighRatio: BigDecimal = BigDecimal("0.65"),
) : IndicatorPort {

    private val log = LoggerFactory.getLogger(javaClass)
    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val mapper = ObjectMapper()

    private var lastTradeId: String? = null
    private var cvd: BigDecimal = BigDecimal.ZERO

    private var monthlyVwap: BigDecimal = BigDecimal.ZERO
    private var vwapMonth: Int = -1

    private var sessionProfile: SessionProfile? = null
    private var sessionProfileDay: LocalDate? = null

    private var structuralStopLong: BigDecimal? = null
    private var structuralStopShort: BigDecimal? = null
    private var structuralStopsRefreshedAt: Instant? = null

    private var dailyEma50: BigDecimal? = null
    private var dailyEma50Day: LocalDate? = null

    private var dailyVwap: BigDecimal? = null
    private var dailyVwapRefreshedAt: Instant? = null

    private var goldenPocket: PriceZone? = null
    private var goldenPocketRefreshedAt: Instant? = null

    override fun stream(symbols: List<Symbol>): Flow<IndicatorSnapshot> = flow {
        val symbol = symbols.first()
        while (true) {
            try {
                val intervalVolume = refreshCvd()
                refreshMonthlyVwapIfNeeded()
                refreshSessionProfileIfNeeded()
                refreshStructuralStopsIfNeeded()
                refreshDailyEmaIfNeeded()
                refreshDailyVwapIfNeeded()
                refreshGoldenPocketIfNeeded()
                emit(
                    IndicatorSnapshot(
                        symbol = symbol,
                        fundingRate = fetchFundingRate(),
                        openInterest = fetchOpenInterest(),
                        cvd = cvd,
                        intervalVolume = intervalVolume,
                        monthlyVwap = monthlyVwap,
                        sessionProfile = sessionProfile,
                        recentCandle = fetchRecentCandle(),
                        structuralStopLong = structuralStopLong,
                        structuralStopShort = structuralStopShort,
                        dailyEma50 = dailyEma50,
                        dailyVwap = dailyVwap,
                        goldenPocket = goldenPocket,
                        timestamp = Instant.now(),
                    )
                )
            } catch (e: Exception) {
                log.warn("Indicator refresh failed for {}: {}", instId, e.message)
            }
            delay(pollMillis)
        }
    }

    private suspend fun fetchFundingRate(): BigDecimal {
        val resp = get("/api/v5/public/funding-rate", mapOf("instId" to instId))
        return resp.path("data").firstOrNull()?.path("fundingRate")?.asText()?.toBigDecimalOrNull() ?: BigDecimal.ZERO
    }

    private suspend fun fetchOpenInterest(): BigDecimal {
        val resp = get("/api/v5/public/open-interest", mapOf("instId" to instId))
        return resp.path("data").firstOrNull()?.path("oi")?.asText()?.toBigDecimalOrNull() ?: BigDecimal.ZERO
    }

    /** Sums taker buy/sell volume for trades newer than the last poll into a running total; returns this interval's total traded size. */
    private suspend fun refreshCvd(): BigDecimal {
        val resp = get("/api/v5/market/trades", mapOf("instId" to instId, "limit" to "100"))
        val trades = resp.path("data")
        val newest = trades.firstOrNull()?.path("tradeId")?.asText()
        // First call establishes the CVD baseline from the last ~100 trades, not one poll
        // interval's worth — reporting that as intervalVolume would look like a fake surge.
        val isBootstrap = lastTradeId == null

        val newTrades = mutableListOf<JsonNode>()
        for (t in trades) {
            val id = t.path("tradeId").asText()
            if (id == lastTradeId) break
            newTrades.add(t)
        }
        var intervalVolume = BigDecimal.ZERO
        // `trades` is newest-first; walk oldest-to-newest so ties in ordering don't matter for the sum.
        for (t in newTrades.asReversed()) {
            val sz = t.path("sz").asText().toBigDecimalOrNull() ?: BigDecimal.ZERO
            cvd += if (t.path("side").asText() == "buy") sz else sz.negate()
            intervalVolume += sz
        }
        if (newest != null) lastTradeId = newest
        return if (isBootstrap) BigDecimal.ZERO else intervalVolume
    }

    /** Most recently *closed* 5-minute candle (index 1 of the last two — index 0 may still be forming). */
    private suspend fun fetchRecentCandle(): Candle? {
        val resp = get("/api/v5/market/candles", mapOf("instId" to instId, "bar" to "5m", "limit" to "2"))
        val candles = resp.path("data")
        val c = if (candles.size() >= 2) candles[1] else candles.firstOrNull() ?: return null
        val open = c[1].asText().toBigDecimalOrNull() ?: return null
        val high = c[2].asText().toBigDecimalOrNull() ?: return null
        val low = c[3].asText().toBigDecimalOrNull() ?: return null
        val close = c[4].asText().toBigDecimalOrNull() ?: return null
        return Candle(open, high, low, close)
    }

    /**
     * 4H market-structure stops (see IndicatorSnapshot doc). A candle is a
     * confirmed swing high/low if its high/low is the most extreme among
     * [swingWindow] candles on *both* sides — so the most recent [swingWindow]
     * candles can never be confirmed yet, by design (a swing point is only real
     * once price has moved away from it). Refreshed every 30 minutes; 4H bars
     * don't change often enough to need it every poll.
     */
    private suspend fun refreshStructuralStopsIfNeeded() {
        val now = Instant.now()
        val last = structuralStopsRefreshedAt
        if (last != null && Duration.between(last, now) < Duration.ofMinutes(30)) return

        val swings = findSwings(fetchHighLows("4H", 100))
        val lastHigh = swings.lastOrNull { it.isHigh }
        val lastLow = swings.lastOrNull { !it.isHigh }
        structuralStopLong = lastHigh?.let { h -> swings.lastOrNull { !it.isHigh && it.index < h.index }?.price }
        structuralStopShort = lastLow?.let { l -> swings.lastOrNull { it.isHigh && it.index < l.index }?.price }
        structuralStopsRefreshedAt = now
    }

    private data class Swing(val index: Int, val price: BigDecimal, val isHigh: Boolean)

    /** (high, low) per candle, oldest-first — OKX returns newest-first, so index tracks chronology. */
    private suspend fun fetchHighLows(bar: String, limit: Int): List<Pair<BigDecimal, BigDecimal>> =
        get("/api/v5/market/candles", mapOf("instId" to instId, "bar" to bar, "limit" to limit.toString()))
            .path("data")
            .mapNotNull { c ->
                val high = c[2].asText().toBigDecimalOrNull()
                val low = c[3].asText().toBigDecimalOrNull()
                if (high != null && low != null) high to low else null
            }
            .asReversed()

    /**
     * Confirmed swing highs/lows, oldest-first. A candle is a swing point if its high/low is the
     * most extreme among [swingWindow] candles on *both* sides — so the most recent [swingWindow]
     * candles can never be confirmed yet, by design: a swing point is only real once price has
     * moved away from it.
     */
    private fun findSwings(candles: List<Pair<BigDecimal, BigDecimal>>, swingWindow: Int = 2): List<Swing> {
        val swings = mutableListOf<Swing>()
        for (i in swingWindow until candles.size - swingWindow) {
            val (high, low) = candles[i]
            val neighborhood = (i - swingWindow until i) + (i + 1..i + swingWindow)
            if (neighborhood.all { candles[it].first <= high }) swings.add(Swing(i, high, isHigh = true))
            if (neighborhood.all { candles[it].second >= low }) swings.add(Swing(i, low, isHigh = false))
        }
        return swings
    }

    /**
     * The golden pocket of the most recent completed **down**-leg: from the highest confirmed swing
     * high to the lowest confirmed swing low that comes *after* it, retraced by
     * [goldenPocketLowRatio]..[goldenPocketHighRatio] up from the low.
     *
     * Anchoring on the highest high (rather than merely the latest) picks out the leg that actually
     * dominates the window, so the band lands on the decline a rally has to overcome instead of on
     * whatever small swing happened most recently. Requires a low *after* the high — without one the
     * decline isn't complete and there is nothing to retrace, so it stays null.
     *
     * Note the timeframe decides the scale of the answer: at `4H`/100 candles this is a ~16-day
     * swing level; `1D` gives the multi-month one. Refreshed on the same 30-minute cadence as the
     * structural stops — these bars don't move faster than that.
     */
    private suspend fun refreshGoldenPocketIfNeeded() {
        val now = Instant.now()
        val last = goldenPocketRefreshedAt
        if (last != null && Duration.between(last, now) < Duration.ofMinutes(30)) return
        goldenPocketRefreshedAt = now

        val swings = findSwings(fetchHighLows(goldenPocketBar, 100))
        val high = swings.filter { it.isHigh }.maxByOrNull { it.price }
        if (high == null) {
            goldenPocket = null
            return
        }
        val low = swings.filter { !it.isHigh && it.index > high.index }.minByOrNull { it.price }
        if (low == null || low.price >= high.price) {
            goldenPocket = null
            return
        }

        val range = high.price - low.price
        goldenPocket = PriceZone(
            low = (low.price + range * goldenPocketLowRatio).setScale(8, RoundingMode.HALF_UP),
            high = (low.price + range * goldenPocketHighRatio).setScale(8, RoundingMode.HALF_UP),
        )
        log.info(
            "Golden pocket for {} ({} bars): leg {} -> {} gives {} .. {}",
            instId, goldenPocketBar, high.price, low.price, goldenPocket?.low, goldenPocket?.high,
        )
    }

    /**
     * Volume-weighted average price for the current UTC day, from 15m bars.
     *
     * 100 15m candles covers 25h in a single request, so the whole day is always reachable without
     * paging no matter when this runs. Recomputed from scratch on a short cadence rather than
     * accumulated incrementally, so a restart mid-day rebuilds the true day's VWAP instead of an
     * average of whatever ticks happened to arrive after the process came up.
     */
    private suspend fun refreshDailyVwapIfNeeded() {
        val now = Instant.now()
        val last = dailyVwapRefreshedAt
        if (last != null && Duration.between(last, now) < DAILY_VWAP_REFRESH) return
        dailyVwapRefreshedAt = now

        val dayStartMs = LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        val resp = get("/api/v5/market/candles", mapOf("instId" to instId, "bar" to "15m", "limit" to "100"))
        var pv = BigDecimal.ZERO
        var vol = BigDecimal.ZERO
        for (c in resp.path("data")) {
            val ts = c[0].asText().toLongOrNull() ?: continue
            if (ts < dayStartMs) continue
            val high = c[2].asText().toBigDecimalOrNull() ?: continue
            val low = c[3].asText().toBigDecimalOrNull() ?: continue
            val close = c[4].asText().toBigDecimalOrNull() ?: continue
            val v = c[5].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO
            val typical = (high + low + close).divide(BigDecimal(3), 10, RoundingMode.HALF_UP)
            pv += typical * v
            vol += v
        }
        // Right after 00:00 UTC there may be no completed bar yet — leave the previous value
        // rather than publishing a VWAP built from a single candle.
        if (vol.signum() > 0) dailyVwap = pv.divide(vol, 8, RoundingMode.HALF_UP)
    }

    /**
     * 50-period EMA of daily closes. Recomputed once per UTC day. Seeded with the SMA of the
     * oldest 50 closes, then the standard EMA recurrence over the newer ones — needs >=50 daily
     * candles or it stays null (better "unknown" than a wrong value off too little history).
     */
    private suspend fun refreshDailyEmaIfNeeded() {
        val today = LocalDate.now(ZoneOffset.UTC)
        if (today == dailyEma50Day && dailyEma50 != null) return

        val period = 50
        val resp = get("/api/v5/market/candles", mapOf("instId" to instId, "bar" to "1D", "limit" to "100"))
        // OKX is newest-first; reverse to oldest-first, drop the still-forming current-day candle.
        val closes = resp.path("data")
            .mapNotNull { it[4].asText().toBigDecimalOrNull() }
            .asReversed()
            .let { if (it.isNotEmpty()) it.dropLast(1) else it }
        if (closes.size < period) return

        val seed = closes.take(period).reduce(BigDecimal::add).divide(BigDecimal(period), 10, RoundingMode.HALF_UP)
        val multiplier = BigDecimal(2).divide(BigDecimal(period + 1), 10, RoundingMode.HALF_UP)
        var ema = seed
        for (close in closes.drop(period)) {
            ema = (close - ema) * multiplier + ema
        }
        dailyEma50 = ema.setScale(8, RoundingMode.HALF_UP)
        dailyEma50Day = today
    }

    private suspend fun refreshMonthlyVwapIfNeeded() {
        val now = ZonedDateTime.now(ZoneOffset.UTC)
        if (now.monthValue == vwapMonth) return
        val monthStartMs = now.toLocalDate().withDayOfMonth(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

        val resp = get("/api/v5/market/candles", mapOf("instId" to instId, "bar" to "4H", "limit" to "300"))
        var pv = BigDecimal.ZERO
        var vol = BigDecimal.ZERO
        for (c in resp.path("data")) {
            val ts = c[0].asText().toLongOrNull() ?: continue
            if (ts < monthStartMs) continue
            val high = c[2].asText().toBigDecimalOrNull() ?: continue
            val low = c[3].asText().toBigDecimalOrNull() ?: continue
            val close = c[4].asText().toBigDecimalOrNull() ?: continue
            val v = c[5].asText().toBigDecimalOrNull() ?: BigDecimal.ZERO
            val typical = (high + low + close).divide(BigDecimal(3), 10, RoundingMode.HALF_UP)
            pv += typical * v
            vol += v
        }
        if (vol.signum() > 0) {
            monthlyVwap = pv.divide(vol, 8, RoundingMode.HALF_UP)
            vwapMonth = now.monthValue
        }
    }

    /**
     * Rebuild the prior UTC day's volume profile, once per day.
     *
     * The whole 24h must be paged in: `/market/candles` caps at 300 rows, which at 5m is only
     * ~25h *back from now*, so a single call covers the full prior day only if it happens to run
     * just after 00:00 UTC. Any later start (a restart, a redeploy) silently returned a partial
     * session — and the old code then cached that stump for the rest of the day. It skewed the
     * POC/VAH/VAL toward whatever hours happened to be in range and narrowed the value area, which
     * feeds the [OrderFlowStrategy] anti-churn width gate directly: a measured case came out at
     * 0.49% truncated vs 0.55% for the full day, straddling the 0.50% threshold and flipping
     * mean-reversion entries off.
     *
     * So page backwards through `history-candles` until the window is covered, and only mark the
     * day done once it is. An incomplete fetch leaves [sessionProfileDay] unset so the next poll
     * retries, and leaves the previous [sessionProfile] in place meanwhile — degrading to slightly
     * stale rather than to silently wrong.
     */
    private suspend fun refreshSessionProfileIfNeeded() {
        val today = LocalDate.now(ZoneOffset.UTC)
        if (today == sessionProfileDay) return
        val todayStart = today.atStartOfDay(ZoneOffset.UTC)
        val yesterdayStart = todayStart.minusDays(1)
        val yesterdayStartMs = yesterdayStart.toInstant().toEpochMilli()
        val todayStartMs = todayStart.toInstant().toEpochMilli()

        val candles = fetchCandlesCovering(yesterdayStartMs, todayStartMs)
        if (candles == null) {
            log.warn(
                "Session profile for {} not rebuilt: could not page back to {} within {} requests — " +
                    "keeping the previous profile, retrying next poll.",
                instId, yesterdayStart, MAX_SESSION_PAGES,
            )
            return
        }
        val profile = buildProfile(candles)
        if (profile != null) {
            sessionProfile = profile
            sessionProfileDay = today
            log.info("Session profile for {} rebuilt from {} 5m candles of {}", instId, candles.size, yesterdayStart.toLocalDate())
        }
    }

    /**
     * Every 5m candle with timestamp in `[fromMs, untilMs)`, paged backwards through OKX's
     * `history-candles` (100 rows max, newest-first, `after` = strictly older than the given ts).
     *
     * Returns null when the window could not be covered within [MAX_SESSION_PAGES] — the caller
     * must not build a profile from a partial window. Exhausting OKX's own history counts as
     * covered: an empty page means there is nothing older to fetch, so what we have is all there is
     * (relevant for a freshly listed instrument, where a short first session is the truth, not a
     * truncation).
     */
    private suspend fun fetchCandlesCovering(fromMs: Long, untilMs: Long): List<JsonNode>? {
        val collected = linkedMapOf<Long, JsonNode>()
        var after = untilMs
        var covered = false

        for (page in 0 until MAX_SESSION_PAGES) {
            val data = get(
                "/api/v5/market/history-candles",
                mapOf("instId" to instId, "bar" to "5m", "limit" to "100", "after" to after.toString()),
            ).path("data")

            if (data.isEmpty()) {
                covered = true
                break
            }
            var oldest = Long.MAX_VALUE
            for (c in data) {
                val ts = c[0].asText().toLongOrNull() ?: continue
                collected[ts] = c
                if (ts < oldest) oldest = ts
            }
            // No parseable timestamps: paging can't advance, so stop rather than spin on `after`.
            if (oldest == Long.MAX_VALUE) break
            if (oldest <= fromMs) {
                covered = true
                break
            }
            after = oldest
        }

        if (!covered) return null
        return collected.entries.filter { it.key in fromMs until untilMs }.map { it.value }
    }

    /** Volume-at-price histogram from OHLCV candles (see class doc) with a 70%-of-volume Value Area. */
    private fun buildProfile(candles: List<JsonNode>): SessionProfile? {
        if (candles.isEmpty()) return null
        val highs = candles.mapNotNull { it[2].asText().toBigDecimalOrNull() }
        val lows = candles.mapNotNull { it[3].asText().toBigDecimalOrNull() }
        val overallHigh = highs.maxOrNull() ?: return null
        val overallLow = lows.minOrNull() ?: return null
        if (overallHigh <= overallLow) return null

        val bucketCount = 50
        val bucketSize = (overallHigh - overallLow).divide(BigDecimal(bucketCount), 10, RoundingMode.HALF_UP)
        if (bucketSize.signum() == 0) return null
        val volumeByBucket = DoubleArray(bucketCount)

        for (c in candles) {
            val high = c[2].asText().toBigDecimalOrNull() ?: continue
            val low = c[3].asText().toBigDecimalOrNull() ?: continue
            val vol = c[5].asText().toDoubleOrNull() ?: 0.0
            if (vol <= 0.0) continue
            val subPoints = 5
            val step = (high - low).divide(BigDecimal(subPoints - 1), 10, RoundingMode.HALF_UP)
            for (i in 0 until subPoints) {
                val price = low + step * BigDecimal(i)
                val idx = (price - overallLow).divide(bucketSize, 0, RoundingMode.DOWN).toInt()
                    .coerceIn(0, bucketCount - 1)
                volumeByBucket[idx] += vol / subPoints
            }
        }

        val totalVol = volumeByBucket.sum()
        if (totalVol <= 0.0) return null
        val pocIdx = volumeByBucket.indices.maxByOrNull { volumeByBucket[it] } ?: return null

        var covered = volumeByBucket[pocIdx]
        var lo = pocIdx
        var hi = pocIdx
        val target = totalVol * 0.70
        while (covered < target && (lo > 0 || hi < bucketCount - 1)) {
            val volDown = if (lo > 0) volumeByBucket[lo - 1] else -1.0
            val volUp = if (hi < bucketCount - 1) volumeByBucket[hi + 1] else -1.0
            if (volDown >= volUp) {
                lo--
                covered += volumeByBucket[lo]
            } else {
                hi++
                covered += volumeByBucket[hi]
            }
        }

        fun bucketPrice(idx: Int) = overallLow + bucketSize * BigDecimal(idx)
        return SessionProfile(
            poc = bucketPrice(pocIdx) + bucketSize.divide(BigDecimal(2), 10, RoundingMode.HALF_UP),
            valueAreaHigh = bucketPrice(hi + 1),
            valueAreaLow = bucketPrice(lo),
        )
    }

    private companion object {
        /**
         * Pages of 100 5m candles to walk back before giving up on a session. A full UTC day is
         * 288 candles = 3 pages, plus one to page past midnight and confirm coverage; the rest is
         * headroom for gaps in OKX's history. Runs once a day, so the extra calls are free.
         */
        const val MAX_SESSION_PAGES = 8

        /** Daily VWAP moves with every bar, so refresh it far more often than the 30-min structural levels. */
        val DAILY_VWAP_REFRESH: Duration = Duration.ofMinutes(2)
    }

    private suspend fun get(path: String, query: Map<String, String>): JsonNode = withContext(Dispatchers.IO) {
        val qs = query.entries.joinToString("&") { (k, v) -> "$k=$v" }
        val request = HttpRequest.newBuilder(URI.create("$baseUrl$path?$qs"))
            .timeout(Duration.ofSeconds(10))
            .header("Accept", "application/json")
            .GET()
            .build()
        val response = http.send(request, HttpResponse.BodyHandlers.ofString())
        mapper.readTree(response.body())
    }
}

private fun String.toBigDecimalOrNull(): BigDecimal? = try {
    if (isBlank()) null else BigDecimal(this)
} catch (e: NumberFormatException) {
    null
}
