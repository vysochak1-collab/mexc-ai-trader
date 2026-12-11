package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

object AssetFilter {
    val EXCLUDED_MAJORS = setOf(
        "BTCUSDT", "ETHUSDT", "SOLUSDT", "XRPUSDT", "BNBUSDT", "DOGEUSDT",
        "ADAUSDT", "TRXUSDT", "AVAXUSDT", "LINKUSDT", "TONUSDT", "SHIBUSDT",
        "1000SHIBUSDT", "DOTUSDT", "BCHUSDT", "LTCUSDT", "XLMUSDT", "SUIUSDT",
        "HBARUSDT", "UNIUSDT", "AAVEUSDT", "NEARUSDT", "APTUSDT", "ETCUSDT",
        "ICPUSDT", "VETUSDT", "PEPEUSDT", "1000PEPEUSDT", "XMRUSDT", "ATOMUSDT",
        "FILUSDT", "ALGOUSDT", "ARBUSDT", "OPUSDT", "MATICUSDT", "POLUSDT"
    )

    val EXCLUDED_TRADFI = setOf(
        "PAXGUSDT", "XAUTUSDT", "USDCUSDT", "FDUSDUSDT", "TUSDUSDT", "USDPUSDT",
        "DAIUSDT", "EURUSDT", "GBPUSDT", "AUDUSDT", "JPYUSDT", "XAGUSDT",
        "SPXUSDT", "NDXUSDT", "USOILUSDT", "BTCSTUSDT", "BTCDOMUSDT", "DEFIUSDT"
    )

    fun isMajor(symbol: String): Boolean {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        return EXCLUDED_MAJORS.contains(norm)
    }

    fun isTradFi(symbol: String): Boolean {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        return EXCLUDED_TRADFI.contains(norm) ||
            norm.startsWith("XAU") || norm.startsWith("XAG") || norm.startsWith("USD") ||
            norm.startsWith("EUR") || norm.startsWith("GBP") || norm.startsWith("JPY")
    }

    fun isExcluded(symbol: String): Boolean = isMajor(symbol) || isTradFi(symbol)

