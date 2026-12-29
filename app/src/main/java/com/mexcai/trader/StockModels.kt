package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.util.Locale
import kotlin.math.floor

/** A stock or fund contract of MEXC with everything that is needed to size a position. */
data class StockContract(
    val symbol: String,             // NVIDIA_USDT
    val ticker: String,             // NVDA
    val contractSize: Double,
    val minVol: Double,
    val maxLeverage: Int,
    val takerFee: Double,
    val maintenanceRate: Double,
    val priceScale: Int
)

/** Live price of a contract. [bid] / [ask] are 0 when the source does not carry them. */
data class StockTick(val price: Double, val bid: Double, val ask: Double, val turnover24h: Double, val funding: Double, val atMs: Long, val change24h: Double = 0.0)

/** The next quarterly report. Yahoo gives 16:00 New York time for "after the close" and 8:30 for "before the open". */
data class StockReport(val atMs: Long, val estimate: Boolean) {
    /** The sessions that may be the first to trade the report: one when the time of day is known, otherwise two. */
    fun sessions(): Set<LocalDate> {
        val z = Instant.ofEpochMilli(atMs).atZone(UsSession.NY)
        val day = z.toLocalDate()
        val same = if (UsSession.isTradingDay(day)) day else UsSession.nextDay(day)
        val minute = z.hour * 60 + z.minute
        return when {
            minute >= 960 -> setOf(UsSession.nextDay(day))
            minute in 240..570 -> setOf(same)
            else -> setOf(same, UsSession.nextDay(day))
        }
    }

    fun text(): String {
        val z = Instant.ofEpochMilli(atMs).atZone(UsSession.NY)
        val minute = z.hour * 60 + z.minute
        val part = if (minute >= 960) " після закриття" else if (minute in 240..570) " до відкриття" else ""
        return String.format(Locale.US, "%02d.%02d", z.dayOfMonth, z.monthValue) + part + if (estimate) " (орієнтовно)" else ""
    }
}

/** A headline about a stock. */
data class StockNews(val title: String, val source: String, val atMs: Long, val url: String) {
    fun toJson(): JSONObject = JSONObject().apply { put("title", title); put("source", source); put("at", atMs); put("url", url) }

    companion object {
        fun fromJson(o: JSONObject) = StockNews(o.optString("title"), o.optString("source"), o.optLong("at"), o.optString("url"))
    }
}

/** Daily history of a ticker from the exchange. [tradedOn] is the date of its last regular trade, 0 when unknown. */
class StockHistory(val bars: List<DayBar>, val currency: String, val type: String, val name: String, val tradedOn: Int = 0) {
    /** The ticker was traded on [day], but its candle has not come yet. */
    fun waitsFor(day: Int): Boolean = tradedOn >= day && (bars.lastOrNull()?.date ?: 0) < day
}

/** A price level for the next session. */
data class StockLevel(
    val symbol: String,
    val ticker: String,
    val name: String,
    val side: Int,
    val close: Double,          // price of the contract at the last close
    val level: Double,
    val atr: Double,            // in the price of the contract
    val ratio: Double,          // contract price / exchange price
    val rsi2: Double,
    val distance: Double,
    val score: Double,
    val scale: Int,
    val state: String = WAIT,
    val note: String = "",
    val report: String = ""     // when the next quarterly report comes, for the screen
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("symbol", symbol); put("ticker", ticker); put("name", name); put("side", side)
        put("close", close); put("level", level); put("atr", atr); put("ratio", ratio)
        put("rsi2", rsi2); put("distance", distance); put("score", score); put("scale", scale)
        put("state", state); put("note", note); put("report", report)
    }

    companion object {
        const val WAIT = "WAIT"
        const val DONE = "DONE"        // a signal was given
        const val GAP = "GAP"          // opened far beyond the level: news
        const val BUSY = "BUSY"        // there is already a trade in this stock
        const val REPORT = "REPORT"    // the quarterly report is too close

        fun fromJson(o: JSONObject) = StockLevel(
            o.optString("symbol"), o.optString("ticker"), o.optString("name"), o.optInt("side", 1),
            o.optDouble("close", 0.0), o.optDouble("level", 0.0), o.optDouble("atr", 0.0), o.optDouble("ratio", 1.0),
            o.optDouble("rsi2", 0.0), o.optDouble("distance", 0.0), o.optDouble("score", 0.0), o.optInt("scale", 2),
            o.optString("state", WAIT), o.optString("note"), o.optString("report")
        )
    }
}

