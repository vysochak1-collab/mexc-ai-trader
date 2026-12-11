package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MarketApiClient {

    private data class CacheEntry<T>(val data: T, val expiresAt: Long)

    // High-speed In-RAM caches leveraging android:largeHeap="true" (cuts API traffic by ~70%)
    private val klineCache = ConcurrentHashMap<String, CacheEntry<List<Candle>>>()
    private val fundingHistCache = ConcurrentHashMap<String, CacheEntry<List<Double>>>()
    private val obCache = ConcurrentHashMap<String, CacheEntry<Double>>()

    fun cacheSize(): Int = klineCache.size + fundingHistCache.size + obCache.size

    fun clearExpiredCache() {
        val now = System.currentTimeMillis()
        klineCache.entries.removeIf { it.value.expiresAt < now }
        fundingHistCache.entries.removeIf { it.value.expiresAt < now }
        obCache.entries.removeIf { it.value.expiresAt < now }
    }

    fun toMexcSymbol(symbol: String): String {
        val clean = symbol.uppercase(Locale.US).replace("_", "")
        return if (clean.endsWith("USDT")) {
            clean.removeSuffix("USDT") + "_USDT"
        } else clean
    }

    private fun httpGet(urlStr: String, timeoutMs: Int = 9_000, retries: Int = 1): String? {
        var attempt = 0
        while (attempt <= retries) {
            var conn: HttpURLConnection? = null
            try {
                val url = URL(urlStr)
                conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = timeoutMs
                    readTimeout = timeoutMs
                    setRequestProperty("User-Agent", "MexcAiTrader/25.0")
                    setRequestProperty("Accept", "application/json")
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    return BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                }
                if (code == 429 || code == 418) {
                    // Respect exchange rate limit immediately without retrying aggressively
                    return null
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
            attempt++
            if (attempt <= retries) {
                try { Thread.sleep(220L) } catch (_: Exception) {}
            }
        }
        return null
    }

    fun fetchAllTickers(): Map<String, TickerSnapshot> {
        val result = HashMap<String, TickerSnapshot>()
        val mexcRaw = httpGet("https://contract.mexc.com/api/v1/contract/ticker", 10_000, 1)
        if (!mexcRaw.isNullOrBlank()) {
            try {
                val root = JSONObject(mexcRaw)
                val arr = root.optJSONArray("data")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val mSym = item.optString("symbol", "")
                        if (!mSym.endsWith("_USDT")) continue
                        val normSym = mSym.replace("_", "")
                        val lastPrice = item.optDouble("lastPrice", 0.0)
                        if (lastPrice <= 0.0) continue
                        val funding = item.optDouble("fundingRate", 0.0)
                        val holdVol = item.optDouble("holdVol", 0.0)
                        val vol24 = item.optDouble("amount24", item.optDouble("volume24", 0.0))
                        val riseFall = item.optDouble("riseFallRate", 0.0) * 100.0
                        result[normSym] = TickerSnapshot(
                            symbol = normSym,
                            mexcSymbol = mSym,
                            lastPrice = lastPrice,
                            fundingRate = funding,
                            nextFundingTime = estimateNextFundingUtc(),
                            openInterest = holdVol,
                            volume24h = vol24,
                            change24hPct = riseFall
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }

        val binRaw = httpGet("https://fapi.binance.com/fapi/v1/premiumIndex", 8_000, 0)
        if (!binRaw.isNullOrBlank()) {
            try {
                val arr = JSONArray(binRaw)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val sym = item.optString("symbol", "")
                    if (!sym.endsWith("USDT")) continue
                    val mark = item.optDouble("markPrice", 0.0)
                    val funding = item.optDouble("lastFundingRate", 0.0)
                    val nextFt = item.optLong("nextFundingTime", estimateNextFundingUtc())
                    val existing = result[sym]
                    if (existing != null) {
                        result[sym] = existing.copy(nextFundingTime = nextFt)
                    } else if (mark > 0.0) {
                        result[sym] = TickerSnapshot(
                            symbol = sym,
                            mexcSymbol = toMexcSymbol(sym),
                            lastPrice = mark,
                            fundingRate = funding,
                            nextFundingTime = nextFt,
                            openInterest = 0.0,
                            volume24h = 0.0,
                            change24hPct = 0.0
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
        return result
    }

    fun fetchKlines(symbol: String, interval: String, limit: Int = 220, bypassCache: Boolean = false): List<Candle> {
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val cacheKey = "${normSym}_${interval}_${limit}"
        val now = System.currentTimeMillis()
        if (!bypassCache) {
            klineCache[cacheKey]?.let { entry ->
                if (entry.expiresAt > now) return entry.data
            }
        }

        val mexcSym = toMexcSymbol(normSym)
        val mexcInterval = when (interval) {
            "15m" -> "Min15"
            "1h" -> "Min60"
            "4h" -> "Hour4"
            "1d" -> "Day1"
            else -> "Min60"
        }
        val stepSec = when (interval) {
            "15m" -> 900L
            "1h" -> 3600L
            "4h" -> 14400L
            "1d" -> 86400L
            else -> 3600L
        }
        val ttlMs = when (interval) {
            "15m" -> 20_000L
            "1h" -> 42_000L
            "4h" -> 300_000L // 5 min cache for 4H candles
            "1d" -> 900_000L // 15 min cache for 1D candles
            else -> 42_000L
        }

        val nowSec = now / 1000L
        val startSec = nowSec - stepSec * (limit + 5)
        var fetched: List<Candle> = emptyList()

        val mexcUrl = "https://contract.mexc.com/api/v1/contract/kline/$mexcSym?interval=$mexcInterval&start=$startSec&end=$nowSec"
        val mexcRaw = httpGet(mexcUrl, 9_000, 1)
        if (!mexcRaw.isNullOrBlank()) {
            try {
                val root = JSONObject(mexcRaw)
                if (root.optBoolean("success", false)) {
                    val data = root.optJSONObject("data")
                    if (data != null) {
                        val times = data.optJSONArray("time")
                        val opens = data.optJSONArray("open")
                        val highs = data.optJSONArray("high")
                        val lows = data.optJSONArray("low")
                        val closes = data.optJSONArray("close")
                        val vols = data.optJSONArray("vol")
                        if (times != null && opens != null && closes != null && times.length() >= 30) {
                            val list = ArrayList<Candle>(times.length())
                            for (i in 0 until times.length()) {
                                val tSec = times.optLong(i, 0L)
                                val tMs = if (tSec < 10_000_000_000L) tSec * 1000L else tSec
                                list.add(
                                    Candle(
                                        time = tMs,
                                        open = opens.optDouble(i, 0.0),
                                        high = highs?.optDouble(i, 0.0) ?: 0.0,
                                        low = lows?.optDouble(i, 0.0) ?: 0.0,
                                        close = closes.optDouble(i, 0.0),
                                        volume = vols?.optDouble(i, 0.0) ?: 0.0
                                    )
                                )
                            }
                            if (list.isNotEmpty()) {
                                list.sortBy { it.time }
                                fetched = if (list.size > limit) list.takeLast(limit) else list
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        if (fetched.isEmpty()) {
            val binUrl = "https://fapi.binance.com/fapi/v1/klines?symbol=$normSym&interval=$interval&limit=$limit"
            val binRaw = httpGet(binUrl, 9_000, 1)
            if (!binRaw.isNullOrBlank()) {
                try {
                    val arr = JSONArray(binRaw)
                    val list = ArrayList<Candle>(arr.length())
                    for (i in 0 until arr.length()) {
                        val row = arr.optJSONArray(i) ?: continue
                        list.add(
                            Candle(
                                time = row.optLong(0, 0L),
                                open = row.optString(1, "0").toDoubleOrNull() ?: 0.0,
                                high = row.optString(2, "0").toDoubleOrNull() ?: 0.0,
                                low = row.optString(3, "0").toDoubleOrNull() ?: 0.0,
                                close = row.optString(4, "0").toDoubleOrNull() ?: 0.0,
                                volume = row.optString(5, "0").toDoubleOrNull() ?: 0.0
                            )
                        )
                    }
                    if (list.isNotEmpty()) fetched = list
                } catch (_: Exception) {
                }
            }
        }

        if (fetched.isNotEmpty()) {
            if (klineCache.size > 400) clearExpiredCache()
            klineCache[cacheKey] = CacheEntry(fetched, now + ttlMs)
        }
        return fetched
    }

    /**
     * Fetches 30-period historical funding rates (in bps) for TRUE rolling fundingZ30 & fundingDelta.
     * Cached in RAM for 30 minutes per symbol.
     */
    fun fetchFundingHistoryBps(symbol: String): List<Double> {
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val now = System.currentTimeMillis()
        fundingHistCache[normSym]?.let { entry ->
            if (entry.expiresAt > now) return entry.data
        }

        val list = ArrayList<Double>(30)
        val mexcSym = toMexcSymbol(normSym)
        val mexcRaw = httpGet("https://contract.mexc.com/api/v1/contract/funding_rate/history?symbol=$mexcSym&page_num=1&page_size=30", 6_000, 0)
        if (!mexcRaw.isNullOrBlank()) {
            try {
                val root = JSONObject(mexcRaw)
                val arr = root.optJSONObject("data")?.optJSONArray("resultList")
                if (arr != null && arr.length() >= 5) {
                    for (i in arr.length() - 1 downTo 0) {
                        val item = arr.optJSONObject(i) ?: continue
                        list.add(item.optDouble("fundingRate", 0.0) * 10_000.0)
                    }
                }
            } catch (_: Exception) {
            }
        }

        if (list.size < 5) {
            list.clear()
            val binRaw = httpGet("https://fapi.binance.com/fapi/v1/fundingRate?symbol=$normSym&limit=30", 6_000, 0)
            if (!binRaw.isNullOrBlank()) {
                try {
                    val arr = JSONArray(binRaw)
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val fr = item.optString("fundingRate", "0").toDoubleOrNull() ?: 0.0
                        list.add(fr * 10_000.0)
                    }
                } catch (_: Exception) {
                }
            }
        }

        if (list.isNotEmpty()) {
            fundingHistCache[normSym] = CacheEntry(list, now + 1_800_000L) // 30 min RAM cache
        }
        return list
    }

    fun fetchOrderBookImbalance(symbol: String): Double {
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val now = System.currentTimeMillis()
        obCache[normSym]?.let { entry ->
            if (entry.expiresAt > now) return entry.data
        }
        val mexcSym = toMexcSymbol(normSym)
        val raw = httpGet("https://contract.mexc.com/api/v1/contract/depth/$mexcSym?limit=10", 5_000, 0)
        if (!raw.isNullOrBlank()) {
            try {
                val root = JSONObject(raw)
                val data = root.optJSONObject("data")
                if (data != null) {
                    val bids = data.optJSONArray("bids")
                    val asks = data.optJSONArray("asks")
                    var bidVol = 0.0
                    var askVol = 0.0
                    if (bids != null) {
                        for (i in 0 until minOf(10, bids.length())) {
                            val row = bids.optJSONArray(i) ?: continue
                            bidVol += row.optDouble(1, 0.0)
                        }
                    }
                    if (asks != null) {
                        for (i in 0 until minOf(10, asks.length())) {
                            val row = asks.optJSONArray(i) ?: continue
                            askVol += row.optDouble(1, 0.0)
                        }
                    }
                    val tot = bidVol + askVol
                    if (tot > 0.0) {
                        val imb = ((bidVol - askVol) / tot).coerceIn(-1.0, 1.0)
                        obCache[normSym] = CacheEntry(imb, now + 8_000L)
                        return imb
                    }
                }
            } catch (_: Exception) {
            }
        }
        // Seamless fallback: Binance Futures L2 Order Book
        val binRaw = httpGet("https://fapi.binance.com/fapi/v1/depth?symbol=$normSym&limit=10", 5_000, 0)
        if (!binRaw.isNullOrBlank()) {
            try {
                val root = JSONObject(binRaw)
                val bids = root.optJSONArray("bids")
                val asks = root.optJSONArray("asks")
                var bidVol = 0.0
                var askVol = 0.0
                if (bids != null) {
                    for (i in 0 until minOf(10, bids.length())) {
                        val row = bids.optJSONArray(i) ?: continue
                        bidVol += row.optString(1, "0").toDoubleOrNull() ?: 0.0
                    }
                }
                if (asks != null) {
                    for (i in 0 until minOf(10, asks.length())) {
                        val row = asks.optJSONArray(i) ?: continue
                        askVol += row.optString(1, "0").toDoubleOrNull() ?: 0.0
                    }
                }
                val tot = bidVol + askVol
                if (tot > 0.0) {
                    val imb = ((bidVol - askVol) / tot).coerceIn(-1.0, 1.0)
                    obCache[normSym] = CacheEntry(imb, now + 8_000L)
                    return imb
                }
            } catch (_: Exception) {
            }
        }
        return 0.0
    }

    fun fetchLiveTicker(symbol: String): TickerSnapshot? {
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val mexcSym = toMexcSymbol(normSym)
        val mexcRaw = httpGet("https://contract.mexc.com/api/v1/contract/ticker?symbol=$mexcSym", 5_000, 0)
        if (!mexcRaw.isNullOrBlank()) {
            try {
                val root = JSONObject(mexcRaw)
                val item = root.optJSONObject("data")
                if (item != null) {
                    val lastPrice = item.optDouble("lastPrice", 0.0)
                    if (lastPrice > 0.0) {
                        return TickerSnapshot(
                            symbol = normSym,
                            mexcSymbol = mexcSym,
                            lastPrice = lastPrice,
                            fundingRate = item.optDouble("fundingRate", 0.0),
                            nextFundingTime = estimateNextFundingUtc(),
                            openInterest = item.optDouble("holdVol", 0.0),
                            volume24h = item.optDouble("amount24", item.optDouble("volume24", 0.0)),
                            change24hPct = item.optDouble("riseFallRate", 0.0) * 100.0
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
        val binRaw = httpGet("https://fapi.binance.com/fapi/v1/ticker/24hr?symbol=$normSym", 5_000, 0)
        if (!binRaw.isNullOrBlank()) {
            try {
                val obj = JSONObject(binRaw)
                val px = obj.optString("lastPrice", "0").toDoubleOrNull() ?: 0.0
                val chg = obj.optString("priceChangePercent", "0").toDoubleOrNull() ?: 0.0
                val vol24 = obj.optString("quoteVolume", "0").toDoubleOrNull() ?: 0.0
                if (px > 0.0) {
                    return TickerSnapshot(
                        symbol = normSym,
                        mexcSymbol = mexcSym,
                        lastPrice = px,
                        fundingRate = 0.0,
                        nextFundingTime = estimateNextFundingUtc(),
                        openInterest = 0.0,
                        volume24h = vol24,
                        change24hPct = chg
                    )
                }
            } catch (_: Exception) {
            }
        }
        return null
    }

    private fun estimateNextFundingUtc(): Long {
        val now = System.currentTimeMillis()
        val eightHours = 8L * 3600L * 1000L
        return ((now / eightHours) + 1L) * eightHours
    }
}
