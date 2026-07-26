package io.cryptobot.adapter.okx

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.Base64

class OkxApiException(message: String) : Exception(message)

/**
 * Signed OKX REST v5 client. Never logs [apiSecret] or [passphrase] — only the
 * derived, per-request signature is sent, matching OKX's HMAC-SHA256 auth scheme.
 */
class OkxRestClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val apiSecret: String,
    private val passphrase: String,
    private val simulatedTrading: Boolean = false,
) {
    private val http = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(10))
        .build()
    private val mapper = ObjectMapper()
    private val timestampFormatter = DateTimeFormatter
        .ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
        .withZone(ZoneOffset.UTC)

    fun newBody(): ObjectNode = mapper.createObjectNode()

    fun newArray(): ArrayNode = mapper.createArrayNode()

    suspend fun get(path: String, query: Map<String, String> = emptyMap()): JsonNode =
        request("GET", path, query, null)

    suspend fun post(path: String, body: ObjectNode): JsonNode =
        request("POST", path, emptyMap(), mapper.writeValueAsString(body))

    /** Some OKX endpoints (e.g. `/trade/cancel-algos`) take a JSON *array* as the body root, not an object. */
    suspend fun post(path: String, body: ArrayNode): JsonNode =
        request("POST", path, emptyMap(), mapper.writeValueAsString(body))

    private suspend fun request(
        method: String,
        path: String,
        query: Map<String, String>,
        body: String?,
    ): JsonNode = withContext(Dispatchers.IO) {
        val queryString = if (query.isEmpty()) "" else "?" + query.entries.joinToString("&") { (k, v) ->
            "$k=${URLEncoder.encode(v, "UTF-8")}"
        }
        val requestPath = path + queryString
        val timestamp = timestampFormatter.format(Instant.now())
        val payload = body ?: ""
        val prehash = timestamp + method + requestPath + payload
        val signature = sign(prehash)

        val builder = HttpRequest.newBuilder(URI.create(baseUrl + requestPath))
            .timeout(Duration.ofSeconds(10))
            .header("OK-ACCESS-KEY", apiKey)
            .header("OK-ACCESS-SIGN", signature)
            .header("OK-ACCESS-TIMESTAMP", timestamp)
            .header("OK-ACCESS-PASSPHRASE", passphrase)
            .header("Content-Type", "application/json")
        if (simulatedTrading) builder.header("x-simulated-trading", "1")

        val httpRequest = when (method) {
            "GET" -> builder.GET().build()
            "POST" -> builder.POST(HttpRequest.BodyPublishers.ofString(payload)).build()
            else -> error("Unsupported HTTP method: $method")
        }

        val response = http.send(httpRequest, HttpResponse.BodyHandlers.ofString())
        val json = mapper.readTree(response.body())
        val code = json.path("code").asText("")
        if (response.statusCode() != 200 || (code.isNotEmpty() && code != "0")) {
            throw OkxApiException(
                "OKX ${method} ${path} failed: HTTP ${response.statusCode()}, code=$code, " +
                    "msg=${redactCredentials(json.path("msg").asText())}"
            )
        }
        json
    }

    /**
     * Strips credential values out of an OKX error message before it can escape this class.
     *
     * OKX echoes the API key back in some errors — the IP-whitelist rejection (code 50110) quotes
     * it verbatim — and these messages are surfaced straight into the dashboard JSON and the log by
     * OkxAccountController. That would publish a credential to anyone who can see either, which
     * CLAUDE.md invariant 6 forbids. Matching on the known secret values rather than guessing at a
     * pattern keeps this exact instead of best-effort, and the rest of the message (which IP was
     * refused, what to fix) survives intact.
     */
    private fun redactCredentials(message: String): String {
        var cleaned = message
        for (secret in listOf(apiKey, apiSecret, passphrase)) {
            if (secret.isNotBlank()) cleaned = cleaned.replace(secret, "<redacted>")
        }
        return cleaned
    }

    private fun sign(prehash: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(apiSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        return Base64.getEncoder().encodeToString(mac.doFinal(prehash.toByteArray(Charsets.UTF_8)))
    }
}
