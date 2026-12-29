package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** Where the stock tab takes its data from. An interface, so that the whole flow can be tested without a network. */
interface StockData {
    fun contracts(): List<StockContract>
    fun daily(ticker: String): StockHistory?
    fun ticks(): Map<String, StockTick>
    fun tick(symbol: String): StockTick?
    fun candles(symbol: String, minutes: Int, fromMs: Long, toMs: Long): List<Candle>?
    /** Best bid and ask. */
    fun book(symbol: String): Pair<Double, Double>?
    /** Called before the candles of hundreds of stocks are loaded: right after them Yahoo refuses a new key for the dates of reports. */
    fun prepare() = Unit
    /** The next quarterly report of each stock, null when the source does not answer. */
    fun reports(tickers: List<String>): Map<String, StockReport>? = null
    /** The newest headlines about a stock, the newest first. */
    fun news(ticker: String): List<StockNews> = emptyList()
}

/**
 * Daily candles of US stocks come from Yahoo Finance: MEXC has its stock contracts for a year at most and trades them around the
 * clock, while the rules need 200 regular sessions. Prices for the entry, stop and take come from MEXC itself.
 */
class StockApi : StockData {

    override fun contracts(): List<StockContract> {
        val raw = get("https://contract.mexc.com/api/v1/contract/detail", MEXC_UA, 15_000) ?: return emptyList()
        return try { parseContracts(raw) } catch (_: Exception) { emptyList() }
    }

    override fun daily(ticker: String): StockHistory? {
        val t = URLEncoder.encode(ticker, "UTF-8")
        for (attempt in 0 until 3) {
            val host = if (attempt % 2 == 0) "query1" else "query2"
            val raw = get("https://$host.finance.yahoo.com/v8/finance/chart/$t?range=1y&interval=1d", YAHOO_UA, 12_000)
            if (raw != null) return try { parseDaily(raw) } catch (_: Exception) { null }
            if (lastCode in setOf(400, 404, 422)) return null
            try { Thread.sleep(700L * (attempt + 1)) } catch (_: InterruptedException) { return null }
        }
        return null
    }

    override fun ticks(): Map<String, StockTick> {
        val raw = get("https://contract.mexc.com/api/v1/contract/ticker", MEXC_UA, 12_000) ?: return emptyMap()
        return try {
            val a = JSONObject(raw).optJSONArray("data") ?: return emptyMap()
            val out = HashMap<String, StockTick>(a.length() * 2)
            for (i in 0 until a.length()) a.optJSONObject(i)?.let { o -> parseTick(o)?.let { out[o.optString("symbol")] = it } }
            out
        } catch (_: Exception) { emptyMap() }
    }

    override fun tick(symbol: String): StockTick? {
        val raw = get("https://contract.mexc.com/api/v1/contract/ticker?symbol=$symbol", MEXC_UA, 7_000) ?: return null
        return try { JSONObject(raw).optJSONObject("data")?.let(::parseTick) } catch (_: Exception) { null }
    }

    override fun candles(symbol: String, minutes: Int, fromMs: Long, toMs: Long): List<Candle>? {
        val iv = when (minutes) { 1 -> "Min1"; 5 -> "Min5"; 15 -> "Min15"; 30 -> "Min30"; 240 -> "Hour4"; 1_440 -> "Day1"; else -> "Min60" }
        val raw = get("https://contract.mexc.com/api/v1/contract/kline/$symbol?interval=$iv&start=${fromMs / 1000L}&end=${toMs / 1000L}", MEXC_UA, 9_000) ?: return null
        return try { parseCandles(raw) } catch (_: Exception) { null }
    }

    override fun book(symbol: String): Pair<Double, Double>? {
        val raw = get("https://contract.mexc.com/api/v1/contract/depth/$symbol?limit=5", MEXC_UA, 7_000) ?: return null
        return try {
            val d = JSONObject(raw).optJSONObject("data") ?: return null
            val bid = d.optJSONArray("bids")?.optJSONArray(0)?.optDouble(0, 0.0) ?: 0.0
            val ask = d.optJSONArray("asks")?.optJSONArray(0)?.optDouble(0, 0.0) ?: 0.0
            if (bid > 0.0 && ask >= bid) Pair(bid, ask) else null
        } catch (_: Exception) { null }
    }