/** Levels for the session [forDate] made from the daily candles of [base]. */
data class StockPlan(
    val base: Int = 0,
    val forDate: Int = 0,
    val builtAt: Long = 0L,
    val spy: Double = 0.0,
    val spySma200: Double = 0.0,
    val spyRsi2: Double = 0.0,
    val checked: Int = 0,           // how many stocks were looked at
    val levels: List<StockLevel> = emptyList(),
    val longs: Int = -1,            // how many stocks passed the evening rules, -1 = a plan of the older version
    val shorts: Int = -1,
    val reportsKnown: Boolean = false
) {
    val market: StockMarket get() = StockMarket(spy, spySma200, spyRsi2)
    fun dayShare(side: Int): Double = (if (side > 0) longs else shorts).let { if (it < 0) 1.0 else StockEngine.dayShare(it) }

    fun toJson(): JSONObject = JSONObject().apply {
        put("base", base); put("forDate", forDate); put("builtAt", builtAt)
        put("spy", spy); put("spySma200", spySma200); put("spyRsi2", spyRsi2); put("checked", checked)
        put("longs", longs); put("shorts", shorts); put("reportsKnown", reportsKnown); put("longShare", dayShare(1)); put("shortShare", dayShare(-1))
        put("weak", base > 0 && market.weak); put("shortsAllowed", base > 0 && market.shortsAllowed); put("spyDistance", market.distance)
        put("levels", JSONArray().also { a -> levels.forEach { a.put(it.toJson()) } })
    }

    companion object {
        fun fromJson(o: JSONObject): StockPlan {
            val a = o.optJSONArray("levels") ?: JSONArray()
            return StockPlan(
                o.optInt("base"), o.optInt("forDate"), o.optLong("builtAt"),
                o.optDouble("spy", 0.0), o.optDouble("spySma200", 0.0), o.optDouble("spyRsi2", 0.0), o.optInt("checked"),
                (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(StockLevel::fromJson) },
                o.optInt("longs", -1), o.optInt("shorts", -1), o.optBoolean("reportsKnown")
            )
        }
    }
}

/**
 * A stock trade. Every signal is followed by the rules from [entry]; when the user has entered, his own prices are kept next to it
 * ([ownEntry], [ownExit]), so the tab shows both the result of the rules and his real result.
 */
