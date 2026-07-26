package io.cryptobot.adapter.okx

import com.fasterxml.jackson.databind.ObjectMapper
import io.cryptobot.adapter.paper.PaperMarket
import io.cryptobot.core.domain.Symbol
import io.cryptobot.core.domain.Tick
import io.cryptobot.core.port.MarketDataPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.math.BigDecimal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

/**
 * Polls OKX's public ticker endpoint (no key required) for the last traded price.
 * [instId] overrides the spot BASE-QUOTE mapping — required for futures/SWAP
 * instruments, whose ids (e.g. dated contracts) can't be derived from [Symbol].
 * If [market] is supplied, each tick also updates it so a [PaperExecutionPort]
 * fills paper orders at the real price instead of a simulated one.
 */
class OkxMarketDataPort(
    private val baseUrl: String = "https://www.okx.com",
    private val pollMillis: Long = 5000,
    private val instId: String? = null,
    private val market: PaperMarket? = null,
) : MarketDataPort {

    private val log = LoggerFactory.getLogger(javaClass)
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()
    private val mapper = ObjectMapper()

    override fun stream(symbols: List<Symbol>): Flow<Tick> = flow {
        val symbol = symbols.first()
        val resolvedInstId = instId ?: OkxSymbols.toInstId(symbol)
        while (true) {
            val price = fetchPrice(resolvedInstId)
            if (price != null) {
                market?.price = price
                emit(Tick(symbol, price, Instant.now()))
            }
            delay(pollMillis)
        }
    }

    private suspend fun fetchPrice(instId: String): BigDecimal? = withContext(Dispatchers.IO) {
        try {
            val request = HttpRequest.newBuilder(URI.create("$baseUrl/api/v5/market/ticker?instId=$instId"))
                .timeout(Duration.ofSeconds(10))
                .header("Accept", "application/json")
                .GET()
                .build()
            val response = http.send(request, HttpResponse.BodyHandlers.ofString())
            if (response.statusCode() != 200) {
                log.warn("OKX ticker feed returned HTTP {}", response.statusCode())
                return@withContext null
            }
            val last = mapper.readTree(response.body()).path("data").get(0)?.path("last")?.asText(null)
            last?.toBigDecimal()
        } catch (e: Exception) {
            log.warn("OKX ticker fetch failed: {}", e.message)
            null
        }
    }
}
