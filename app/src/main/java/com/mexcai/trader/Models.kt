package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject

data class Candle(
    val time: Long,
    val open: Double,
    val high: Double,
    val low: Double,
    val close: Double,
    val volume: Double
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("t", time)
        put("o", open)
        put("h", high)
        put("l", low)
        put("c", close)
        put("v", volume)
    }
}

data class TickerSnapshot(
    val symbol: String,
    val mexcSymbol: String,
    val lastPrice: Double,
    val fundingRate: Double,
    val nextFundingTime: Long,
    val openInterest: Double,
    val volume24h: Double,
    val change24hPct: Double
)

data class SignalRecord(
    val id: String,
    val symbol: String,
    val mexcSymbol: String,
    val direction: String, // "LONG" or "SHORT"
    val strategy: String,  // S1_NY_PM_FUNDING_DRIFT, S2_MTF_4H_SWING_CONT, S4_ASIA_RANGE_REVERT
    val session: String,   // ASIA, LONDON, NY_OPEN, NY_PM
    val entryPrice: Double,
    val makerEntryPrice: Double,
    val tpPrice: Double,
    val slPrice: Double,
    val aiProb: Double,
    val expectedEvR: Double = 0.0,
    val core1Prob: Double = 0.5,
    val core2Prob: Double = 0.5,
    val setupValid: Boolean = true,
    val rejectReason: String = "",
    val fundingBps: Double,
    val obImbalance: Double,
    val createdAt: Long,
    val ttlExpiresAt: Long,
    var status: String = "TRACKING", // TRACKING, ACTIVE_USER, WIN, LOSS, EXPIRED, CLOSED_MANUAL
    var makerFilled: Boolean = false,
    var makerFilledAt: Long = 0L,
    var userEntered: Boolean = false,
    var userEntryPrice: Double = 0.0,
    var userEnteredAt: Long = 0L,
    var exitPrice: Double = 0.0,
    var exitAt: Long = 0L,
    var pnlR: Double = 0.0,
    var pnlPct: Double = 0.0,
    var learned: Boolean = false,
    val features: DoubleArray = DoubleArray(24),
    var note: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("symbol", symbol)
        put("mexcSymbol", mexcSymbol)
        put("direction", direction)
        put("strategy", strategy)
        put("session", session)
        put("entryPrice", entryPrice)
        put("makerEntryPrice", makerEntryPrice)
        put("tpPrice", tpPrice)
        put("slPrice", slPrice)
        put("aiProb", aiProb)
        put("expectedEvR", expectedEvR)
        put("core1Prob", core1Prob)
        put("core2Prob", core2Prob)
        put("setupValid", setupValid)
        put("rejectReason", rejectReason)
        put("fundingBps", fundingBps)
        put("obImbalance", obImbalance)
        put("createdAt", createdAt)
        put("ttlExpiresAt", ttlExpiresAt)
        put("status", status)
        put("makerFilled", makerFilled)
        put("makerFilledAt", makerFilledAt)
        put("userEntered", userEntered)
        put("userEntryPrice", userEntryPrice)
        put("userEnteredAt", userEnteredAt)
        put("exitPrice", exitPrice)
        put("exitAt", exitAt)
        put("pnlR", pnlR)
        put("pnlPct", pnlPct)
        put("learned", learned)
        put("note", note)
        val fArr = JSONArray()
        for (v in features) fArr.put(if (v.isFinite()) v else 0.0)
        put("features", fArr)
    }

    companion object {
        fun fromJson(o: JSONObject): SignalRecord {
            val fArr = o.optJSONArray("features")
            val feats = DoubleArray(24)
            if (fArr != null) {
                for (i in 0 until minOf(24, fArr.length())) {
                    feats[i] = fArr.optDouble(i, 0.0)
                }
            }
            return SignalRecord(
                id = o.optString("id", ""),
                symbol = o.optString("symbol", "BTCUSDT"),
                mexcSymbol = o.optString("mexcSymbol", "BTC_USDT"),
                direction = o.optString("direction", "LONG"),
                strategy = o.optString("strategy", "S1_NY_PM_FUNDING_DRIFT"),
                session = o.optString("session", "NY_PM"),
                entryPrice = o.optDouble("entryPrice", 0.0),
                makerEntryPrice = o.optDouble("makerEntryPrice", 0.0),
                tpPrice = o.optDouble("tpPrice", 0.0),
                slPrice = o.optDouble("slPrice", 0.0),
                aiProb = o.optDouble("aiProb", 0.55),
                expectedEvR = o.optDouble("expectedEvR", 0.0),
                core1Prob = o.optDouble("core1Prob", 0.55),
                core2Prob = o.optDouble("core2Prob", 0.55),
                setupValid = o.optBoolean("setupValid", true),
                rejectReason = o.optString("rejectReason", ""),
                fundingBps = o.optDouble("fundingBps", 0.0),
                obImbalance = o.optDouble("obImbalance", 0.0),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                ttlExpiresAt = o.optLong("ttlExpiresAt", System.currentTimeMillis() + 900_000L),
                status = o.optString("status", "TRACKING"),
                makerFilled = o.optBoolean("makerFilled", false),
                makerFilledAt = o.optLong("makerFilledAt", 0L),
                userEntered = o.optBoolean("userEntered", false),
                userEntryPrice = o.optDouble("userEntryPrice", 0.0),
                userEnteredAt = o.optLong("userEnteredAt", 0L),
                exitPrice = o.optDouble("exitPrice", 0.0),
                exitAt = o.optLong("exitAt", 0L),
                pnlR = o.optDouble("pnlR", 0.0),
                pnlPct = o.optDouble("pnlPct", 0.0),
                learned = o.optBoolean("learned", false),
                features = feats,
                note = o.optString("note", "")
            )
        }
    }
}