data class StockTrade(
    val id: String,
    val symbol: String,
    val ticker: String,
    val name: String,
    val side: Int,
    val day: Int,                   // session of the entry, yyyymmdd
    val openedAt: Long,
    val entry: Double,
    val atr: Double,
    val stop: Double,
    val take: Double,
    val scale: Int,
    val sizeUsd: Double,
    val marginUsd: Double,
    val leverage: Int,
    val riskUsd: Double,
    val sizePart: Double,           // position / deposit
    val fee: Double,                // taker, one side
    val validTo: Double,            // the worst price at which the entry still makes sense
    val validUntil: Long,
    val tooSmall: Boolean = false,  // smaller than the minimum order of the contract
    val ratio: Double = 1.0,        // contract price / exchange price
    val exitLevel: Double = 0.0,    // the price that ends the trade in the evening of the session [exitDay]
    val exitDay: Int = 0,
    val checkedAt: Long = 0L,
    val exit: Double = 0.0,         // result of the rules
    val exitAt: Long = 0L,
    val why: String = "",
    val own: Boolean = false,
    val ownEntry: Double = 0.0,
    val ownEntryAt: Long = 0L,
    val ownStop: Double = 0.0,
    val ownTake: Double = 0.0,
    val ownExit: Double = 0.0,
    val ownExitAt: Long = 0L,
    val ownWhy: String = "",
    val closeAsked: Int = 0,        // session in whose evening the user was asked to close
    val ownPot: Boolean = false,    // the user's result belongs to the separate deposit of the tab, not to the one shared with crypto
    val report: String = "",        // when the next quarterly report comes
    val reportSessions: List<Int> = emptyList(),
    val news: List<StockNews> = emptyList(),
    val contractSize: Double = 0.0, // shares in one contract, 0 in a trade of an older version
    val stopWarned: Boolean = false, // "close to the stop" was said
    val jumpSaid: Int = 0           // session before which the user was told about a move of more than 30 %
) {
    val ruleOpen: Boolean get() = exitAt == 0L
    val ownOpen: Boolean get() = own && ownExitAt == 0L
    val isOpen: Boolean get() = ruleOpen || ownOpen

    private fun pct(from: Double, to: Double): Double = if (from > 0.0) (side * (to / from - 1.0) - fee * (1.0 + to / from)) * 100.0 else 0.0
    fun rulePct(price: Double = exit): Double = pct(entry, price)
    fun ownPct(price: Double = ownExit): Double = pct(ownEntry, price)
    fun ownUsd(price: Double = ownExit): Double = sizeUsd * ownPct(price) / 100.0
    /** How many shares and contracts of MEXC the position has at the price of the signal. */
    val shares: Double get() = if (entry > 0.0) sizeUsd / entry else 0.0
    val lots: Long get() = if (contractSize > 0.0 && entry > 0.0) floor(sizeUsd / (contractSize * entry) + 1e-9).toLong() else 0L
    /** v28.20: the user's entry against the price of the signal, in percent: minus means a worse price. */
    val entryGapPct: Double get() = if (own && entry > 0.0 && ownEntry > 0.0) side * (entry / ownEntry - 1.0) * 100.0 else 0.0
    /** The user's result minus the result of the rules, null while one of them is still open. */
    val gapPct: Double? get() = if (own && !ownOpen && !ruleOpen && why != StockEngine.WHY_SPLIT && ownWhy != StockEngine.WHY_SPLIT) ownPct() - rulePct() else null

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("symbol", symbol); put("ticker", ticker); put("name", name); put("side", side); put("day", day)
        put("openedAt", openedAt); put("entry", entry); put("atr", atr); put("stop", stop); put("take", take); put("scale", scale)
        put("sizeUsd", sizeUsd); put("marginUsd", marginUsd); put("leverage", leverage); put("riskUsd", riskUsd)
        put("sizePart", sizePart); put("fee", fee); put("validTo", validTo); put("validUntil", validUntil); put("tooSmall", tooSmall)
        put("ratio", ratio); put("exitLevel", exitLevel); put("exitDay", exitDay); put("checkedAt", checkedAt); put("exit", exit); put("exitAt", exitAt); put("why", why)
        put("own", own); put("ownEntry", ownEntry); put("ownEntryAt", ownEntryAt); put("ownStop", ownStop); put("ownTake", ownTake)
        put("ownExit", ownExit); put("ownExitAt", ownExitAt); put("ownWhy", ownWhy); put("closeAsked", closeAsked)
        put("ownPot", ownPot); put("report", report); put("reportSessions", JSONArray(reportSessions)); put("news", JSONArray().also { a -> news.forEach { a.put(it.toJson()) } })
        put("contractSize", contractSize); put("stopWarned", stopWarned); put("jumpSaid", jumpSaid)
    }

    companion object {
        fun fromJson(o: JSONObject) = StockTrade(
            id = o.optString("id"), symbol = o.optString("symbol"), ticker = o.optString("ticker"), name = o.optString("name"),
            side = if (o.optInt("side", 1) < 0) -1 else 1, day = o.optInt("day"), openedAt = o.optLong("openedAt"),
            entry = o.optDouble("entry", 0.0), atr = o.optDouble("atr", 0.0), stop = o.optDouble("stop", 0.0), take = o.optDouble("take", 0.0),
            scale = o.optInt("scale", 2), sizeUsd = o.optDouble("sizeUsd", 0.0), marginUsd = o.optDouble("marginUsd", 0.0),
            leverage = o.optInt("leverage", 1), riskUsd = o.optDouble("riskUsd", 0.0), sizePart = o.optDouble("sizePart", 0.0),
            fee = o.optDouble("fee", 0.0), validTo = o.optDouble("validTo", 0.0), validUntil = o.optLong("validUntil"),
            tooSmall = o.optBoolean("tooSmall"), ratio = o.optDouble("ratio", 1.0), exitLevel = o.optDouble("exitLevel", 0.0), exitDay = o.optInt("exitDay"), checkedAt = o.optLong("checkedAt"),
            exit = o.optDouble("exit", 0.0), exitAt = o.optLong("exitAt"), why = o.optString("why"),
            own = o.optBoolean("own"), ownEntry = o.optDouble("ownEntry", 0.0), ownEntryAt = o.optLong("ownEntryAt"),
            ownStop = o.optDouble("ownStop", 0.0), ownTake = o.optDouble("ownTake", 0.0), ownExit = o.optDouble("ownExit", 0.0),
            ownExitAt = o.optLong("ownExitAt"), ownWhy = o.optString("ownWhy"), closeAsked = o.optInt("closeAsked"),
            ownPot = o.optBoolean("ownPot"), report = o.optString("report"),
            reportSessions = (o.optJSONArray("reportSessions") ?: JSONArray()).let { a -> (0 until a.length()).map { a.optInt(it) } },
            news = (o.optJSONArray("news") ?: JSONArray()).let { a -> (0 until a.length()).mapNotNull { k -> a.optJSONObject(k)?.let(StockNews::fromJson) } },
            contractSize = o.optDouble("contractSize", 0.0), stopWarned = o.optBoolean("stopWarned"), jumpSaid = o.optInt("jumpSaid")
        )
    }
}

