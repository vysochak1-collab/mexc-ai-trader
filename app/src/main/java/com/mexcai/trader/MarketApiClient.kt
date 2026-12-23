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

    private val klineCache = ConcurrentHashMap<String, CacheEntry<List<Candle>>>()
    private val fundingHistCache = ConcurrentHashMap<String, CacheEntry<List<Double>>>()
    private val obCache = ConcurrentHashMap<String, CacheEntry<OrderBookSnapshot>>()
    private val oiDeltaCache = ConcurrentHashMap<String, CacheEntry<Double>>()
    private val oiSamples = ConcurrentHashMap<String, ArrayDeque<Pair<Long, Double>>>()

    fun cacheSize(): Int = klineCache.size + fundingHistCache.size + obCache.size + oiDeltaCache.size

    fun clearAllCaches() {
        klineCache.clear()
        fundingHistCache.clear()
        obCache.clear()
        oiDeltaCache.clear()
        oiSamples.clear()
    }

    fun clearExpiredCache() {
        val now = System.currentTimeMillis()
        klineCache.entries.removeIf { it.value.expiresAt < now }
        fundingHistCache.entries.removeIf { it.value.expiresAt < now }
        obCache.entries.removeIf { it.value.expiresAt < now }
        oiDeltaCache.entries.removeIf { it.value.expiresAt < now }
    }

    fun recordOiSample(symbol: String, oiVal: Double, nowMs: Long, exchange: String = AppRuntime.activeExchange()) {
        if (!oiVal.isFinite() || oiVal <= 0.0) return
        val key = "${ExchangeConfig.normalize(exchange)}_${symbol.uppercase(Locale.US).replace("_", "")}"
        val q = oiSamples.computeIfAbsent(key) { ArrayDeque() }
        synchronized(q) {
            val last = q.lastOrNull()
            if (last == null || nowMs - last.first >= 45_000L) {
                q.addLast(Pair(nowMs, oiVal))
                while (q.size > 96) q.removeFirst()
            }
        }
    }

    /**
     * Prevents 1000x price corruption when a non-1000 symbol (e.g. MEXC FLOKIUSDT ~0.00015)
     * falls back to a 1000-prefixed contract (Binance/Bybit 1000FLOKIUSDT ~0.15), or vice versa.
     */
    private fun contractPriceScale(requestedSym: String, providerSym: String): Double {
        val req1000 = requestedSym.uppercase(Locale.US).startsWith("1000")
        val prv1000 = providerSym.uppercase(Locale.US).startsWith("1000")
        return when {
            !req1000 && prv1000 -> 1000.0
            req1000 && !prv1000 -> 0.001
            else -> 1.0
        }
    }

    private fun scaleCandles(list: List<Candle>, divisor: Double): List<Candle> {
        if (divisor == 1.0 || list.isEmpty()) return list
        return list.map { c ->
            Candle(
                time = c.time,
                open = c.open / divisor,
                high = c.high / divisor,
                low = c.low / divisor,
                close = c.close / divisor,
                volume = c.volume * divisor
            )
        }
    }

    private fun scaleOrderBook(ob: OrderBookSnapshot, divisor: Double): OrderBookSnapshot {
        if (divisor == 1.0) return ob
        return ob.copy(
            bidWallPrice = ob.bidWallPrice / divisor,
            askWallPrice = ob.askWallPrice / divisor,
            bestBid = ob.bestBid / divisor,
            bestAsk = ob.bestAsk / divisor
        )
    }

    fun toMexcSymbol(symbol: String): String = ExchangeConfig.toMexcPair(symbol)

    fun toBinanceSymbol(symbol: String): String = ExchangeConfig.toLinearContractSymbol(symbol)

    fun toBybitSymbol(symbol: String): String = ExchangeConfig.toLinearContractSymbol(symbol)

    fun toExchangePair(symbol: String, exchange: String = AppRuntime.activeExchange()): String =
        ExchangeConfig.formatPairSymbol(exchange, symbol)

    fun fetchOiDelta1hPct(symbol: String, exchange: String = AppRuntime.activeExchange()): Double {
        val ex = ExchangeConfig.normalize(exchange)
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val now = System.currentTimeMillis()
        val key = "${ex}_${normSym}"

        oiSamples[key]?.let { q ->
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

        oiDeltaCache[key]?.let { entry ->
            if (entry.expiresAt > now) return entry.data
        }

        if (ex == ExchangeConfig.BYBIT) {
            val bySym = toBybitSymbol(normSym)
            val raw = httpGet("https://api.bybit.com/v5/market/open-interest?category=linear&symbol=$bySym&intervalTime=1h&limit=4", 5_000, 0)
            if (!raw.isNullOrBlank()) {
                try {
                    val root = JSONObject(raw)
                    val arr = root.optJSONObject("result")?.optJSONArray("list")
                    if (arr != null && arr.length() >= 2) {
                        val curOi = arr.optJSONObject(0)?.optString("openInterest", "0")?.toDoubleOrNull() ?: 0.0
                        val prevOi = arr.optJSONObject(1)?.optString("openInterest", "0")?.toDoubleOrNull() ?: 0.0
                        if (prevOi > 0.0 && curOi > 0.0) {
                            val deltaPct = (((curOi - prevOi) / prevOi) * 100.0).coerceIn(-25.0, 25.0)
                            oiDeltaCache[key] = CacheEntry(deltaPct, now + 900_000L)
                            return deltaPct
                        }
                    }
                } catch (_: Exception) {
                }
            }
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
                        oiDeltaCache[key] = CacheEntry(deltaPct, now + 900_000L)
                        return deltaPct
                    }
                }
            } catch (_: Exception) {
            }
        }
        return 0.0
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
                    setRequestProperty("User-Agent", "MexcAiTrader/${BuildConfig.VERSION_NAME}")
                    setRequestProperty("Accept", "application/json")
                }
                val code = conn.responseCode
                if (code in 200..299) {
                    return BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
                }
                if (code == 429 || code == 418) return null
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


    @Volatile private var lastTradFiCatalogSyncMs: Long = 0L
    @Volatile private var mexcFundingCycles: Map<String, Int> = emptyMap()

    /**
     * Dynamically fetches MEXC Futures contract/detail catalog (cached 6h) and extracts every
     * TradFi / Stock / ETF / Commodity / Index / Forex contract via conceptPlate so new listings
     * are automatically blocked without relying on a stale static list!
     */
    fun syncMexcTradFiCatalog(force: Boolean = false): Int {
        val now = System.currentTimeMillis()
        if (!force && lastTradFiCatalogSyncMs > 0L && (now - lastTradFiCatalogSyncMs) < 6L * 3600L * 1000L) {
            return AssetFilter.dynamicTradFiCount()
        }
        val raw = httpGet("https://contract.mexc.com/api/v1/contract/detail", 12_000, 1)
            ?: return AssetFilter.dynamicTradFiCount()
        return try {
            val root = JSONObject(raw)
            val arr = root.optJSONArray("data") ?: return AssetFilter.dynamicTradFiCount()
            val found = HashSet<String>()
            val cycles = HashMap<String, Int>()
            val mkFees = HashMap<String, Double>()
            val tkFees = HashMap<String, Double>()
            val tradfiKeywords = listOf("tradfi", "stock", "equit", "etf", "commodit", "forex", "metal", "index", "pre-ipo", "pre_ipo")
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val mSym = item.optString("symbol", "")
                if (!mSym.endsWith("_USDT")) continue
                val normSym = mSym.replace("_", "").uppercase(Locale.US)
                val cyc = item.optInt("collectCycle", item.optInt("fundingInterval", 0))
                if (cyc in 1..24) cycles[normSym] = cyc
                val mkRate = item.optDouble("makerFeeRate", Double.NaN)
                if (mkRate.isFinite() && mkRate in 0.0..0.002) mkFees[normSym] = mkRate
                val tkRate = item.optDouble("takerFeeRate", Double.NaN)
                if (tkRate.isFinite() && tkRate in 0.0..0.002) tkFees[normSym] = tkRate
                if (normSym == "SPXUSDT") continue // SPX6900 crypto token
                val platesSb = StringBuilder()
                val cpArr = item.optJSONArray("conceptPlate")
                if (cpArr != null) {
                    for (j in 0 until cpArr.length()) {
                        platesSb.append(cpArr.optString(j, "")).append(' ')
                    }
                } else {
                    platesSb.append(item.optString("conceptPlate", ""))
                }
                val plateLower = platesSb.toString().lowercase(Locale.US)
                if (tradfiKeywords.any { plateLower.contains(it) }) {
                    found.add(normSym)
                }
            }
            if (found.isNotEmpty()) {
                AssetFilter.updateDynamicTradFi(found)
            }
            // v28.12: contract/detail no longer carries the funding interval, so every coin counted as 8h although
            // almost half of the liquid ones settle every 4h or 1h. The funding_rate list has the real interval.
            fetchMexcFundingCycles()?.let { cycles.putAll(it) }
            if (cycles.isNotEmpty()) {
                mexcFundingCycles = cycles
            }
            if (mkFees.isNotEmpty() || tkFees.isNotEmpty()) {
                ExchangeConfig.updateMexcContractFees(mkFees, tkFees)
            }
            // Without the funding intervals the whole sync is repeated in 10 minutes, not in 6 hours
            lastTradFiCatalogSyncMs = if (mexcFundingCycles.isEmpty()) now - 6L * 3600L * 1000L + 600_000L else now
            AssetFilter.dynamicTradFiCount()
        } catch (_: Exception) {
            AssetFilter.dynamicTradFiCount()
        }
    }

    /** Funding interval in hours for every MEXC contract, null when the request failed. */
    private fun fetchMexcFundingCycles(): Map<String, Int>? {
        val raw = httpGet("https://contract.mexc.com/api/v1/contract/funding_rate", 10_000, 1) ?: return null
        return try {
            val arr = JSONObject(raw).optJSONArray("data") ?: return null
            val out = HashMap<String, Int>(arr.length() * 2)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val cyc = item.optInt("collectCycle", 0)
                if (cyc in 1..24) out[item.optString("symbol", "").replace("_", "").uppercase(Locale.US)] = cyc
            }
            out.ifEmpty { null }
        } catch (_: Exception) {
            null
        }
    }

    fun fetchAllTickers(exchange: String = AppRuntime.activeExchange()): Map<String, TickerSnapshot> {
        return when (ExchangeConfig.normalize(exchange)) {
            ExchangeConfig.BYBIT -> fetchAllBybitTickers()
            ExchangeConfig.BINANCE -> fetchAllBinanceTickers()
            else -> fetchAllMexcTickers()
        }
    }

    private fun fetchAllMexcTickers(): Map<String, TickerSnapshot> {
        val result = HashMap<String, TickerSnapshot>()
        val now = System.currentTimeMillis()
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
                        val vol24 = item.optDouble("amount24", 0.0) // USDT; "volume24" is in contracts, not comparable
                        val riseFall = item.optDouble("riseFallRate", 0.0) * 100.0
                        if (holdVol > 0.0) recordOiSample(normSym, holdVol, now, ExchangeConfig.MEXC)
                        val cycH = item.optInt("collectCycle", 0).takeIf { it in 1..24 } ?: (mexcFundingCycles[normSym] ?: 8)
                        result[normSym] = TickerSnapshot(
                            symbol = normSym,
                            mexcSymbol = mSym,
                            lastPrice = lastPrice,
                            fundingRate = funding,
                            nextFundingTime = estimateNextFundingUtc(cycH),
                            openInterest = holdVol,
                            volume24h = vol24,
                            change24hPct = riseFall,
                            fundingCycleHours = cycH
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }

        return result
    }

    private fun fetchAllBybitTickers(): Map<String, TickerSnapshot> {
        val result = HashMap<String, TickerSnapshot>()
        val now = System.currentTimeMillis()
        val raw = httpGet("https://api.bybit.com/v5/market/tickers?category=linear", 10_000, 1)
        if (!raw.isNullOrBlank()) {
            try {
                val root = JSONObject(raw)
                val arr = root.optJSONObject("result")?.optJSONArray("list")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val item = arr.optJSONObject(i) ?: continue
                        val sym = item.optString("symbol", "").uppercase(Locale.US)
                        if (!sym.endsWith("USDT") || sym.contains("-") || sym.contains("_")) continue
                        val lastPrice = item.optString("lastPrice", "0").toDoubleOrNull() ?: 0.0
                        if (lastPrice <= 0.0) continue
                        val funding = item.optString("fundingRate", "0").toDoubleOrNull() ?: 0.0
                        val nextFt = item.optString("nextFundingTime", "0").toLongOrNull()?.takeIf { it > 0L }
                            ?: estimateNextFundingUtc()
                        val oi = item.optString("openInterest", "0").toDoubleOrNull() ?: 0.0
                        val vol24 = item.optString("turnover24h", "0").toDoubleOrNull() ?: 0.0
                        val chgPct = (item.optString("price24hPcnt", "0").toDoubleOrNull() ?: 0.0) * 100.0
                        if (oi > 0.0) recordOiSample(sym, oi, now, ExchangeConfig.BYBIT)
                        val bybCyc = item.optString("fundingIntervalHour", "8").toIntOrNull()?.coerceIn(1, 24) ?: 8
                        result[sym] = TickerSnapshot(
                            symbol = sym,
                            mexcSymbol = sym,
                            lastPrice = lastPrice,
                            fundingRate = funding,
                            nextFundingTime = nextFt,
                            openInterest = oi,
                            volume24h = vol24,
                            change24hPct = chgPct,
                            fundingCycleHours = bybCyc
                        )
                    }
                }
            } catch (_: Exception) {
            }
        }
        return result
    }

    private fun fetchAllBinanceTickers(): Map<String, TickerSnapshot> {
        val result = HashMap<String, TickerSnapshot>()
        val tkRaw = httpGet("https://fapi.binance.com/fapi/v1/ticker/24hr", 10_000, 1)
        if (!tkRaw.isNullOrBlank()) {
            try {
                val arr = JSONArray(tkRaw)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val sym = item.optString("symbol", "").uppercase(Locale.US)
                    if (!sym.endsWith("USDT") || sym.contains("-") || sym.contains("_")) continue
                    val lastPrice = item.optString("lastPrice", "0").toDoubleOrNull() ?: 0.0
                    if (lastPrice <= 0.0) continue
                    val vol24 = item.optString("quoteVolume", "0").toDoubleOrNull() ?: 0.0
                    val chgPct = item.optString("priceChangePercent", "0").toDoubleOrNull() ?: 0.0
                    result[sym] = TickerSnapshot(
                        symbol = sym,
                        mexcSymbol = sym,
                        lastPrice = lastPrice,
                        fundingRate = 0.0,
                        nextFundingTime = estimateNextFundingUtc(),
                        openInterest = 0.0,
                        volume24h = vol24,
                        change24hPct = chgPct
                    )
                }
            } catch (_: Exception) {
            }
        }

        val premRaw = httpGet("https://fapi.binance.com/fapi/v1/premiumIndex", 8_000, 1)
        if (!premRaw.isNullOrBlank()) {
            try {
                val arr = JSONArray(premRaw)
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    val sym = item.optString("symbol", "").uppercase(Locale.US)
                    if (!sym.endsWith("USDT") || sym.contains("-") || sym.contains("_")) continue
                    val mark = item.optString("markPrice", "0").toDoubleOrNull() ?: 0.0
                    val funding = item.optString("lastFundingRate", "0").toDoubleOrNull() ?: 0.0
                    val nextFt = item.optLong("nextFundingTime", estimateNextFundingUtc())
                    val existing = result[sym]
                    if (existing != null) {
                        result[sym] = existing.copy(fundingRate = funding, nextFundingTime = nextFt)
                    } else if (mark > 0.0) {
                        result[sym] = TickerSnapshot(
                            symbol = sym,
                            mexcSymbol = sym,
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

    fun fetchKlines(
        symbol: String,
        interval: String,
        limit: Int = 220,
        bypassCache: Boolean = false,
        exchange: String = AppRuntime.activeExchange()
    ): List<Candle> {
        val ex = ExchangeConfig.normalize(exchange)
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val cacheKey = "${ex}_${normSym}_${interval}_${limit}"
        val now = System.currentTimeMillis()
        if (!bypassCache) {
            klineCache[cacheKey]?.let { entry ->
                if (entry.expiresAt > now) return entry.data
            }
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
            "1h" -> 120_000L
            "4h" -> 600_000L
            "1d" -> 900_000L
            else -> 42_000L
        }

        var fetched: List<Candle> = when (ex) {
            ExchangeConfig.BYBIT -> fetchBybitKlines(normSym, interval, limit)
            ExchangeConfig.BINANCE -> fetchBinanceKlines(normSym, interval, limit)
            else -> fetchMexcKlines(normSym, interval, limit, stepSec, now)
        }

        if (fetched.isEmpty()) {
            fetched = when (ex) {
                ExchangeConfig.MEXC -> fetchBinanceKlines(normSym, interval, limit)
                ExchangeConfig.BYBIT -> fetchBinanceKlines(normSym, interval, limit)
                else -> fetchBybitKlines(normSym, interval, limit)
            }
        }

        if (fetched.isNotEmpty()) {
            if (klineCache.size > 1600) clearExpiredCache()
            val barMs = stepSec * 1000L
            val nextCloseMs = ((now / barMs) + 1L) * barMs + 2_500L
            val expAt = minOf(now + ttlMs, nextCloseMs)
            klineCache[cacheKey] = CacheEntry(fetched, expAt)
        }
        return fetched
    }

    private fun fetchMexcKlines(normSym: String, interval: String, limit: Int, stepSec: Long, now: Long): List<Candle> {
        val mexcSym = toMexcSymbol(normSym)
        val mexcInterval = when (interval) {
            "15m" -> "Min15"
            "1h" -> "Min60"
            "4h" -> "Hour4"
            "1d" -> "Day1"
            else -> "Min60"
        }
        val safeLim = limit.coerceIn(1, 1500)
        val nowSec = now / 1000L
        val startSec = nowSec - stepSec * (safeLim + 5)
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
                                return if (list.size > limit) list.takeLast(limit) else list
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    private fun fetchBybitKlines(normSym: String, interval: String, limit: Int): List<Candle> {
        val bySym = toBybitSymbol(normSym)
        val byInt = when (interval) {
            "15m" -> "15"
            "1h" -> "60"
            "4h" -> "240"
            "1d" -> "D"
            else -> "60"
        }
        val lim = limit.coerceIn(20, 1000)
        val url = "https://api.bybit.com/v5/market/kline?category=linear&symbol=$bySym&interval=$byInt&limit=$lim"
        val raw = httpGet(url, 9_000, 1)
        if (!raw.isNullOrBlank()) {
            try {
                val root = JSONObject(raw)
                val arr = root.optJSONObject("result")?.optJSONArray("list")
                if (arr != null && arr.length() >= 5) {
                    val list = ArrayList<Candle>(arr.length())
                    for (i in 0 until arr.length()) {
                        val row = arr.optJSONArray(i) ?: continue
                        val tMs = row.optString(0, "0").toLongOrNull() ?: 0L
                        val o = row.optString(1, "0").toDoubleOrNull() ?: 0.0
                        val h = row.optString(2, "0").toDoubleOrNull() ?: 0.0
                        val l = row.optString(3, "0").toDoubleOrNull() ?: 0.0
                        val c = row.optString(4, "0").toDoubleOrNull() ?: 0.0
                        val v = row.optString(5, "0").toDoubleOrNull() ?: 0.0
                        if (tMs > 0L && c > 0.0) list.add(Candle(tMs, o, h, l, c, v))
                    }
                    if (list.isNotEmpty()) {
                        list.sortBy { it.time }
                        return scaleCandles(list, contractPriceScale(normSym, bySym))
                    }
                }
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    private fun fetchBinanceKlines(normSym: String, interval: String, limit: Int): List<Candle> {
        val binSymKl = toBinanceSymbol(normSym)
        val safeLim = limit.coerceIn(1, 1500)
        val binUrl = "https://fapi.binance.com/fapi/v1/klines?symbol=$binSymKl&interval=$interval&limit=$safeLim"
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
                if (list.isNotEmpty()) return scaleCandles(list, contractPriceScale(normSym, binSymKl))
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    fun fetchFundingHistoryBps(symbol: String, exchange: String = AppRuntime.activeExchange()): List<Double> {
        val ex = ExchangeConfig.normalize(exchange)
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val key = "${ex}_${normSym}"
        val now = System.currentTimeMillis()
        fundingHistCache[key]?.let { entry ->
            if (entry.expiresAt > now) return entry.data
        }

        val list = ArrayList<Double>(30)

        fun tryMexc() {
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
        }

        fun tryBybit() {
            val bySym = toBybitSymbol(normSym)
            val byRaw = httpGet("https://api.bybit.com/v5/market/funding/history?category=linear&symbol=$bySym&limit=30", 6_000, 0)
            if (!byRaw.isNullOrBlank()) {
                try {
                    val root = JSONObject(byRaw)
                    val arr = root.optJSONObject("result")?.optJSONArray("list")
                    if (arr != null && arr.length() >= 5) {
                        for (i in arr.length() - 1 downTo 0) {
                            val item = arr.optJSONObject(i) ?: continue
                            val fr = item.optString("fundingRate", "0").toDoubleOrNull() ?: 0.0
                            list.add(fr * 10_000.0)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        fun tryBinance() {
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

        when (ex) {
            ExchangeConfig.BYBIT -> { tryBybit(); if (list.size < 5) { list.clear(); tryBinance() } }
            ExchangeConfig.BINANCE -> { tryBinance(); if (list.size < 5) { list.clear(); tryBybit() } }
            else -> { tryMexc(); if (list.size < 5) { list.clear(); tryBinance() } }
        }

        if (list.isNotEmpty()) {
            fundingHistCache[key] = CacheEntry(list, now + 1_800_000L)
        }
        return list
    }

    /**
     * Real funding settlements (time, rate) of a contract in (fromMs, toMs], oldest first. Null when the exchange did not
     * answer; an empty list means that nothing was settled in that time.
     */
    fun fetchFundingSettlements(symbol: String, fromMs: Long, toMs: Long, exchange: String = AppRuntime.activeExchange()): List<Pair<Long, Double>>? {
        if (toMs <= fromMs) return emptyList()
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val out = java.util.TreeMap<Long, Double>()
        fun add(ts: Long, rate: Double) { if (ts > fromMs && ts <= toMs && rate.isFinite()) out[ts] = rate }
        try {
            when (ExchangeConfig.normalize(exchange)) {
                ExchangeConfig.BYBIT -> {
                    var end = toMs
                    for (page in 0 until 10) {
                        val raw = httpGet("https://api.bybit.com/v5/market/funding/history?category=linear&symbol=${toBybitSymbol(normSym)}&startTime=$fromMs&endTime=$end&limit=200", 8_000, 1) ?: return null
                        val arr = JSONObject(raw).optJSONObject("result")?.optJSONArray("list") ?: return null
                        var oldest = Long.MAX_VALUE
                        for (i in 0 until arr.length()) {
                            val o = arr.optJSONObject(i) ?: continue
                            val ts = o.optString("fundingRateTimestamp", "0").toLongOrNull() ?: continue
                            add(ts, o.optString("fundingRate", "").toDoubleOrNull() ?: continue)
                            oldest = minOf(oldest, ts)
                        }
                        if (arr.length() < 200 || oldest <= fromMs) break
                        end = oldest - 1L
                    }
                }
                ExchangeConfig.BINANCE -> {
                    val raw = httpGet("https://fapi.binance.com/fapi/v1/fundingRate?symbol=${toBinanceSymbol(normSym)}&startTime=$fromMs&endTime=$toMs&limit=1000", 8_000, 1) ?: return null
                    val arr = JSONArray(raw)
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        add(o.optLong("fundingTime", 0L), o.optString("fundingRate", "").toDoubleOrNull() ?: continue)
                    }
                }
                else -> for (page in 1..20) {
                    val raw = httpGet("https://contract.mexc.com/api/v1/contract/funding_rate/history?symbol=${toMexcSymbol(normSym)}&page_num=$page&page_size=100", 8_000, 1) ?: return null
                    val arr = JSONObject(raw).optJSONObject("data")?.optJSONArray("resultList") ?: return null
                    var oldest = Long.MAX_VALUE
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val ts = o.optLong("settleTime", 0L)
                        add(ts, o.optDouble("fundingRate", Double.NaN))
                        oldest = minOf(oldest, ts)
                    }
                    if (arr.length() < 100 || oldest <= fromMs) break
                }
            }
        } catch (_: Exception) {
            return null
        }
        return out.map { Pair(it.key, it.value) }
    }

    fun fetchOrderBookImbalance(symbol: String, exchange: String = AppRuntime.activeExchange()): Double =
        fetchOrderBookSnapshot(symbol, exchange).imbalance

    fun fetchOrderBookSnapshot(symbol: String, exchange: String = AppRuntime.activeExchange(), allowFallback: Boolean = true): OrderBookSnapshot {
        val ex = ExchangeConfig.normalize(exchange)
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val key = "${ex}_${normSym}"
        val now = System.currentTimeMillis()
        obCache[key]?.let { entry ->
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

        fun tryMexcOb(): OrderBookSnapshot? {
            val mexcSym = toMexcSymbol(normSym)
            val raw = httpGet("https://contract.mexc.com/api/v1/contract/depth/$mexcSym?limit=20", 5_000, 0) ?: return null
            return try {
                val data = JSONObject(raw).optJSONObject("data")
                parseWalls(data?.optJSONArray("bids"), data?.optJSONArray("asks"), false)
            } catch (_: Exception) { null }
        }

        fun tryBybitOb(): OrderBookSnapshot? {
            val bySym = toBybitSymbol(normSym)
            val raw = httpGet("https://api.bybit.com/v5/market/orderbook?category=linear&symbol=$bySym&limit=25", 5_000, 0) ?: return null
            return try {
                val res = JSONObject(raw).optJSONObject("result")
                parseWalls(res?.optJSONArray("b"), res?.optJSONArray("a"), true)?.let { scaleOrderBook(it, contractPriceScale(normSym, bySym)) }
            } catch (_: Exception) { null }
        }

        fun tryBinanceOb(): OrderBookSnapshot? {
            val binSymOb = toBinanceSymbol(normSym)
            val raw = httpGet("https://fapi.binance.com/fapi/v1/depth?symbol=$binSymOb&limit=20", 5_000, 0) ?: return null
            return try {
                val root = JSONObject(raw)
                parseWalls(root.optJSONArray("bids"), root.optJSONArray("asks"), true)?.let { scaleOrderBook(it, contractPriceScale(normSym, binSymOb)) }
            } catch (_: Exception) { null }
        }

        val parsed = when (ex) {
            ExchangeConfig.BYBIT -> tryBybitOb() ?: if (allowFallback) tryBinanceOb() else null
            ExchangeConfig.BINANCE -> tryBinanceOb() ?: if (allowFallback) tryBybitOb() else null
            else -> tryMexcOb() ?: if (allowFallback) tryBinanceOb() else null
        }
        if (parsed != null) {
            obCache[key] = CacheEntry(parsed, now + 8_000L)
            return parsed
        }
        return OrderBookSnapshot()
    }

    fun fetchLiveTicker(symbol: String, exchange: String = AppRuntime.activeExchange(), allowFallback: Boolean = true): TickerSnapshot? {
        val ex = ExchangeConfig.normalize(exchange)
        val normSym = symbol.uppercase(Locale.US).replace("_", "")

        fun tryMexcTk(): TickerSnapshot? {
            val mexcSym = toMexcSymbol(normSym)
            val mexcRaw = httpGet("https://contract.mexc.com/api/v1/contract/ticker?symbol=$mexcSym", 5_000, 0) ?: return null
            return try {
                val item = JSONObject(mexcRaw).optJSONObject("data") ?: return null
                val lastPrice = item.optDouble("lastPrice", 0.0)
                if (lastPrice <= 0.0) return null
                val cycH = item.optInt("collectCycle", 0).takeIf { it in 1..24 } ?: (mexcFundingCycles[normSym] ?: 8)
                TickerSnapshot(
                    symbol = normSym,
                    mexcSymbol = mexcSym,
                    lastPrice = lastPrice,
                    fundingRate = item.optDouble("fundingRate", 0.0),
                    nextFundingTime = estimateNextFundingUtc(cycH),
                    openInterest = item.optDouble("holdVol", 0.0),
                    volume24h = item.optDouble("amount24", 0.0),
                    change24hPct = item.optDouble("riseFallRate", 0.0) * 100.0,
                    fundingCycleHours = cycH
                )
            } catch (_: Exception) { null }
        }

        fun tryBybitTk(): TickerSnapshot? {
            val bySym = toBybitSymbol(normSym)
            val raw = httpGet("https://api.bybit.com/v5/market/tickers?category=linear&symbol=$bySym", 5_000, 0) ?: return null
            return try {
                val item = JSONObject(raw).optJSONObject("result")?.optJSONArray("list")?.optJSONObject(0) ?: return null
                val rawPx = item.optString("lastPrice", "0").toDoubleOrNull() ?: 0.0
                if (rawPx <= 0.0) return null
                val px = rawPx / contractPriceScale(normSym, bySym)
                TickerSnapshot(
                    symbol = normSym,
                    mexcSymbol = bySym,
                    lastPrice = px,
                    fundingRate = item.optString("fundingRate", "0").toDoubleOrNull() ?: 0.0,
                    nextFundingTime = item.optString("nextFundingTime", "0").toLongOrNull()?.takeIf { it > 0L }
                        ?: estimateNextFundingUtc(),
                    openInterest = item.optString("openInterest", "0").toDoubleOrNull() ?: 0.0,
                    volume24h = item.optString("turnover24h", "0").toDoubleOrNull() ?: 0.0,
                    change24hPct = (item.optString("price24hPcnt", "0").toDoubleOrNull() ?: 0.0) * 100.0,
                    fundingCycleHours = item.optString("fundingIntervalHour", "8").toIntOrNull()?.coerceIn(1, 24) ?: 8
                )
            } catch (_: Exception) { null }
        }

        fun tryBinanceTk(): TickerSnapshot? {
            val binSymTk = toBinanceSymbol(normSym)
            val raw = httpGet("https://fapi.binance.com/fapi/v1/ticker/24hr?symbol=$binSymTk", 5_000, 0) ?: return null
            return try {
                val obj = JSONObject(raw)
                val rawPx = obj.optString("lastPrice", "0").toDoubleOrNull() ?: 0.0
                if (rawPx <= 0.0) return null
                val px = rawPx / contractPriceScale(normSym, binSymTk)
                val prev = AppRuntime.getTicker(normSym)
                TickerSnapshot(
                    symbol = normSym,
                    mexcSymbol = binSymTk,
                    lastPrice = px,
                    fundingRate = prev?.fundingRate ?: 0.0,
                    nextFundingTime = prev?.nextFundingTime ?: estimateNextFundingUtc(),
                    openInterest = prev?.openInterest ?: 0.0,
                    volume24h = obj.optString("quoteVolume", "0").toDoubleOrNull() ?: 0.0,
                    change24hPct = obj.optString("priceChangePercent", "0").toDoubleOrNull() ?: 0.0,
                    fundingCycleHours = prev?.fundingCycleHours ?: 8
                )
            } catch (_: Exception) { null }
        }

        return when (ex) {
            ExchangeConfig.BYBIT -> tryBybitTk() ?: if (allowFallback) tryBinanceTk() else null
            ExchangeConfig.BINANCE -> tryBinanceTk() ?: if (allowFallback) tryBybitTk() else null
            else -> tryMexcTk() ?: if (allowFallback) tryBinanceTk() else null
        }
    }

    fun fetchCrossExchangeComparison(symbol: String): JSONObject {
        val normSym = symbol.uppercase(Locale.US).replace("_", "")
        val items = JSONArray()
        var bestEx = ExchangeConfig.MEXC
        var bestCostScore = Double.MAX_VALUE

        for (ex in listOf(ExchangeConfig.MEXC, ExchangeConfig.BYBIT, ExchangeConfig.BINANCE)) {
            val tk = fetchLiveTicker(normSym, ex, allowFallback = false)
            val ob = fetchOrderBookSnapshot(normSym, ex, allowFallback = false)
            val available = tk != null && tk.lastPrice > 0.0
            val mkFeePct = ExchangeConfig.makerFeeFrac(ex) * 100.0
            val tkFeePct = ExchangeConfig.takerFeeFrac(ex) * 100.0
            val spreadPct = ob.spreadPct
            val fundBps = (tk?.fundingRate ?: 0.0) * 10_000.0
            val estTotalCostPct = spreadPct + 2.0 * mkFeePct
            if (available && estTotalCostPct < bestCostScore) {
                bestCostScore = estTotalCostPct
                bestEx = ex
            }
            items.put(JSONObject().apply {
                put("exchange", ex)
                put("label", ExchangeConfig.displayName(ex))
                put("available", available)
                put("price", tk?.lastPrice ?: 0.0)
                put("spreadPct", spreadPct)
                put("fundingBps", fundBps)
                put("makerFeePct", mkFeePct)
                put("takerFeePct", tkFeePct)
                put("estCostPct", estTotalCostPct)
                put("nextFundingTime", tk?.nextFundingTime ?: estimateNextFundingUtc())
            })
        }
        return JSONObject().apply {
            put("ok", true)
            put("symbol", normSym)
            put("bestExchange", bestEx)
            put("bestExchangeLabel", ExchangeConfig.displayName(bestEx))
            put("venues", items)
        }
    }

    private fun estimateNextFundingUtc(cycleHours: Int = 8): Long {
        val now = System.currentTimeMillis()
        val step = cycleHours.coerceIn(1, 24) * 3600L * 1000L
        return ((now / step) + 1L) * step
    }
}