data class AppSettings(
    val githubOwner: String = "vysochak1-collab",
    val githubRepo: String = "mexc-ai-trader",
    val githubToken: String = "",
    val telegramBotToken: String = "",
    val telegramChatId: String = "",
    val telegramEnabled: Boolean = false,
    val pDirThreshold: Double = 0.55,
    val nyOpenBoost: Double = 0.035,
    val dailyTarget: Int = 7,
    val maxSlots: Int = 6,
    val maxSameDir: Int = 3,
    val ddShieldEnabled: Boolean = true,
    val strictMakerFill: Boolean = true,
    val scanIntervalSec: Int = 60,
    val pcPort: Int = 8765,
    val pcBroadcastEnabled: Boolean = true,
    val makerDiscountPct: Double = 0.0012,
    val watchlistCsv: String = DEFAULT_WATCHLIST
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("githubOwner", githubOwner)
        put("githubRepo", githubRepo)
        put("githubToken", githubToken)
        put("telegramBotToken", telegramBotToken)
        put("telegramChatId", telegramChatId)
        put("telegramEnabled", telegramEnabled)
        put("pDirThreshold", pDirThreshold)
        put("nyOpenBoost", nyOpenBoost)
        put("dailyTarget", dailyTarget)
        put("maxSlots", maxSlots)
        put("maxSameDir", maxSameDir)
        put("ddShieldEnabled", ddShieldEnabled)
        put("strictMakerFill", strictMakerFill)
        put("scanIntervalSec", scanIntervalSec)
        put("pcPort", pcPort)
        put("pcBroadcastEnabled", pcBroadcastEnabled)
        put("makerDiscountPct", makerDiscountPct)
        put("watchlistCsv", watchlistCsv)
    }

    companion object {
        const val DEFAULT_WATCHLIST =
            "BTCUSDT,ETHUSDT,SOLUSDT,XRPUSDT,ZECUSDT,SUIUSDT,DOGEUSDT,AVAXUSDT,LINKUSDT,ADAUSDT,TONUSDT,APTUSDT,ARBUSDT,OPUSDT,NEARUSDT,INJUSDT,LTCUSDT,TRXUSDT,UNIUSDT,AAVEUSDT,DOTUSDT,TIAUSDT,SEIUSDT,FETUSDT,ENAUSDT"
    }
}
