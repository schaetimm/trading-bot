package io.cryptobot.adapter.macro

import io.cryptobot.core.domain.M2Observation
import io.cryptobot.core.port.MacroLiquidityPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.LocalDate

/**
 * A live [MacroLiquidityPort] backed by FRED (Federal Reserve Bank of St. Louis).
 *
 * Uses FRED's public **`fredgraph.csv`** download, which needs **no API key** — the
 * same endpoint that serves the website's own charts. Default series is
 * [seriesId] = `WM2NS` (US M2, weekly, not seasonally adjusted); US M2 is the
 * dominant driver of the "global M2 liquidity" overlay (adding EU/CN/JP shifts
 * levels but not the long-horizon direction — see the analysis in the dashboard).
 *
 * No secret is read or logged here (invariant 6 in CLAUDE.md). Network failures are
 * not swallowed — they propagate to [LiquidityBiasProvider], which keeps the last
 * good bias so a FRED hiccup never distorts or stalls the trading pipeline.
 *
 * To use a real, higher-frequency global composite, implement another
 * [MacroLiquidityPort] and swap the bean in `BotConfig`; nothing else changes.
 */
class FredM2DataPort(
    private val seriesId: String = "WM2NS",
    private val baseUrl: String = "https://fred.stlouisfed.org",
    private val http: HttpClient = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build(),
) : MacroLiquidityPort {

    private val log = LoggerFactory.getLogger(javaClass)

    override suspend fun m2Series(): List<M2Observation> = withContext(Dispatchers.IO) {
        val url = "$baseUrl/graph/fredgraph.csv?id=$seriesId"
        val req = HttpRequest.newBuilder(URI.create(url))
            .timeout(Duration.ofSeconds(20))
            .header("Accept", "text/csv")
            .GET()
            .build()
        val resp = http.send(req, HttpResponse.BodyHandlers.ofString())
        require(resp.statusCode() == 200) { "FRED returned HTTP ${resp.statusCode()} for series $seriesId" }
        val series = parseCsv(resp.body())
        log.info("FRED {}: fetched {} observations, latest {}", seriesId, series.size, series.lastOrNull()?.date)
        series
    }

    companion object {
        /**
         * Parse a FRED `fredgraph.csv` body into observations, oldest→newest.
         * Format is `observation_date,<SERIES_ID>` then `YYYY-MM-DD,<value>` rows;
         * missing values are the literal `.` and are skipped (not read as zero).
         */
        fun parseCsv(body: String): List<M2Observation> =
            body.lineSequence()
                .drop(1) // header row
                .mapNotNull { line ->
                    val cols = line.split(',')
                    if (cols.size < 2) return@mapNotNull null
                    val raw = cols[1].trim()
                    if (raw.isEmpty() || raw == ".") return@mapNotNull null
                    val date = runCatching { LocalDate.parse(cols[0].trim()) }.getOrNull() ?: return@mapNotNull null
                    val value = raw.toBigDecimalOrNull() ?: return@mapNotNull null
                    M2Observation(date, value)
                }
                .sortedBy { it.date }
                .toList()

        private fun String.toBigDecimalOrNull(): BigDecimal? = runCatching { BigDecimal(this) }.getOrNull()
    }
}
