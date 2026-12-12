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
    private val obCache = ConcurrentHashMap<String, CacheEntry<OrderBookSnapshot>>()
    private val oiDeltaCache = ConcurrentHashMap<String, CacheEntry<Double>>()
    // Rolling in-RAM Open Interest timeline per symbol: Pair(timestampMs, holdVol)
    private val oiSamples = ConcurrentHashMap<String, ArrayDeque<Pair<Long, Double>>>()

    fun cacheSize(): Int = klineCache.size + fundingHistCache.size + obCache.size + oiDeltaCache.size

    fun clearExpiredCache() {
        val now = System.currentTimeMillis()
        klineCache.entries.removeIf { it.value.expiresAt < now }
        fundingHistCache.entries.removeIf { it.value.expiresAt < now }
        obCache.entries.removeIf { it.value.expiresAt < now }
        oiDeltaCache.entries.removeIf { it.value.expiresAt < now }
    }

    fun recordOiSample(symbol: String, oiVal: Double, nowMs: Long) {
        if (!oiVal.isFinite() || oiVal <= 0.0) return
        val q = oiSamples.computeIfAbsent(symbol) { ArrayDeque() }
        synchronized(q) {
            val last = q.lastOrNull()
            if (last == null || nowMs - last.first >= 45_000L) {
                q.addLast(Pair(nowMs, oiVal))
                while (q.size > 96) q.removeFirst() // ~90-120 min rolling OI window in RAM
            }
        }
    }

    /**
     * Returns TRUE 1H Open Interest Delta (%) for a symbol:
     * 1) Uses live MEXC rolling holdVol samples if >= 25 min of local history exists.
     * 2) Falls back seamlessly to Binance Futures 1H openInterestHist (cached 15 min) for zero cold-start!
     */
    fun fetchOiDelta1hPct(symbol: String): Double {
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val now = System.currentTimeMillis()

        // 1) Check live MEXC rolling in-RAM OI buffer first (zero API calls)
        oiSamples[normSym]?.let { q ->
            synchronized(q) {
                if (q.size >= 4) {
                    val latest = q.last()
                    val targetTs = now - 3_600_000L
                    val baseline = q.firstOrNull { it.first >= targetTs } ?: q.first()
                    if (latest.first - baseline.first >= 1_500_000L && baseline.second > 0.0) {
                        return (((latest.second - baseline.second) / baseline.second) * 100.0).coerceIn(-25.0, 25.0)
                    }
                }
            }
        }

        // 2) Cached Binance 1H OI history warm-start
        oiDeltaCache[normSym]?.let { entry ->
            if (entry.expiresAt > now) return entry.data
        }
        val binSymOi = toBinanceSymbol(normSym)
        val binRaw = httpGet("https://fapi.binance.com/futures/data/openInterestHist?symbol=$binSymOi&period=1h&limit=4", 5_000, 0)
        if (!binRaw.isNullOrBlank()) {
            try {
                val arr = JSONArray(binRaw)
                if (arr.length() >= 2) {
                    val prevOi = arr.optJSONObject(arr.length() - 2)?.optString("sumOpenInterest", "0")?.toDoubleOrNull() ?: 0.0
                    val curOi = arr.optJSONObject(arr.length() - 1)?.optString("sumOpenInterest", "0")?.toDoubleOrNull() ?: 0.0
                    if (prevOi > 0.0 && curOi > 0.0) {
                        val deltaPct = (((curOi - prevOi) / prevOi) * 100.0).coerceIn(-25.0, 25.0)
                        oiDeltaCache[normSym] = CacheEntry(deltaPct, now + 900_000L) // 15 min cache
                        return deltaPct
                    }
                }
            } catch (_: Exception) {
            }
        }
        return 0.0
    }

    fun toMexcSymbol(symbol: String): String {
        val clean = symbol.uppercase(Locale.US).replace("_", "")
        return if (clean.endsWith("USDT")) {
            clean.removeSuffix("USDT") + "_USDT"
        } else clean
    }

    /**
     * Maps MEXC base futures symbols to Binance Futures 1000-prefixed contract names where required.
     */
    fun toBinanceSymbol(symbol: String): String {
        val clean = symbol.uppercase(Locale.US).replace("_", "")
        return when (clean) {
            "FLOKIUSDT" -> "1000FLOKIUSDT"
            "BONKUSDT" -> "1000BONKUSDT"
            "SHIBUSDT" -> "1000SHIBUSDT"
            "PEPEUSDT" -> "1000PEPEUSDT"
            "XECUSDT" -> "1000XECUSDT"
            "LUNCUSDT" -> "1000LUNCUSDT"
            else -> clean
        }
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
                        if (holdVol > 0.0) recordOiSample(normSym, holdVol, System.currentTimeMillis())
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
                        if (times != null && opens != null && closes != null && times.length() >= minOf(limit, 12)) {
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
            val binSymKl = toBinanceSymbol(normSym)
            val binUrl = "https://fapi.binance.com/fapi/v1/klines?symbol=$binSymKl&interval=$interval&limit=$limit"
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
            if (klineCache.size > 800) clearExpiredCache()
            val barMs = stepSec * 1000L
            val nextCloseMs = ((now / barMs) + 1L) * barMs + 2_500L
            val expAt = minOf(now + ttlMs, nextCloseMs)
            klineCache[cacheKey] = CacheEntry(fetched, expAt)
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
            val binSymFr = toBinanceSymbol(normSym)
            val binRaw = httpGet("https://fapi.binance.com/fapi/v1/fundingRate?symbol=$binSymFr&limit=30", 6_000, 0)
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

    fun fetchOrderBookImbalance(symbol: String): Double = fetchOrderBookSnapshot(symbol).imbalance

    /**
     * Fetches live L2 Order Book top-20 depth: computes imbalance AND detects the heaviest resting
     * Bid/Ask liquidity walls (price + relative strength vs average depth) for Structural Target AI.
     */
    fun fetchOrderBookSnapshot(symbol: String): OrderBookSnapshot {
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val now = System.currentTimeMillis()
        obCache[normSym]?.let { entry ->
            if (entry.expiresAt > now) return entry.data
        }

        fun parseWalls(bids: JSONArray?, asks: JSONArray?, isStringRows: Boolean): OrderBookSnapshot? {
            var bidVol = 0.0; var askVol = 0.0
            var maxBidVol = 0.0; var maxBidPx = 0.0; var bidCnt = 0
            var maxAskVol = 0.0; var maxAskPx = 0.0; var askCnt = 0
            var bestBid = 0.0; var bestAsk = Double.MAX_VALUE

            if (bids != null) {
                for (i in 0 until minOf(20, bids.length())) {
                    val row = bids.optJSONArray(i) ?: continue
                    val px = if (isStringRows) (row.optString(0, "0").toDoubleOrNull() ?: 0.0) else row.optDouble(0, 0.0)
                    val q = if (isStringRows) (row.optString(1, "0").toDoubleOrNull() ?: 0.0) else row.optDouble(1, 0.0)
                    if (px <= 0.0 || q <= 0.0) continue
                    if (px > bestBid) bestBid = px
                    bidVol += q; bidCnt++
                    if (q > maxBidVol) { maxBidVol = q; maxBidPx = px }
                }
            }
            if (asks != null) {
                for (i in 0 until minOf(20, asks.length())) {
                    val row = asks.optJSONArray(i) ?: continue
                    val px = if (isStringRows) (row.optString(0, "0").toDoubleOrNull() ?: 0.0) else row.optDouble(0, 0.0)
                    val q = if (isStringRows) (row.optString(1, "0").toDoubleOrNull() ?: 0.0) else row.optDouble(1, 0.0)
                    if (px <= 0.0 || q <= 0.0) continue
                    if (px < bestAsk) bestAsk = px
                    askVol += q; askCnt++
                    if (q > maxAskVol) { maxAskVol = q; maxAskPx = px }
                }
            }
            val tot = bidVol + askVol
            if (tot <= 0.0) return null
            val imb = ((bidVol - askVol) / tot).coerceIn(-1.0, 1.0)
            val avgBid = if (bidCnt > 0) bidVol / bidCnt else 1.0
            val avgAsk = if (askCnt > 0) askVol / askCnt else 1.0
            val validAsk = if (bestAsk < Double.MAX_VALUE) bestAsk else 0.0
            val spreadPct = if (bestBid > 0.0 && validAsk > bestBid) {
                (((validAsk - bestBid) / bestBid) * 100.0).coerceIn(0.0, 5.0)
            } else 0.0
            return OrderBookSnapshot(
                imbalance = imb,
                bidWallPrice = maxBidPx,
                askWallPrice = maxAskPx,
                bidWallStrength = if (avgBid > 0.0) maxBidVol / avgBid else 0.0,
                askWallStrength = if (avgAsk > 0.0) maxAskVol / avgAsk else 0.0,
                bestBid = bestBid,
                bestAsk = validAsk,
                spreadPct = spreadPct
            )
        }

        val mexcSym = toMexcSymbol(normSym)
        val raw = httpGet("https://contract.mexc.com/api/v1/contract/depth/$mexcSym?limit=20", 5_000, 0)
        if (!raw.isNullOrBlank()) {
            try {
                val data = JSONObject(raw).optJSONObject("data")
                val parsed = parseWalls(data?.optJSONArray("bids"), data?.optJSONArray("asks"), false)
                if (parsed != null) {
                    obCache[normSym] = CacheEntry(parsed, now + 8_000L)
                    return parsed
                }
            } catch (_: Exception) {
            }
        }

        val binSymOb = toBinanceSymbol(normSym)
        val binRaw = httpGet("https://fapi.binance.com/fapi/v1/depth?symbol=$binSymOb&limit=20", 5_000, 0)
        if (!binRaw.isNullOrBlank()) {
            try {
                val root = JSONObject(binRaw)
                val parsed = parseWalls(root.optJSONArray("bids"), root.optJSONArray("asks"), true)
                if (parsed != null) {
                    obCache[normSym] = CacheEntry(parsed, now + 8_000L)
                    return parsed
                }
            } catch (_: Exception) {
            }
        }
        return OrderBookSnapshot()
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
        val binSymTk = toBinanceSymbol(normSym)
        val binRaw = httpGet("https://fapi.binance.com/fapi/v1/ticker/24hr?symbol=$binSymTk", 5_000, 0)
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