    // ---- v28.19: reports and headlines. The dates of reports need a cookie and a key ("crumb") that Yahoo gives to any visitor

    private var cookie = ""
    private var crumb = ""

    private fun openYahooSession(): Boolean {
        // The first address belongs to the advertising of Yahoo and may be closed by an ad filter of the phone
        for (url in listOf("https://fc.yahoo.com", "https://api.login.yahoo.com")) {
            cookie = cookiesOf(url)
            crumb = if (cookie.isBlank()) "" else get("https://query1.finance.yahoo.com/v1/test/getcrumb", YAHOO_UA, 10_000, cookie)?.trim().orEmpty()
            if (crumb.isNotBlank() && crumb.length < 40 && !crumb.contains('<') && !crumb.contains('{')) return true
        }
        cookie = ""
        crumb = ""
        return false
    }

    /** Neither address has a page (404 and 500), only their cookies are needed. */
    private fun cookiesOf(url: String): String {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10_000
                readTimeout = 10_000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", YAHOO_UA)
            }
            conn.responseCode
            conn.headerFields.entries.filter { it.key.equals("Set-Cookie", ignoreCase = true) }
                .flatMap { it.value.orEmpty() }.map { it.substringBefore(';') }.filter { it.contains('=') }.joinToString("; ")
        } catch (_: Exception) {
            ""
        } finally {
            conn?.disconnect()
        }
    }

    override fun prepare() = synchronized(this) { if (crumb.isBlank()) openYahooSession(); Unit }

    override fun reports(tickers: List<String>): Map<String, StockReport>? = synchronized(this) {
        val out = HashMap<String, StockReport>()
        for (part in tickers.distinct().chunked(80)) {
            var raw: String? = null
            for (attempt in 0 until 2) {
                if (crumb.isBlank() && !openYahooSession()) return null
                val names = URLEncoder.encode(part.joinToString(","), "UTF-8")
                raw = get(
                    "https://query1.finance.yahoo.com/v7/finance/quote?symbols=$names&fields=earningsTimestamp,earningsTimestampStart,earningsTimestampEnd,isEarningsDateEstimate" +
                        "&crumb=${URLEncoder.encode(crumb, "UTF-8")}", YAHOO_UA, 12_000, cookie
                )
                if (raw != null) break
                if (lastCode in setOf(400, 401, 403)) crumb = ""      // the key has expired; after a failure of the network it is still good
            }
            out.putAll(try { parseReports(raw ?: return null) } catch (_: Exception) { return null })
        }
        return out
    }

    override fun news(ticker: String): List<StockNews> {
        val raw = get("https://query1.finance.yahoo.com/v1/finance/search?q=${URLEncoder.encode(ticker, "UTF-8")}&newsCount=10&quotesCount=0", YAHOO_UA, 4_000) ?: return emptyList()
        return try { parseNews(raw, ticker) } catch (_: Exception) { emptyList() }
    }

    private val code = ThreadLocal<Int>()
    private val lastCode: Int get() = code.get() ?: 0

    private fun get(url: String, agent: String, timeoutMs: Int, cookies: String = ""): String? {
        var conn: HttpURLConnection? = null
        code.set(0)
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = timeoutMs
                readTimeout = timeoutMs
                setRequestProperty("User-Agent", agent)
                setRequestProperty("Accept", if (cookies.isEmpty()) "application/json" else "*/*")
                if (cookies.isNotEmpty()) setRequestProperty("Cookie", cookies)
            }
            code.set(conn.responseCode)
            if (conn.responseCode in 200..299) BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() } else null
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    companion object {
        // Yahoo answers 429 to the default agents of Java and OkHttp and to a full Chrome string
        private const val YAHOO_UA = "Mozilla/5.0"
        private val MEXC_UA = "MexcAiTrader/${BuildConfig.VERSION_NAME}"
        private val US_ZONES = setOf("stock", "usstocks", "etf")
        private val OTHER_ZONES = setOf("jpstocks", "hkstocks", "twstocks", "preipo")
        private val INVERSE = Regex("\\b(short|bear|inverse|ultrashort|vix)\\b", RegexOption.IGNORE_CASE)

        /** Funds that rise when the market falls (SQQQ, SOXS, UVXY ...) would turn the rules upside down. */
        fun isInverseFund(h: StockHistory): Boolean = h.type != "EQUITY" && INVERSE.containsMatchIn(h.name)

        fun parseContracts(raw: String): List<StockContract> {
            val a = JSONObject(raw).optJSONArray("data") ?: return emptyList()
            val out = ArrayList<StockContract>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val sym = o.optString("symbol")
                if (!sym.endsWith("_USDT") || o.optInt("state", 0) != 0) continue
                // Not every US stock is in the "usstocks" zone, so everything from the stock zones is taken except the other countries
                // and companies that are not listed yet. A wrong name is stopped later: its price differs from the exchange.
                val plates = o.optJSONArray("conceptPlate") ?: JSONArray()
                val zones = (0 until plates.length()).mapTo(HashSet()) { plates.optString(it).lowercase(Locale.US).substringAfter("zone-") }
                if (zones.none { it in US_ZONES } || zones.any { it in OTHER_ZONES }) continue
                val ticker = tickerOf(o.optString("displayNameEn"), sym) ?: continue
                out.add(
                    StockContract(
                        symbol = sym, ticker = ticker,
                        contractSize = o.optDouble("contractSize", 0.01), minVol = o.optDouble("minVol", 1.0),
                        maxLeverage = o.optInt("maxLeverage", 20),
                        takerFee = o.optDouble("takerFeeRate", 0.0004).let { if (it.isFinite() && it in 0.0..0.002) it else 0.0004 },
                        maintenanceRate = o.optDouble("maintenanceMarginRate", 0.01).let { if (it.isFinite() && it in 0.0..0.2) it else 0.01 },
                        priceScale = o.optInt("priceScale", 2)
                    )
                )
            }
            return out
        }

        /** "NVDA_USDT PERPETUAL" -> NVDA, "MUSTOCK_USDT PERPETUAL" -> MU, "BRKBSTOCK_USDT ..." -> BRK-B. */
        fun tickerOf(displayNameEn: String, symbol: String): String? {
            var t = displayNameEn.ifBlank { symbol }.substringBefore(' ').substringBefore('_').trim().uppercase(Locale.US)
            if (t.length > 5 && t.endsWith("STOCK")) t = t.removeSuffix("STOCK")
            if (t == "BRKB" || t == "BFB") t = t.dropLast(1) + "-B"
            return t.takeIf { it.isNotEmpty() && it.length <= 6 && it.all { c -> c in 'A'..'Z' || c == '-' } }
        }

        fun parseDaily(raw: String): StockHistory? {
            val r = JSONObject(raw).optJSONObject("chart")?.optJSONArray("result")?.optJSONObject(0) ?: return null
            val meta = r.optJSONObject("meta") ?: return null
            val ts = r.optJSONArray("timestamp") ?: return null
            val q = r.optJSONObject("indicators")?.optJSONArray("quote")?.optJSONObject(0) ?: return null
            val o = q.optJSONArray("open"); val h = q.optJSONArray("high"); val l = q.optJSONArray("low")
            val c = q.optJSONArray("close"); val v = q.optJSONArray("volume")
            if (o == null || h == null || l == null || c == null) return null
            val bars = ArrayList<DayBar>(ts.length())
            // v28.19: from 20:00 New York time until the morning Yahoo gives the last session without its closing price (null).
            // The price itself stands in the header of the same answer. v28.18 dropped such a day and counted the levels from the day before.
            val traded = meta.optLong("regularMarketTime").let { if (it > 0L) UsSession.toInt(UsSession.dateOf(it * 1000L)) else 0 }
            for (i in 0 until ts.length()) {
                val date = UsSession.toInt(UsSession.dateOf(ts.optLong(i) * 1000L))
                val oo = o.optDouble(i); val hh = h.optDouble(i); val ll = l.optDouble(i); var cc = c.optDouble(i)
                if (cc.isNaN() && i == ts.length() - 1 && date == traded) cc = meta.optDouble("regularMarketPrice")
                if (!(oo > 0.0 && hh > 0.0 && ll > 0.0 && cc > 0.0)) continue      // null in a halted day gives NaN
                val vv = v?.optDouble(i) ?: 0.0
                if (bars.isNotEmpty() && bars.last().date == date) bars.removeAt(bars.size - 1)
                bars.add(DayBar(date, oo, hh, ll, cc, if (vv.isFinite()) vv else 0.0))
            }
            return StockHistory(bars, meta.optString("currency"), meta.optString("instrumentType"), meta.optString("longName", meta.optString("shortName")), traded)
        }

        /** Only a date that is still ahead counts: right after a report Yahoo keeps showing the old one for some time. */
        fun parseReports(raw: String, nowMs: Long = System.currentTimeMillis()): Map<String, StockReport> {
            val a = JSONObject(raw).optJSONObject("quoteResponse")?.optJSONArray("result") ?: JSONArray()
            val out = HashMap<String, StockReport>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val at = listOf(o.optLong("earningsTimestampStart"), o.optLong("earningsTimestamp")).map { it * 1000L }.filter { it > nowMs - 86_400_000L }.minOrNull() ?: continue
                out[o.optString("symbol")] = StockReport(at, o.optBoolean("isEarningsDateEstimate"))
            }
            return out
        }

        /** Yahoo mixes in articles about other companies: only those where the stock is among the first three names are kept. */
        fun parseNews(raw: String, ticker: String): List<StockNews> {
            val a = JSONObject(raw).optJSONArray("news") ?: return emptyList()
            val out = ArrayList<StockNews>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val names = o.optJSONArray("relatedTickers") ?: JSONArray()
                if ((0 until minOf(3, names.length())).none { names.optString(it).equals(ticker, ignoreCase = true) }) continue
                val url = o.optString("link")
                val title = o.optString("title").trim()
                if (title.isNotEmpty() && url.startsWith("https://")) out.add(StockNews(title.take(160), o.optString("publisher"), o.optLong("providerPublishTime") * 1000L, url))
            }
            return out.sortedByDescending { it.atMs }
        }

        fun parseTick(o: JSONObject): StockTick? {
            val p = o.optDouble("lastPrice", 0.0)
            if (!(p > 0.0)) return null
            fun d(k: String) = o.optDouble(k, 0.0).let { if (it.isFinite()) it else 0.0 }
            return StockTick(p, d("bid1"), d("ask1"), d("amount24"), d("fundingRate"), o.optLong("timestamp", 0L), d("riseFallRate"))
        }

        fun parseCandles(raw: String): List<Candle>? {
            val d = JSONObject(raw).optJSONObject("data") ?: return null
            val t = d.optJSONArray("time") ?: return null
            val o = d.optJSONArray("open"); val h = d.optJSONArray("high"); val l = d.optJSONArray("low"); val c = d.optJSONArray("close"); val v = d.optJSONArray("vol")
            if (o == null || h == null || l == null || c == null) return null
            val out = ArrayList<Candle>(t.length())
            for (i in 0 until t.length()) {
                val cc = c.optDouble(i, 0.0)
                if (cc > 0.0) out.add(Candle(t.optLong(i) * 1000L, o.optDouble(i, cc), h.optDouble(i, cc), l.optDouble(i, cc), cc, v?.optDouble(i, 0.0) ?: 0.0))
            }
            return out
        }
    }
}
