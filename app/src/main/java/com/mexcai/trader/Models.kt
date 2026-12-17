package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

object ExchangeConfig {
    const val MEXC = "MEXC"
    const val BYBIT = "BYBIT"
    const val BINANCE = "BINANCE"

    fun normalize(raw: String?): String = when (raw?.trim()?.uppercase(Locale.US)) {
        BYBIT -> BYBIT
        BINANCE -> BINANCE
        else -> MEXC
    }

    fun displayName(exchange: String?): String = when (normalize(exchange)) {
        BYBIT -> "Bybit"
        BINANCE -> "Binance"
        else -> "MEXC"
    }

    fun wsStateTag(exchange: String?): String = when (normalize(exchange)) {
        BYBIT -> "WS_BYBIT"
        BINANCE -> "WS_BINANCE"
        else -> "WS_MEXC"
    }

    fun toMexcPair(symbol: String): String {
        val clean = symbol.trim().uppercase(Locale.US).replace("_", "")
        return if (clean.endsWith("USDT")) clean.removeSuffix("USDT") + "_USDT" else clean
    }

    fun toLinearContractSymbol(symbol: String): String {
        val clean = symbol.trim().uppercase(Locale.US).replace("_", "")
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

    fun formatPairSymbol(exchange: String?, symbol: String): String {
        return when (normalize(exchange)) {
            BYBIT, BINANCE -> toLinearContractSymbol(symbol)
            else -> toMexcPair(symbol)
        }
    }

    fun webFuturesUrl(exchange: String?, symbol: String): String {
        val norm = normalize(exchange)
        return when (norm) {
            BYBIT -> "https://www.bybit.com/trade/usdt/${toLinearContractSymbol(symbol)}"
            BINANCE -> "https://www.binance.com/en/futures/${toLinearContractSymbol(symbol)}"
            else -> "https://futures.mexc.com/exchange/${toMexcPair(symbol)}"
        }
    }

    fun androidPackages(exchange: String?): List<String> = when (normalize(exchange)) {
        BYBIT -> listOf(
            "com.bybit.app",
            "com.bybit.global",
            "com.bybit.app.lite"
        )
        BINANCE -> listOf(
            "com.binance.dev",
            "com.binance.android",
            "com.binance.us"
        )
        else -> listOf(
            "com.mexcpro.client",
            "com.mexc.global",
            "com.mexc.exchange",
            "com.mexc.pro",
            "com.mxc.global",
            "com.mxc.exchange",
            "com.mexc.client",
            "com.mexc.app",
            "com.mexcglobal.client"
        )
    }

    fun deepLinkUris(exchange: String?): List<String> = when (normalize(exchange)) {
        BYBIT -> listOf("bybitapp://", "bybit://")
        BINANCE -> listOf("bnc://app.binance.com/futures", "bnc://", "binance://")
        else -> listOf("mexc://")
    }

    fun defaultWatchlist(exchange: String?): String = when (normalize(exchange)) {
        BYBIT -> AppSettings.DEFAULT_WATCHLIST_BYBIT
        BINANCE -> AppSettings.DEFAULT_WATCHLIST_BINANCE
        else -> AppSettings.DEFAULT_WATCHLIST
    }

    // Verified Dec-2026 VIP0 Perpetual Futures fee schedules (fractional: 0.0002 = 0.02%)
    fun makerFeeFrac(exchange: String?): Double = when (normalize(exchange)) {
        BYBIT -> 0.00020
        BINANCE -> 0.00020
        else -> 0.00000
    }

    fun takerFeeFrac(exchange: String?): Double = when (normalize(exchange)) {
        BYBIT -> 0.00055
        BINANCE -> 0.00050
        else -> 0.00020
    }

    // Minimum TP distance floor (% of entry): stretched on paid-fee exchanges so fees never eat scalps
    fun minTpFloorPct(exchange: String?): Double = when (normalize(exchange)) {
        BYBIT -> 0.0072
        BINANCE -> 0.0070
        else -> 0.0050
    }

    // Expected blended round-trip fee drag expressed in R (72% Maker+Maker TP, 28% Maker+Taker SL)
    fun estimatedFeeDragR(exchange: String?, slDistFrac: Double): Double {
        val safeSl = slDistFrac.coerceAtLeast(0.005)
        val mk = makerFeeFrac(exchange)
        val tk = takerFeeFrac(exchange)
        val avgRoundTrip = 0.72 * (2.0 * mk) + 0.28 * (mk + tk)
        return (avgRoundTrip / safeSl).coerceIn(0.0, 0.25)
    }
}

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
        "SPXUSDT", "NDXUSDT", "USOILUSDT", "UKOILUSDT", "WTIUSDT", "BRENTUSDT", "XPTUSDT", "XPDUSDT", "NATGASUSDT", "COPPERUSDT", "BTCSTUSDT", "BTCDOMUSDT", "DEFIUSDT",
        // Tokenized Equities / Leveraged ETFs / Pre-IPO Stock Perps (excluded from crypto alpha universe in v26.9)
        "NVIDIAUSDT", "NVDAUSDT", "TSLAUSDT", "AAPLUSDT", "MSFTUSDT", "AMZNUSDT",
        "METAUSDT", "GOOGLUSDT", "GOOGUSDT", "COINUSDT", "MSTRUSDT", "NFLXUSDT",
        "AMDUSDT", "PLTRUSDT", "QQQUSDT", "SPYUSDT", "INTCUSDT", "HOODUSDT",
        "KORUUSDT", "SOXLUSDT", "SOXSUSDT", "TQQQUSDT", "SQQQUSDT", "UVXYUSDT",
        "ANTHROPICUSDT", "OPENAIUSDT", "SPACEXUSDT", "STRIPEUSDT", "CRCLUSDT", "FIGMAUSDT"
    )

    fun isMajor(symbol: String): Boolean {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        return EXCLUDED_MAJORS.contains(norm)
    }

    fun isTradFi(symbol: String): Boolean {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        return EXCLUDED_TRADFI.contains(norm) ||
            norm.endsWith("STOCKUSDT") || norm.endsWith("ETFUSDT") || norm.endsWith("OILUSDT") ||
            norm.startsWith("XAU") || norm.startsWith("XAG") || norm.startsWith("USD") ||
            norm.startsWith("EUR") || norm.startsWith("GBP") || norm.startsWith("JPY")
    }

    val EXCLUDED_DELISTED = setOf(
        "MKRUSDT", "EOSUSDT", "FTMUSDT", "OCEANUSDT", "AGIXUSDT", "RNDRUSDT", "OMGUSDT", "LUNAUSDT"
    )

    fun isDelisted(symbol: String): Boolean {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        return EXCLUDED_DELISTED.contains(norm)
    }

    fun isExcluded(symbol: String): Boolean {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        return norm == "BTCUSDT" || isTradFi(norm) || isDelisted(norm)
    }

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
    val exchange: String = ExchangeConfig.MEXC,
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
    var tp1Reason: String = "",
    var tp1ClosePct: Int = 0,
    var tp1AlertSent: Boolean = false,
    var tp2Price: Double = 0.0,
    var tp2Reason: String = "",
    var tp2ClosePct: Int = 0,
    var tp2AlertSent: Boolean = false,
    var breakevenPrice: Double = 0.0,
    var tp1HitRecorded: Boolean = false,
    var tp1FillPrice: Double = 0.0,
    var tp2HitRecorded: Boolean = false,
    var tp2FillPrice: Double = 0.0,
    var slMovedToBe: Boolean = false,
    var activeSlPrice: Double = 0.0,
    var trailingSlActive: Boolean = false,
    var pyramidTriggered: Boolean = false,
    var pyramidEntryPrice: Double = 0.0,
    var nextFundingTime: Long = 0L,
    var accruedFundingPct: Double = 0.0,
    var aiRiskMult: Double = 1.0,
    var aiRiskReason: String = "",
    var exitWarnSent: Boolean = false,
    var tradeAdvisory: String = "",
    var entryTimingStatus: String = "WAIT_PULLBACK",
    var entryTimingLabel: String = "⏳ Чекай підходу до Maker",
    var entryTimingScore: Int = 50,
    var entryAlertSent: Boolean = false,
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

    fun effectiveSlPrice(): Double = if (activeSlPrice > 0.0) activeSlPrice else slPrice

    fun isOpenTrailStrategy(): Boolean =
        strategy == "S1_4H_SQUEEZE" || strategy == "T1_96H_NO_BEAR" || strategy == "T1_96H_CLEAN"

    fun passesMinGrade(minGrade: String): Boolean = when (minGrade.trim().uppercase(Locale.US)) {
        "A_ONLY" -> riskGrade.startsWith("A")
        "B_PLUS" -> riskGrade.startsWith("A") || riskGrade.startsWith("B")
        else -> true
    }

    fun remainingWeightFrac(): Double {
        var rem = 1.0
        if (tp1HitRecorded && tp1Price > 0.0) {
            val p1 = (if (tp1ClosePct > 0) tp1ClosePct else 45).coerceIn(10, 80) / 100.0
            rem -= p1
        }
        if (tp2HitRecorded && tp2Price > 0.0) {
            val p2 = (if (tp2ClosePct > 0) tp2ClosePct else 35).coerceIn(10, 80) / 100.0
            rem -= p2
        }
        return rem.coerceIn(0.10, 1.0)
    }

    /**
     * Computes exact partial-weighted (pnlPct, pnlR, pnlUsdt) when closing remaining position at finalExitPrice.
     */
    fun estimateFundingAccrualPct(exitTsMs: Long = System.currentTimeMillis()): Double {
        val startTs = when {
            userEnteredAt > 0L -> userEnteredAt
            makerFilledAt > 0L -> makerFilledAt
            else -> createdAt
        }
        if (startTs <= 0L || exitTsMs <= startTs || !fundingBps.isFinite() || fundingBps == 0.0) return 0.0
        val eightH = 8L * 3600L * 1000L
        val payments = ((exitTsMs / eightH) - (startTs / eightH)).coerceIn(0L, 20L).toInt()
        if (payments <= 0) return 0.0
        val dirSign = if (direction == "LONG") -1.0 else 1.0
        val avgWeight = (1.0 + remainingWeightFrac()) * 0.5
        val perPaymentPct = fundingBps / 100.0
        return (dirSign * perPaymentPct * payments.toDouble() * avgWeight).coerceIn(-3.0, 3.0)
    }

    fun computeWeightedOutcome(
        finalExitPrice: Double,
        finalIsTakerExit: Boolean = false,
        includeFunding: Boolean = true,
        exitTsMs: Long = System.currentTimeMillis()
    ): Triple<Double, Double, Double> {
        val baseEntry = when {
            userEntryPrice > 0.0 -> userEntryPrice
            makerEntryPrice > 0.0 -> makerEntryPrice
            else -> entryPrice
        }
        if (!baseEntry.isFinite() || baseEntry <= 0.0) return Triple(0.0, 0.0, 0.0)
        val origRiskDist = kotlin.math.abs(baseEntry - slPrice).coerceAtLeast(baseEntry * 0.005)
        val slFrac = (origRiskDist / baseEntry).coerceAtLeast(0.005)
        val isLong = direction == "LONG"

        val mkFee = ExchangeConfig.makerFeeFrac(exchange)
        val tkFee = ExchangeConfig.takerFeeFrac(exchange)
        val makerExitFeeFrac = 2.0 * mkFee
        val takerExitFeeFrac = mkFee + tkFee

        fun legNetPct(px: Double, isTaker: Boolean): Double {
            val gross = if (isLong) ((px - baseEntry) / baseEntry) * 100.0 else ((baseEntry - px) / baseEntry) * 100.0
            val feePct = (if (isTaker) takerExitFeeFrac else makerExitFeeFrac) * 100.0
            return gross - feePct
        }
        fun legNetR(px: Double, isTaker: Boolean): Double {
            val grossR = if (isLong) (px - baseEntry) / origRiskDist else (baseEntry - px) / origRiskDist
            val feeR = (if (isTaker) takerExitFeeFrac else makerExitFeeFrac) / slFrac
            return grossR - feeR
        }

        var remW = 1.0
        var wPct = 0.0
        var wR = 0.0

        if (tp1HitRecorded && tp1Price > 0.0) {
            val p1 = (if (tp1ClosePct > 0) tp1ClosePct else 45).coerceIn(10, 80) / 100.0
            val px1 = if (tp1FillPrice > 0.0) tp1FillPrice else tp1Price
            wPct += p1 * legNetPct(px1, false)
            wR += p1 * legNetR(px1, false)
            remW -= p1
        }
        if (tp2HitRecorded && tp2Price > 0.0) {
            val p2 = (if (tp2ClosePct > 0) tp2ClosePct else 35).coerceIn(10, 80) / 100.0
            val px2 = if (tp2FillPrice > 0.0) tp2FillPrice else tp2Price
            val effP2 = minOf(p2, remW)
            wPct += effP2 * legNetPct(px2, false)
            wR += effP2 * legNetR(px2, false)
            remW -= effP2
        }
        if (remW > 0.0) {
            wPct += remW * legNetPct(finalExitPrice, finalIsTakerExit)
            wR += remW * legNetR(finalExitPrice, finalIsTakerExit)
        }
        if (pyramidTriggered && pyramidEntryPrice.isFinite() && pyramidEntryPrice > 0.0) {
            val addMult = 0.50
            val addGrossPct = if (isLong) ((finalExitPrice - pyramidEntryPrice) / pyramidEntryPrice) * 100.0
            else ((pyramidEntryPrice - finalExitPrice) / pyramidEntryPrice) * 100.0
            val addFeePct = (if (finalIsTakerExit) takerExitFeeFrac else makerExitFeeFrac) * 100.0
            val addGrossR = if (isLong) (finalExitPrice - pyramidEntryPrice) / origRiskDist
            else (pyramidEntryPrice - finalExitPrice) / origRiskDist
            val addFeeR = (if (finalIsTakerExit) takerExitFeeFrac else makerExitFeeFrac) / slFrac
            wPct += addMult * (addGrossPct - addFeePct)
            wR += addMult * (addGrossR - addFeeR)
        }
        if (includeFunding) {
            val fundPct = estimateFundingAccrualPct(exitTsMs)
            wPct += fundPct
            wR += (fundPct / 100.0) / slFrac
        }
        val wUsdt = if (positionSizeUsdt > 0.0) {
            positionSizeUsdt * (wPct / 100.0)
        } else if (riskUsdt > 0.0) {
            riskUsdt * wR
        } else 0.0
        return Triple(wPct, wR, wUsdt)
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
        belowMinNotional = plan.belowMinNotional,
        aiRiskMult = plan.aiRiskMult,
        aiRiskReason = plan.aiRiskReason
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("symbol", symbol)
        put("mexcSymbol", mexcSymbol)
        put("exchange", ExchangeConfig.normalize(exchange))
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
        put("tp1Reason", tp1Reason)
        put("tp1ClosePct", tp1ClosePct)
        put("tp1AlertSent", tp1AlertSent)
        put("tp2Price", tp2Price)
        put("tp2Reason", tp2Reason)
        put("tp2ClosePct", tp2ClosePct)
        put("tp2AlertSent", tp2AlertSent)
        put("breakevenPrice", breakevenPrice)
        put("tp1HitRecorded", tp1HitRecorded)
        put("tp1FillPrice", tp1FillPrice)
        put("tp2HitRecorded", tp2HitRecorded)
        put("tp2FillPrice", tp2FillPrice)
        put("slMovedToBe", slMovedToBe)
        put("activeSlPrice", activeSlPrice)
        put("trailingSlActive", trailingSlActive)
        put("pyramidTriggered", pyramidTriggered)
        put("pyramidEntryPrice", pyramidEntryPrice)
        put("nextFundingTime", nextFundingTime)
        put("accruedFundingPct", accruedFundingPct)
        put("aiRiskMult", aiRiskMult)
        put("aiRiskReason", aiRiskReason)
        put("exitWarnSent", exitWarnSent)
        put("tradeAdvisory", tradeAdvisory)
        put("entryTimingStatus", entryTimingStatus)
        put("entryTimingLabel", entryTimingLabel)
        put("entryTimingScore", entryTimingScore)
        put("entryAlertSent", entryAlertSent)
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
                exchange = ExchangeConfig.normalize(o.optString("exchange", ExchangeConfig.MEXC)),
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
                tp1Reason = o.optString("tp1Reason", ""),
                tp1ClosePct = o.optInt("tp1ClosePct", if (o.optDouble("tp1Price", 0.0) > 0.0) 45 else 0),
                tp1AlertSent = o.optBoolean("tp1AlertSent", false),
                tp2Price = o.optDouble("tp2Price", 0.0),
                tp2Reason = o.optString("tp2Reason", ""),
                tp2ClosePct = o.optInt("tp2ClosePct", 0),
                tp2AlertSent = o.optBoolean("tp2AlertSent", false),
                breakevenPrice = o.optDouble("breakevenPrice", 0.0),
                tp1HitRecorded = o.optBoolean("tp1HitRecorded", false),
                tp1FillPrice = o.optDouble("tp1FillPrice", 0.0),
                tp2HitRecorded = o.optBoolean("tp2HitRecorded", false),
                tp2FillPrice = o.optDouble("tp2FillPrice", 0.0),
                slMovedToBe = o.optBoolean("slMovedToBe", false),
                activeSlPrice = o.optDouble("activeSlPrice", 0.0),
                trailingSlActive = o.optBoolean("trailingSlActive", false),
                pyramidTriggered = o.optBoolean("pyramidTriggered", false),
                pyramidEntryPrice = o.optDouble("pyramidEntryPrice", 0.0),
                nextFundingTime = o.optLong("nextFundingTime", 0L),
                accruedFundingPct = o.optDouble("accruedFundingPct", 0.0),
                aiRiskMult = o.optDouble("aiRiskMult", 1.0),
                aiRiskReason = o.optString("aiRiskReason", ""),
                exitWarnSent = o.optBoolean("exitWarnSent", false),
                tradeAdvisory = o.optString("tradeAdvisory", ""),
                entryTimingStatus = o.optString("entryTimingStatus", "WAIT_PULLBACK"),
                entryTimingLabel = o.optString("entryTimingLabel", "⏳ Чекай підходу до Maker"),
                entryTimingScore = o.optInt("entryTimingScore", 50),
                entryAlertSent = o.optBoolean("entryAlertSent", false),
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
    val exchange: String = ExchangeConfig.MEXC,
    val githubOwner: String = "vysochak1-collab",
    val githubRepo: String = "mexc-ai-trader",
    val githubToken: String = "",
    val telegramBotToken: String = "",
    val telegramChatId: String = "",
    val telegramEnabled: Boolean = false,
    // Manual Deposit & AI Risk Management Caps
    val depositUsdt: Double = 500.0,
    val maxRiskPct: Double = 1.5,
    val maxLeverage: Int = 20,
    val maxMarginPctPerTrade: Double = 25.0,
    val rrMode: String = "AUTO",
    val s2TargetRr: Double = 3.0,
    // Core Strategy & Portfolio Filters
    val pDirThreshold: Double = 0.59,
    val nyOpenBoost: Double = 0.035,
    val dailyTarget: Int = 4,
    val maxSlots: Int = 4,
    val maxSameDir: Int = 2,
    val ddShieldEnabled: Boolean = false,
    val strictMakerFill: Boolean = true,
    val sniperBypassEnabled: Boolean = false,
    val liqSweepEnabled: Boolean = true,
    val liqSlShieldEnabled: Boolean = true,
    val hotCoinsEnabled: Boolean = true,
    val hotCoinsLimit: Int = 150,
    val m15KnifeGuardEnabled: Boolean = false,
    val maxSpreadPct: Double = 0.12,
    val minVolume24hUsd: Double = 2_000_000.0,
    val excludeMajorsAndTradFi: Boolean = true,
    val btcCorrGuardEnabled: Boolean = true,
    val wsBtcIntraGuardEnabled: Boolean = true,
    val maxDirBtcBeta: Double = 2.65,
    val scanIntervalSec: Int = 60,
    val pcPort: Int = 8765,
    val pcBroadcastEnabled: Boolean = true,
    val makerDiscountPct: Double = 0.0012,
    val watchlistCsv: String = DEFAULT_WATCHLIST,
    // v25.9 Pro AI Risk, Daily Loss Cap, Grade Filter, Recovery 2x & Weekly Auto-Compound
    val minSignalGrade: String = "ALL",
    val dailyLossCapEnabled: Boolean = true,
    val dailyLossCapR: Double = 3.0,
    val dailyLossCapPct: Double = 5.0,
    val recovery2xEnabled: Boolean = false,
    val aiAutoRiskScaleEnabled: Boolean = false,
    val aiAutoRiskMaxPct: Double = 2.75,
    val aiAutoRiskMinTrades: Int = 30,
    val weeklyAutoCompoundEnabled: Boolean = true,
    val weeklyCompoundSharePct: Double = 100.0,
    val lastWeeklyCompoundKey: String = "",
    val lastWeeklyAddedUsdt: Double = 0.0,
    val lastWeeklyCompoundAt: Long = 0L,
    val trailingStopEnabled: Boolean = true,
    val macroNewsGuardEnabled: Boolean = true,
    val autoRestartOnBoot: Boolean = true,
    val fundingInPnlEnabled: Boolean = true,
    val sleepGuardEnabled: Boolean = true,
    val pyramidEnabled: Boolean = true
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("exchange", ExchangeConfig.normalize(exchange))
        put("exchangeLabel", ExchangeConfig.displayName(exchange))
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
        put("minSignalGrade", minSignalGrade)
        put("dailyLossCapEnabled", dailyLossCapEnabled)
        put("dailyLossCapR", dailyLossCapR)
        put("dailyLossCapPct", dailyLossCapPct)
        put("recovery2xEnabled", recovery2xEnabled)
        put("aiAutoRiskScaleEnabled", aiAutoRiskScaleEnabled)
        put("aiAutoRiskMaxPct", aiAutoRiskMaxPct)
        put("aiAutoRiskMinTrades", aiAutoRiskMinTrades)
        put("weeklyAutoCompoundEnabled", weeklyAutoCompoundEnabled)
        put("weeklyCompoundSharePct", weeklyCompoundSharePct)
        put("lastWeeklyCompoundKey", lastWeeklyCompoundKey)
        put("lastWeeklyAddedUsdt", lastWeeklyAddedUsdt)
        put("lastWeeklyCompoundAt", lastWeeklyCompoundAt)
        put("trailingStopEnabled", trailingStopEnabled)
        put("macroNewsGuardEnabled", macroNewsGuardEnabled)
        put("autoRestartOnBoot", autoRestartOnBoot)
        put("fundingInPnlEnabled", fundingInPnlEnabled)
        put("sleepGuardEnabled", sleepGuardEnabled)
        put("pyramidEnabled", pyramidEnabled)
    }

    companion object {
        const val LEGACY_MAJOR_WATCHLIST =
            "BTCUSDT,ETHUSDT,SOLUSDT,XRPUSDT,ZECUSDT,SUIUSDT,DOGEUSDT,AVAXUSDT,LINKUSDT,ADAUSDT,TONUSDT,APTUSDT,ARBUSDT,OPUSDT,NEARUSDT,INJUSDT,LTCUSDT,TRXUSDT,UNIUSDT,AAVEUSDT,DOTUSDT,TIAUSDT,SEIUSDT,FETUSDT,ENAUSDT"

        const val LEGACY_35_WATCHLIST =
            "ZECUSDT,INJUSDT,TIAUSDT,SEIUSDT,FETUSDT,ENAUSDT,WIFUSDT,JUPUSDT,PYTHUSDT,PENDLEUSDT,ONDOUSDT,RENDERUSDT,WLDUSDT,STRKUSDT,STXUSDT,IMXUSDT,RUNEUSDT,GRTUSDT,DYDXUSDT,GALAUSDT,SANDUSDT,CRVUSDT,LDOUSDT,SKYUSDT,ORDIUSDT,JTOUSDT,EIGENUSDT,ARUSDT,JASMYUSDT,NOTUSDT,BOMEUSDT,POPCATUSDT,PNUTUSDT,VIRTUALUSDT,TAOUSDT"

        const val LEGACY_45_WATCHLIST =
            "ZECUSDT,ONDOUSDT,SKYUSDT,CRVUSDT,JASMYUSDT,AXSUSDT,KASUSDT,CFXUSDT,CHZUSDT,SUSHIUSDT,APEUSDT,FETUSDT,RENDERUSDT,TAOUSDT,WLDUSDT,PENDLEUSDT,ENAUSDT,ETHFIUSDT,JUPUSDT,PYTHUSDT,JTOUSDT,EIGENUSDT,STRKUSDT,ZKUSDT,ZROUSDT,TIAUSDT,DYMUSDT,MANTAUSDT,AEVOUSDT,WUSDT,IOUSDT,GALAUSDT,SANDUSDT,WIFUSDT,POPCATUSDT,PNUTUSDT,BOMEUSDT,BRETTUSDT,NEIROUSDT,MEWUSDT,TURBOUSDT,NOTUSDT,VIRTUALUSDT,FLOKIUSDT,BONKUSDT"

        // Curated 75 Optimal Mid-Cap MEXC Futures Altcoins (+ up to 25 Hot Coins = 100-coin liquid Mid-Cap pool!)
        const val DEFAULT_WATCHLIST =
            "ETHUSDT,SOLUSDT,XRPUSDT,BNBUSDT,DOGEUSDT,ADAUSDT,AVAXUSDT,LINKUSDT,SUIUSDT,TONUSDT,DOTUSDT,LTCUSDT,NEARUSDT,APTUSDT,UNIUSDT,AAVEUSDT,ARBUSDT,OPUSDT,PEPEUSDT,SHIBUSDT,ORDIUSDT,RLCUSDT,APEUSDT,FLOWUSDT,MANTAUSDT,JTOUSDT,DASHUSDT,ZECUSDT,GALAUSDT,PENDLEUSDT,GRTUSDT,ZILUSDT,ONDOUSDT,SKYUSDT,CRVUSDT,JASMYUSDT,AXSUSDT,KASUSDT,CFXUSDT,CHZUSDT,SUSHIUSDT,COMPUSDT,SNXUSDT,LDOUSDT,CAKEUSDT,FETUSDT,RENDERUSDT,TAOUSDT,WLDUSDT,ENAUSDT,ETHFIUSDT,JUPUSDT,PYTHUSDT,EIGENUSDT,STRKUSDT,ZKUSDT,ZROUSDT,AKTUSDT,ARKMUSDT,AIXBTUSDT,GRASSUSDT,IOSTUSDT,LPTUSDT,TIAUSDT,DYMUSDT,AEVOUSDT,WUSDT,IOUSDT,SANDUSDT,MANAUSDT,ENJUSDT,ROSEUSDT,MINAUSDT,KAVAUSDT,THETAUSDT,EGLDUSDT,ENSUSDT,BLURUSDT,GMTUSDT,MAGICUSDT,WIFUSDT,POPCATUSDT,PNUTUSDT,BOMEUSDT,BRETTUSDT,NEIROUSDT,MEWUSDT,TURBOUSDT,NOTUSDT,VIRTUALUSDT,FLOKIUSDT,BONKUSDT,INJUSDT,SEIUSDT,STXUSDT,IMXUSDT,RUNEUSDT,HYPEUSDT,DYDXUSDT,GMXUSDT"

        // Curated 75 Liquid Mid-Cap Bybit V5 Linear USDT Perpetuals
        const val DEFAULT_WATCHLIST_BYBIT =
            "ZECUSDT,ONDOUSDT,SKYUSDT,CRVUSDT,JASMYUSDT,AXSUSDT,KASUSDT,CFXUSDT,CHZUSDT,SUSHIUSDT,APEUSDT,COMPUSDT,SNXUSDT,LDOUSDT,CAKEUSDT,FETUSDT,RENDERUSDT,TAOUSDT,WLDUSDT,PENDLEUSDT,ENAUSDT,ETHFIUSDT,JUPUSDT,PYTHUSDT,JTOUSDT,EIGENUSDT,STRKUSDT,ZKUSDT,ZROUSDT,AKTUSDT,ARKMUSDT,AIXBTUSDT,GRASSUSDT,IOSTUSDT,LPTUSDT,TIAUSDT,DYMUSDT,MANTAUSDT,AEVOUSDT,WUSDT,IOUSDT,GALAUSDT,SANDUSDT,MANAUSDT,ENJUSDT,FLOWUSDT,ROSEUSDT,MINAUSDT,KAVAUSDT,THETAUSDT,EGLDUSDT,ENSUSDT,BLURUSDT,GMTUSDT,MAGICUSDT,WIFUSDT,POPCATUSDT,PNUTUSDT,BOMEUSDT,BRETTUSDT,MEWUSDT,NOTUSDT,VIRTUALUSDT,1000FLOKIUSDT,1000BONKUSDT,MOODENGUSDT,GOATUSDT,CHILLGUYUSDT,ACTUSDT,PENGUUSDT,DOGSUSDT,FARTCOINUSDT,TRUMPUSDT,INJUSDT,SEIUSDT"

        // Curated 75 Liquid Mid-Cap Binance USDT-M Futures Perpetuals
        const val DEFAULT_WATCHLIST_BINANCE =
            "ZECUSDT,ONDOUSDT,SKYUSDT,CRVUSDT,JASMYUSDT,AXSUSDT,KASUSDT,CFXUSDT,CHZUSDT,SUSHIUSDT,APEUSDT,COMPUSDT,SNXUSDT,LDOUSDT,CAKEUSDT,FETUSDT,RENDERUSDT,TAOUSDT,WLDUSDT,PENDLEUSDT,ENAUSDT,ETHFIUSDT,JUPUSDT,PYTHUSDT,JTOUSDT,EIGENUSDT,STRKUSDT,ZKUSDT,ZROUSDT,AKTUSDT,ARKMUSDT,AIXBTUSDT,GRASSUSDT,IOSTUSDT,LPTUSDT,TIAUSDT,DYMUSDT,MANTAUSDT,AEVOUSDT,WUSDT,IOUSDT,GALAUSDT,SANDUSDT,MANAUSDT,ENJUSDT,FLOWUSDT,ROSEUSDT,MINAUSDT,KAVAUSDT,THETAUSDT,EGLDUSDT,ENSUSDT,BLURUSDT,GMTUSDT,MAGICUSDT,WIFUSDT,POPCATUSDT,PNUTUSDT,BOMEUSDT,BRETTUSDT,NEIROUSDT,MEWUSDT,TURBOUSDT,NOTUSDT,VIRTUALUSDT,1000FLOKIUSDT,1000BONKUSDT,MOODENGUSDT,GOATUSDT,ACTUSDT,PENGUUSDT,DOGSUSDT,TRUMPUSDT,INJUSDT,SEIUSDT"
    }
}
