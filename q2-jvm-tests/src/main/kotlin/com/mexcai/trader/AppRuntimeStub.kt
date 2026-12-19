package com.mexcai.trader

/** Заглушка AppRuntime для JVM-тестів: лише те, що потрібно MarketApiClient (не частина застосунку). */
object AppRuntime {
    @Volatile var exchange: String = ExchangeConfig.MEXC
    val tickers = java.util.concurrent.ConcurrentHashMap<String, TickerSnapshot>()
    fun activeExchange(): String = exchange
    fun getTicker(symbol: String): TickerSnapshot? = tickers[symbol]
}