    fun exclusionTag(symbol: String): String = when {
        isMajor(symbol) -> "MAJOR"
        isTradFi(symbol) -> "TRADFI"
        else -> ""
    }
}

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
    val direction: String,
    val strategy: String,
    val session: String,
    val entryPrice: Double,
    val makerEntryPrice: Double,
    val tpPrice: Double,
    val slPrice: Double,
    val aiProb: Double,
    val expectedEvR: Double = 0.0,
    val core1Prob: Double = 0.5,
    val core2Prob: Double = 0.5,
    val core3Prob: Double = 0.5,
    val btcCorr24: Double = 0.0,
    val btcCorr72: Double = 0.0,
    val btcBeta24: Double = 1.0,
    val btcBetaDown: Double = 1.2,
    val btcLag1Corr: Double = 0.0,
    val rs24Pct: Double = 0.0,
    val btcResidualAlpha: Double = 0.0,
    val btcImpulse1h: Double = 0.0,
    val setupValid: Boolean = true,
    val rejectReason: String = "",
    val fundingBps: Double,
    val obImbalance: Double,
    val createdAt: Long,
    val ttlExpiresAt: Long,
    // AI Risk Management Sizing Fields
    var aiLeverage: Int = 5,
    var positionSizeUsdt: Double = 0.0,
    var marginUsdt: Double = 0.0,
    var riskUsdt: Double = 0.0,
    var riskPct: Double = 0.0,
    var estProfitUsdt: Double = 0.0,
    var positionQty: Double = 0.0,
    var estLiqPrice: Double = 0.0,
    var riskGrade: String = "B STANDARD",
    var rrProfile: String = "P_S86",
    var marketRegime: String = "RANGE_CHOP",
    var tpReason: String = "Структурна ціль",
    var slReason: String = "Структурний стоп",
    var vpPoc: Double = 0.0,
    var vwap48: Double = 0.0,
    var fvgMagnetPrice: Double = 0.0,
    var obWallPrice: Double = 0.0,
    var structuralConfluence: Double = 0.0,
    var liqTargetPrice: Double = 0.0,
    var liqSlShielded: Boolean = false,
    var oiDeltaPct: Double = 0.0,
    var spreadPct: Double = 0.0,
    var tp1Price: Double = 0.0,
    var tp1AlertSent: Boolean = false,
    var exitWarnSent: Boolean = false,
    var tradeAdvisory: String = "",
    var belowMinNotional: Boolean = false,
    var targetRr: Double = 0.354,
    var maxHoldHours: Int = 48,
    var sniperBypass: Boolean = false,
    var pnlUsdt: Double = 0.0,
    // Lifecycle & Outcome Fields
    var status: String = "TRACKING",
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
    val features: DoubleArray = DoubleArray(FEATURE_COUNT),
    var note: String = ""
) {
    fun effectiveBtcCorr(): Double = maxOf(btcCorr24, btcCorr72)

    fun btcPortfolioExposure(): Double {
        val rEff = effectiveBtcCorr().coerceIn(0.0, 1.0)
        val effBeta = if (direction == "LONG") btcBetaDown.coerceIn(0.3, 3.2) else btcBeta24.coerceIn(0.3, 3.0)
        return rEff * effBeta
    }

    fun isSniperBypassEligible(): Boolean {
        return riskGrade == "A+ SNIPER" && aiProb >= 0.70 && session == "NY_PM"
    }

    fun withRiskPlan(plan: RiskPlan): SignalRecord = copy(
        aiLeverage = plan.leverage,
        positionSizeUsdt = plan.positionSizeUsdt,
        marginUsdt = plan.marginUsdt,
        riskUsdt = plan.riskUsdt,
        riskPct = plan.riskPct,
        estProfitUsdt = plan.estProfitUsdt,
        positionQty = plan.positionQty,
        estLiqPrice = plan.estLiqPrice,
        riskGrade = plan.riskGrade,
        belowMinNotional = plan.belowMinNotional
    )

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
        put("core3Prob", core3Prob)
        put("btcCorr24", btcCorr24)
        put("btcCorr72", btcCorr72)
        put("btcBeta24", btcBeta24)
        put("btcBetaDown", btcBetaDown)
        put("btcLag1Corr", btcLag1Corr)
        put("rs24Pct", rs24Pct)
        put("btcResidualAlpha", btcResidualAlpha)
        put("btcImpulse1h", btcImpulse1h)
        put("setupValid", setupValid)
        put("rejectReason", rejectReason)
        put("fundingBps", fundingBps)
        put("obImbalance", obImbalance)
        put("createdAt", createdAt)
        put("ttlExpiresAt", ttlExpiresAt)
        put("aiLeverage", aiLeverage)
        put("positionSizeUsdt", positionSizeUsdt)
        put("marginUsdt", marginUsdt)
        put("riskUsdt", riskUsdt)
        put("riskPct", riskPct)
        put("estProfitUsdt", estProfitUsdt)
        put("positionQty", positionQty)
        put("estLiqPrice", estLiqPrice)
        put("riskGrade", riskGrade)
        put("rrProfile", rrProfile)
        put("marketRegime", marketRegime)
        put("tpReason", tpReason)
        put("slReason", slReason)
        put("vpPoc", vpPoc)
        put("vwap48", vwap48)
        put("fvgMagnetPrice", fvgMagnetPrice)
        put("obWallPrice", obWallPrice)
        put("structuralConfluence", structuralConfluence)
        put("liqTargetPrice", liqTargetPrice)
        put("liqSlShielded", liqSlShielded)
        put("oiDeltaPct", oiDeltaPct)
        put("spreadPct", spreadPct)
        put("tp1Price", tp1Price)
        put("tp1AlertSent", tp1AlertSent)
        put("exitWarnSent", exitWarnSent)
        put("tradeAdvisory", tradeAdvisory)
        put("belowMinNotional", belowMinNotional)
        put("targetRr", targetRr)
        put("maxHoldHours", maxHoldHours)
        put("sniperBypass", sniperBypass)
        put("pnlUsdt", pnlUsdt)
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
        for (i in 0 until FEATURE_COUNT) {
            val v = features.getOrElse(i) { 0.0 }
            fArr.put(if (v.isFinite()) v else 0.0)
        }
        put("features", fArr)
    }

    companion object {
        const val FEATURE_COUNT = 40

        fun fromJson(o: JSONObject): SignalRecord {
            val fArr = o.optJSONArray("features")
            val feats = DoubleArray(FEATURE_COUNT)
            if (fArr != null) {
                for (i in 0 until minOf(FEATURE_COUNT, fArr.length())) {
                    val v = fArr.optDouble(i, 0.0)
                    feats[i] = if (v.isFinite()) v else 0.0
                }
            }
            return SignalRecord(
                id = o.optString("id", ""),
                symbol = o.optString("symbol", "ZECUSDT"),
                mexcSymbol = o.optString("mexcSymbol", "ZEC_USDT"),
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
                core3Prob = o.optDouble("core3Prob", 0.55),
                btcCorr24 = o.optDouble("btcCorr24", 0.0),
                btcCorr72 = o.optDouble("btcCorr72", o.optDouble("btcCorr24", 0.0)),
                btcBeta24 = o.optDouble("btcBeta24", 1.0),
                btcBetaDown = o.optDouble("btcBetaDown", o.optDouble("btcBeta24", 1.2)),
                btcLag1Corr = o.optDouble("btcLag1Corr", 0.0),
                rs24Pct = o.optDouble("rs24Pct", 0.0),
                btcResidualAlpha = o.optDouble("btcResidualAlpha", 0.0),
                btcImpulse1h = o.optDouble("btcImpulse1h", 0.0),
                setupValid = o.optBoolean("setupValid", true),
                rejectReason = o.optString("rejectReason", ""),
                fundingBps = o.optDouble("fundingBps", 0.0),
                obImbalance = o.optDouble("obImbalance", 0.0),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                ttlExpiresAt = o.optLong("ttlExpiresAt", System.currentTimeMillis() + 900_000L),
                aiLeverage = o.optInt("aiLeverage", 5),
                positionSizeUsdt = o.optDouble("positionSizeUsdt", 0.0),
                marginUsdt = o.optDouble("marginUsdt", 0.0),
                riskUsdt = o.optDouble("riskUsdt", 0.0),
                riskPct = o.optDouble("riskPct", 0.0),
                estProfitUsdt = o.optDouble("estProfitUsdt", 0.0),
                positionQty = o.optDouble("positionQty", 0.0),
                estLiqPrice = o.optDouble("estLiqPrice", 0.0),
                riskGrade = o.optString("riskGrade", "B STANDARD"),
                rrProfile = o.optString("rrProfile", "P_S86"),
                marketRegime = o.optString("marketRegime", "RANGE_CHOP"),
                tpReason = o.optString("tpReason", "Структурна ціль"),
                slReason = o.optString("slReason", "Структурний стоп"),
                vpPoc = o.optDouble("vpPoc", 0.0),
                vwap48 = o.optDouble("vwap48", 0.0),
                fvgMagnetPrice = o.optDouble("fvgMagnetPrice", 0.0),
                obWallPrice = o.optDouble("obWallPrice", 0.0),
                structuralConfluence = o.optDouble("structuralConfluence", 0.0),
                liqTargetPrice = o.optDouble("liqTargetPrice", 0.0),
                liqSlShielded = o.optBoolean("liqSlShielded", false),
                oiDeltaPct = o.optDouble("oiDeltaPct", 0.0),
                spreadPct = o.optDouble("spreadPct", 0.0),
                tp1Price = o.optDouble("tp1Price", 0.0),
                tp1AlertSent = o.optBoolean("tp1AlertSent", false),
                exitWarnSent = o.optBoolean("exitWarnSent", false),
                tradeAdvisory = o.optString("tradeAdvisory", ""),
                belowMinNotional = o.optBoolean("belowMinNotional", false),
                targetRr = o.optDouble("targetRr", 0.354),
                maxHoldHours = o.optInt("maxHoldHours", 48),
                sniperBypass = o.optBoolean("sniperBypass", false),
                pnlUsdt = o.optDouble("pnlUsdt", 0.0),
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
    // Manual Deposit & AI Risk Management Caps
    val depositUsdt: Double = 500.0,
    val maxRiskPct: Double = 2.0,
    val maxLeverage: Int = 20,
    val maxMarginPctPerTrade: Double = 25.0,
    val rrMode: String = "AUTO",
    val s2TargetRr: Double = 3.0,
    // Core Strategy & Portfolio Filters
    val pDirThreshold: Double = 0.55,
    val nyOpenBoost: Double = 0.035,
    val dailyTarget: Int = 7,
    val maxSlots: Int = 6,
    val maxSameDir: Int = 3,
    val ddShieldEnabled: Boolean = true,
    val strictMakerFill: Boolean = true,
    val sniperBypassEnabled: Boolean = true,
    val liqSweepEnabled: Boolean = true,
    val liqSlShieldEnabled: Boolean = true,
    val hotCoinsEnabled: Boolean = true,
    val hotCoinsLimit: Int = 25,
    val m15KnifeGuardEnabled: Boolean = true,
    val maxSpreadPct: Double = 0.12,
    val minVolume24hUsd: Double = 15_000_000.0,
    val excludeMajorsAndTradFi: Boolean = true,
    val btcCorrGuardEnabled: Boolean = true,
    val wsBtcIntraGuardEnabled: Boolean = true,
    val maxDirBtcBeta: Double = 2.65,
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
        put("depositUsdt", depositUsdt)
        put("maxRiskPct", maxRiskPct)
        put("maxLeverage", maxLeverage)
        put("maxMarginPctPerTrade", maxMarginPctPerTrade)
        put("rrMode", rrMode)
        put("s2TargetRr", s2TargetRr)
        put("pDirThreshold", pDirThreshold)
        put("nyOpenBoost", nyOpenBoost)
        put("dailyTarget", dailyTarget)
        put("maxSlots", maxSlots)
        put("maxSameDir", maxSameDir)
        put("ddShieldEnabled", ddShieldEnabled)
        put("strictMakerFill", strictMakerFill)
        put("sniperBypassEnabled", sniperBypassEnabled)
        put("liqSweepEnabled", liqSweepEnabled)
        put("liqSlShieldEnabled", liqSlShieldEnabled)
        put("hotCoinsEnabled", hotCoinsEnabled)
        put("hotCoinsLimit", hotCoinsLimit)
        put("m15KnifeGuardEnabled", m15KnifeGuardEnabled)
        put("maxSpreadPct", maxSpreadPct)
        put("minVolume24hUsd", minVolume24hUsd)
        put("excludeMajorsAndTradFi", excludeMajorsAndTradFi)
        put("btcCorrGuardEnabled", btcCorrGuardEnabled)
        put("wsBtcIntraGuardEnabled", wsBtcIntraGuardEnabled)
        put("maxDirBtcBeta", maxDirBtcBeta)
        put("scanIntervalSec", scanIntervalSec)
        put("pcPort", pcPort)
        put("pcBroadcastEnabled", pcBroadcastEnabled)
        put("makerDiscountPct", makerDiscountPct)
        put("watchlistCsv", watchlistCsv)
    }

    companion object {
        const val LEGACY_MAJOR_WATCHLIST =
            "BTCUSDT,ETHUSDT,SOLUSDT,XRPUSDT,ZECUSDT,SUIUSDT,DOGEUSDT,AVAXUSDT,LINKUSDT,ADAUSDT,TONUSDT,APTUSDT,ARBUSDT,OPUSDT,NEARUSDT,INJUSDT,LTCUSDT,TRXUSDT,UNIUSDT,AAVEUSDT,DOTUSDT,TIAUSDT,SEIUSDT,FETUSDT,ENAUSDT"

        const val LEGACY_35_WATCHLIST =
            "ZECUSDT,INJUSDT,TIAUSDT,SEIUSDT,FETUSDT,ENAUSDT,WIFUSDT,JUPUSDT,PYTHUSDT,PENDLEUSDT,ONDOUSDT,RENDERUSDT,WLDUSDT,STRKUSDT,STXUSDT,IMXUSDT,RUNEUSDT,GRTUSDT,DYDXUSDT,GALAUSDT,SANDUSDT,CRVUSDT,LDOUSDT,MKRUSDT,ORDIUSDT,JTOUSDT,EIGENUSDT,ARUSDT,JASMYUSDT,NOTUSDT,BOMEUSDT,POPCATUSDT,PNUTUSDT,VIRTUALUSDT,TAOUSDT"

        const val LEGACY_45_WATCHLIST =
            "ZECUSDT,ONDOUSDT,MKRUSDT,CRVUSDT,JASMYUSDT,AXSUSDT,KASUSDT,CFXUSDT,CHZUSDT,SUSHIUSDT,APEUSDT,FETUSDT,RENDERUSDT,TAOUSDT,WLDUSDT,PENDLEUSDT,ENAUSDT,ETHFIUSDT,JUPUSDT,PYTHUSDT,JTOUSDT,EIGENUSDT,STRKUSDT,ZKUSDT,ZROUSDT,TIAUSDT,DYMUSDT,MANTAUSDT,AEVOUSDT,WUSDT,IOUSDT,GALAUSDT,SANDUSDT,WIFUSDT,POPCATUSDT,PNUTUSDT,BOMEUSDT,BRETTUSDT,NEIROUSDT,MEWUSDT,TURBOUSDT,NOTUSDT,VIRTUALUSDT,FLOKIUSDT,BONKUSDT"

        // Curated 75 Optimal Mid-Cap MEXC Futures Altcoins (+ up to 25 Hot Coins = 100-coin liquid Mid-Cap pool!)
        const val DEFAULT_WATCHLIST =
            "ZECUSDT,ONDOUSDT,MKRUSDT,CRVUSDT,JASMYUSDT,AXSUSDT,KASUSDT,CFXUSDT,CHZUSDT,SUSHIUSDT,APEUSDT,COMPUSDT,SNXUSDT,LDOUSDT,CAKEUSDT,FETUSDT,RENDERUSDT,TAOUSDT,WLDUSDT,PENDLEUSDT,ENAUSDT,ETHFIUSDT,JUPUSDT,PYTHUSDT,JTOUSDT,EIGENUSDT,STRKUSDT,ZKUSDT,ZROUSDT,AKTUSDT,ARKMUSDT,AIXBTUSDT,GRASSUSDT,IOSTUSDT,LPTUSDT,TIAUSDT,DYMUSDT,MANTAUSDT,AEVOUSDT,WUSDT,IOUSDT,GALAUSDT,SANDUSDT,MANAUSDT,ENJUSDT,FLOWUSDT,ROSEUSDT,MINAUSDT,KAVAUSDT,THETAUSDT,EGLDUSDT,ENSUSDT,BLURUSDT,GMTUSDT,MAGICUSDT,WIFUSDT,POPCATUSDT,PNUTUSDT,BOMEUSDT,BRETTUSDT,NEIROUSDT,MEWUSDT,TURBOUSDT,NOTUSDT,VIRTUALUSDT,FLOKIUSDT,BONKUSDT,MOODENGUSDT,GOATUSDT,CHILLGUYUSDT,ACTUSDT,PENGUUSDT,DOGSUSDT,FARTCOINUSDT,TRUMPUSDT"
    }
}