/** v28.20: what is going on with an open position of the user. The card, the widget, the notification and the messages say the same. */
class StockGuide(
    val code: String,
    val title: String,              // ✅ ТРИМАТИ
    val way: String,                // До тейка 5.1% (+$5.10), до стопа 34.7% (−$34.70)
    val evening: String,            // Сьогодні о 22:45: закрити, якщо ціна вища за 221.80. Зараз ні
    val eveningShort: String,       // the same for the widget: 22:45: закрити, якщо вище 221.80
    val held: Int,                  // sessions after the day of the entry
    val place: Double,              // where the price is between the stop (0) and the take (1)
    val entryPlace: Double
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("code", code); put("title", title); put("way", way); put("evening", evening); put("eveningShort", eveningShort); put("held", held); put("place", place); put("entryPlace", entryPlace)
    }

    companion object {
        const val HOLD = "HOLD"
        const val NEAR_STOP = "NEAR_STOP"
        const val NEAR_TAKE = "NEAR_TAKE"
        const val CLOSE = "CLOSE"
        const val CHECK = "CHECK"
    }
}

/** An open position of the user with its present price. */
class StockLive(val trade: StockTrade, val price: Double, val guide: StockGuide)

/** Settings of the tab. They do not touch the crypto strategies. */
data class StockSettings(
    val enabled: Boolean = true,
    val shorts: Boolean = true,
    val sizePct: Double = 15.0,
    /** 0 = the same working deposit as for crypto. Otherwise the present working deposit of the tab, the monthly settlement changes it. */
    val depositUsdt: Double = 0.0,
    /** v28.19: which part of the new profit stays in work, the rest goes to the Safe. Used for the separate deposit only. */
    val reinvestPct: Double = 40.0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("enabled", enabled); put("shorts", shorts); put("sizePct", sizePct); put("depositUsdt", depositUsdt); put("reinvestPct", reinvestPct)
    }

    companion object {
        fun fromJson(o: JSONObject, cur: StockSettings = StockSettings()) = StockSettings(
            enabled = o.optBoolean("enabled", cur.enabled),
            shorts = o.optBoolean("shorts", cur.shorts),
            sizePct = o.optDouble("sizePct", cur.sizePct).let { if (it.isFinite()) it.coerceIn(5.0, 25.0) else cur.sizePct },
            depositUsdt = o.optDouble("depositUsdt", cur.depositUsdt).let { if (it.isFinite() && it >= 10.0) it.coerceAtMost(10_000_000.0) else 0.0 },
            reinvestPct = o.optDouble("reinvestPct", cur.reinvestPct).let { if (it.isFinite()) it.coerceIn(25.0, 100.0) else cur.reinvestPct }
        )
    }
}

/** v28.19: the Safe and the high-water mark of the separate deposit of the tab, the same scheme as in the crypto part. */
data class StockPot(
    val safe: Double = 0.0,
    val hwm: Double = 0.0,
    val monthKey: String = "",      // the last settled month, yyyy-MM
    val year: Int = 0,              // the last return from the Safe
    val lastToWork: Double = 0.0,
    val lastToSafe: Double = 0.0
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("safe", safe); put("hwm", hwm); put("monthKey", monthKey); put("year", year); put("lastToWork", lastToWork); put("lastToSafe", lastToSafe)
    }

    companion object {
        fun fromJson(o: JSONObject) = StockPot(
            o.optDouble("safe", 0.0), o.optDouble("hwm", 0.0), o.optString("monthKey"), o.optInt("year"),
            o.optDouble("lastToWork", 0.0), o.optDouble("lastToSafe", 0.0)
        )
    }
}

/** Money for one position. */
class StockStake(val sizeUsd: Double, val marginUsd: Double, val leverage: Int, val riskUsd: Double, val part: Double, val tooSmall: Boolean) {
    companion object {
        fun of(deposit: Double, sizePct: Double, entry: Double, atr: Double, weak: Boolean, c: StockContract?, turnover24h: Double, dayShare: Double = 1.0): StockStake {
            val part = StockEngine.positionPart(sizePct / 100.0, atr, entry, weak, dayShare)
            // A thin contract must not be moved by one order: at most 1 % of its daily turnover
            val size = (deposit * part).let { if (turnover24h > 0.0) minOf(it, turnover24h * 0.01) else it }
            val lev = StockEngine.leverage(atr, entry, c?.maintenanceRate ?: 0.02, c?.maxLeverage ?: 20)
            val unit = (c?.contractSize ?: 0.0) * entry
            val small = unit > 0.0 && floor(size / unit) < (c?.minVol ?: 1.0)
            return StockStake(size, size / lev, lev, size * StockEngine.STOP_ATR * atr / entry, if (deposit > 0.0) size / deposit else 0.0, small)
        }
    }
}

object StockFmt {
    fun px(p: Double, scale: Int): String = String.format(Locale.US, "%.${scale.coerceIn(2, 8)}f", if (p.isFinite()) p else 0.0)
    fun pct(v: Double): String = String.format(Locale.US, "%+.1f%%", v)
}
