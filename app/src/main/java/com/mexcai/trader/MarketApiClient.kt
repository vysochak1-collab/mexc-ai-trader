package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

class MarketApiClient {

    fun toMexcSymbol(symbol: String): String {
        val clean = symbol.uppercase().replace("_", "")
        return if (clean.endsWith("USDT")) {
            clean.removeSuffix("USDT") + "_USDT"
        } else clean
    }

    private fun httpGet(urlStr: String, timeoutMs: Int = 10_000): String? {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL(urlStr)
            conn = (url.openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", "MexcAiTrader/23.0")
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode in 200..299) {
                BufferedReader(InputStreamReader(conn.inputStream)).use { it.readText() }
            } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Fetches real-time MEXC Futures tickers (price, fundingRate, openInterest, 24h volume)
     * and enriches with Binance Futures premiumIndex for nextFundingTime and fallback coverage.
     */
    fun fetchAllTickers(): Map<String, TickerSnapshot> {
        val result = HashMap<String, TickerSnapshot>()
        val mexcRaw = httpGet("https://contract.mexc.com/api/v1/contract/ticker", 10_000)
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

        // Supplement or fallback via Binance Futures premiumIndex
        val binRaw = httpGet("https://fapi.binance.com/fapi/v1/premiumIndex", 8_000)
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

    /**
     * Fetches REAL klines from MEXC Futures API with seamless fallback to Binance Futures API.
     */
    fun fetchKlines(symbol: String, interval: String, limit: Int = 220): List<Candle> {
        val normSym = symbol.uppercase().replace("_", "")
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
        val nowSec = System.currentTimeMillis() / 1000L
        val startSec = nowSec - stepSec * (limit + 5)

        val mexcUrl = "https://contract.mexc.com/api/v1/contract/kline/$mexcSym?interval=$mexcInterval&start=$startSec&end=$nowSec"
        val mexcRaw = httpGet(mexcUrl, 9_000)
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
                                return if (list.size > limit) list.takeLast(limit) else list
                            }
                        }
                    }
                }
            } catch (_: Exception) {
            }
        }

        // Fallback: Binance Futures public klines
        val binUrl = "https://fapi.binance.com/fapi/v1/klines?symbol=$normSym&interval=$interval&limit=$limit"
        val binRaw = httpGet(binUrl, 9_000)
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
                if (list.isNotEmpty()) return list
            } catch (_: Exception) {
            }
        }
        return emptyList()
    }

    /**
     * Fetches live L2 Order Book top-10 bid/ask imbalance in range [-1.0, +1.0].
     */
    fun fetchOrderBookImbalance(symbol: String): Double {
        val mexcSym = toMexcSymbol(symbol)
        val raw = httpGet("https://contract.mexc.com/api/v1/contract/depth/$mexcSym?limit=10", 5_000)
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
                    if (tot > 0.0) return ((bidVol - askVol) / tot).coerceIn(-1.0, 1.0)
                }
            } catch (_: Exception) {
            }
        }
        return 0.0
    }


    /**
     * Fast single-symbol real-time ticker fetch for live chart price line (MEXC primary, Binance fallback).
     */
    fun fetchLiveTicker(symbol: String): TickerSnapshot? {
        val normSym = symbol.uppercase().replace("_", "")
        val mexcSym = toMexcSymbol(normSym)
        val mexcRaw = httpGet("https://contract.mexc.com/api/v1/contract/ticker?symbol=$mexcSym", 5_000)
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
        val binRaw = httpGet("https://fapi.binance.com/fapi/v1/ticker/price?symbol=$normSym", 5_000)
        if (!binRaw.isNullOrBlank()) {
            try {
                val obj = JSONObject(binRaw)
                val px = obj.optString("price", "0").toDoubleOrNull() ?: 0.0
                if (px > 0.0) {
                    return TickerSnapshot(
                        symbol = normSym,
                        mexcSymbol = mexcSym,
                        lastPrice = px,
                        fundingRate = 0.0,
                        nextFundingTime = estimateNextFundingUtc(),
                        openInterest = 0.0,
                        volume24h = 0.0,
                        change24hPct = 0.0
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
