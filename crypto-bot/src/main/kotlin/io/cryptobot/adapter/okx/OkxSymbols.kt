package io.cryptobot.adapter.okx

import io.cryptobot.core.domain.Symbol

/** Maps this project's compact symbols (e.g. "BTCUSDT") to OKX's dashed instId ("BTC-USDT"). */
object OkxSymbols {

    private val quoteCurrencies = listOf("USDT", "USDC", "BUSD", "EUR", "USD", "BTC", "ETH")

    fun toInstId(symbol: Symbol): String {
        val value = symbol.value
        if (value.contains("-")) return value
        val quote = quoteCurrencies.firstOrNull { value.endsWith(it) && value.length > it.length }
            ?: error("Cannot map symbol '$value' to an OKX instId — use explicit BASE-QUOTE form (e.g. BTC-USDT)")
        val base = value.removeSuffix(quote)
        return "$base-$quote"
    }

    fun baseCcy(symbol: Symbol): String = toInstId(symbol).substringBefore("-")

    fun quoteCcy(symbol: Symbol): String = toInstId(symbol).substringAfter("-")
}
