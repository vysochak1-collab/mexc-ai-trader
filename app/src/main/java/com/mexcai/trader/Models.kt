package com.mexcai.trader

import org.json.JSONObject
import java.util.Locale

object ExchangeConfig {
    const val MEXC = "MEXC"
    const val BYBIT = "BYBIT"
    const val BINANCE = "BINANCE"

    fun normalize(raw: String?): String = when (raw?.trim()?.uppercase(Locale.US)) {
        "BYBIT" -> BYBIT
        "BINANCE" -> BINANCE
        else -> MEXC
    }

    fun displayName(exchange: String?): String = when (normalize(exchange)) {
        BYBIT -> "Bybit"
        BINANCE -> "Binance"
        else -> "MEXC"
    }

    fun wsStateTag(exchange: String?): String = when (normalize(exchange)) {
        BYBIT -> "BYBIT_WS"
        BINANCE -> "BINANCE_WS"
        else -> "MEXC_WS"
    }

    fun toMexcPair(symbol: String): String {
        val clean = symbol.trim().uppercase(Locale.US).replace("-", "_").replace("/", "_")
        return if (clean.contains("_")) clean else if (clean.endsWith("USDT")) clean.dropLast(4) + "_USDT" else "${clean}_USDT"
    }

    fun toLinearContractSymbol(symbol: String): String {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "").replace("-", "").replace("/", "")
        return if (norm.endsWith("USDT")) norm else "${norm}USDT"
    }

    fun formatPairSymbol(exchange: String?, symbol: String): String = when (normalize(exchange)) {
        MEXC -> toMexcPair(symbol)
        else -> toLinearContractSymbol(symbol)
    }

    fun webFuturesUrl(exchange: String?, symbol: String): String = when (normalize(exchange)) {
        BYBIT -> "https://www.bybit.com/trade/usdt/${toLinearContractSymbol(symbol)}"
        BINANCE -> "https://www.binance.com/en/futures/${toLinearContractSymbol(symbol)}"
        else -> "https://www.mexc.com/futures/${toMexcPair(symbol)}"
    }

    fun androidPackages(exchange: String?): List<String> = when (normalize(exchange)) {
        BYBIT -> listOf("com.bybit.app", "com.bybit.global")
        BINANCE -> listOf("com.binance.dev", "com.binance.app")
        else -> listOf("com.mexcpro.client", "com.mexc.app", "com.mxc.matcha", "com.mexc.global")
    }

    fun deepLinkUris(exchange: String?): List<String> = when (normalize(exchange)) {
        BYBIT -> listOf("bybitapp://", "bybit://")
        BINANCE -> listOf("bnc://app.binance.com/trade/futures", "binance://")
        else -> listOf("mexc://", "mxc://")
    }

    fun defaultWatchlist(exchange: String?): String = when (normalize(exchange)) {
        BYBIT -> AppSettings.DEFAULT_WATCHLIST_BYBIT
        BINANCE -> AppSettings.DEFAULT_WATCHLIST_BINANCE
        else -> AppSettings.DEFAULT_WATCHLIST
    }

    @Volatile
    private var dynamicMexcMakerFees: Map<String, Double> = emptyMap()

    @Volatile
    private var dynamicMexcTakerFees: Map<String, Double> = emptyMap()

    fun updateMexcContractFees(makerFees: Map<String, Double>, takerFees: Map<String, Double>) {
        if (makerFees.isNotEmpty()) dynamicMexcMakerFees = makerFees
        if (takerFees.isNotEmpty()) dynamicMexcTakerFees = takerFees
    }

    fun makerFeeFrac(exchange: String?, symbol: String = ""): Double = when (normalize(exchange)) {
        BYBIT -> 0.00020
        BINANCE -> 0.00020
        else -> {
            val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
            if (norm.isNotBlank()) dynamicMexcMakerFees[norm]?.coerceIn(0.0, 0.002) ?: 0.00000 else 0.00000
        }
    }

    fun takerFeeFrac(exchange: String?, symbol: String = ""): Double = when (normalize(exchange)) {
        BYBIT -> 0.00055
        BINANCE -> 0.00050
        else -> {
            val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
            if (norm.isNotBlank()) dynamicMexcTakerFees[norm]?.coerceIn(0.0, 0.002) ?: 0.00020 else 0.00020
        }
    }

    /** "0.02%" for the given contract, so messages show the real MEXC rate (some coins pay 0% or 0.04%). */
    fun takerFeeLabel(exchange: String?, symbol: String = ""): String =
        String.format(Locale.US, "%.3f", takerFeeFrac(exchange, symbol) * 100.0).trimEnd('0').trimEnd('.') + "%"

    fun minTpFloorPct(exchange: String?): Double = when (normalize(exchange)) {
        BYBIT -> 0.0038
        BINANCE -> 0.0036
        else -> 0.0028
    }

    fun estimatedFeeDragR(exchange: String?, slDistFrac: Double): Double {
        val safeSl = slDistFrac.coerceAtLeast(0.005)
        val mk = makerFeeFrac(exchange)
        val tk = takerFeeFrac(exchange)
        return ((mk + tk) / safeSl).coerceIn(0.0, 0.25)
    }
}

/**
 * v28.12: one price format for the whole app. Coins below $1 keep five significant digits: "%.6f" turned a PEPE
 * stop of 0.0000038891 into 0.000004, i.e. it moved the copied stop by about 3%.
 */
object PriceFmt {
    fun decimals(p: Double): Int {
        val a = kotlin.math.abs(p)
        return when {
            !a.isFinite() || a == 0.0 -> 2
            a >= 1000.0 -> 2
            a >= 1.0 -> 4
            else -> (kotlin.math.ceil(-kotlin.math.log10(a)).toInt() + 4).coerceIn(6, 14)
        }
    }

    fun fmt(p: Double): String = String.format(Locale.US, "%.${decimals(p)}f", if (p.isFinite()) p else 0.0)

    /** Money: cents matter for small sums only. */
    fun usd(v: Double): String {
        val x = if (v.isFinite()) v else 0.0
        return String.format(Locale.US, if (kotlin.math.abs(x) >= 1000.0) "$%.0f" else "$%.2f", x)
    }
}

object AssetFilter {
    // Note: SPXUSDT, CVXUSDT, DIAUSDT, GASUSDT are real crypto tokens and are intentionally NOT blocked!
    val EXCLUDED_TRADFI = setOf(
        "PAXGUSDT", "XAUTUSDT", "USDCUSDT", "FDUSDUSDT", "TUSDUSDT", "USDPUSDT",
        "DAIUSDT", "EURUSDT", "GBPUSDT", "AUDUSDT", "JPYUSDT", "XAGUSDT", "USTCUSDT",
        "SPX500USDT", "US500USDT", "US30USDT", "US100USDT", "US2000USDT", "NDXUSDT", "NAS100USDT",
        "UK100USDT", "GER40USDT", "EU50USDT", "FRA40USDT", "JPN225USDT", "HK50USDT", "CN50USDT",
        "KOSPIUSDT", "AU200USDT", "TW50USDT", "DXYUSDT",
        "USOILUSDT", "UKOILUSDT", "WTIUSDT", "BRENTUSDT", "CLUSDT", "BZUSDT",
        "NATGASUSDT", "NGASUSDT", "NGUSDT",
        "XPTUSDT", "XPDUSDT", "GOLDUSDT", "SILVERUSDT", "COPPERUSDT", "ALUMINUMUSDT",
        "NICKELUSDT", "ZINCUSDT", "LEADUSDT", "TINUSDT", "PLATINUMUSDT", "PALLADIUMUSDT",
        "BTCSTUSDT", "BTCDOMUSDT", "DEFIUSDT",
        // Tokenized US/Asia Equities, ETFs & Pre-IPO Perps
        "NVIDIAUSDT", "NVDAUSDT", "NVDUSDT", "NVDLUSDT", "TSLAUSDT", "TESLAUSDT", "AAPLUSDT", "MSFTUSDT", "AMZNUSDT",
        "METAUSDT", "GOOGLUSDT", "GOOGUSDT", "COINUSDT", "COINBASEUSDT", "MSTRUSDT", "NFLXUSDT",
        "AMDUSDT", "PLTRUSDT", "QQQUSDT", "SPYUSDT", "IVVUSDT", "VOOUSDT", "TLTUSDT", "IWMUSDT",
        "GLDUSDT", "SLVUSDT", "ARKKUSDT", "SOXXUSDT", "SMHUSDT", "XLFUSDT", "XLEUSDT", "XLKUSDT", "EEMUSDT", "FXIUSDT", "EWJUSDT",
        "INTCUSDT", "HOODUSDT", "ROBINHOODUSDT",
        "KORUUSDT", "SOXLUSDT", "SOXSUSDT", "TQQQUSDT", "SQQQUSDT", "UVXYUSDT", "EWYUSDT",
        "ANTHROPICUSDT", "OPENAIUSDT", "SPACEXUSDT", "SPCXUSDT", "STRIPEUSDT", "CRCLUSDT", "FIGMAUSDT",
        "SNDKUSDT", "SNXXUSDT", "CRWVUSDT", "RKLBUSDT", "LITEUSDT", "BEUSDT", "MINIMAXUSDT",
        "MRVLUSDT", "NBISUSDT", "SKHYUSDT", "SKHYNIXUSDT", "ANTUSDT", "AAOIUSDT", "ARMUSDT",
        "AVGOUSDT", "AXTIUSDT", "CBRSUSDT", "CXMTUSDT", "DELLUSDT", "DRAMUSDT", "IRENUSDT",
        "MRNAUSDT", "MUUSDT", "ORCLUSDT", "QCOMUSDT", "SAMSUNGUSDT", "SAMSUNGSUSDT", "TSMUSDT", "UNITREEUSDT",
        "WDCUSDT", "ASMLUSDT", "BABAUSDT", "UBERUSDT", "JPMUSDT", "DISUSDT", "LMTUSDT",
        "UNHUSDT", "SNOWUSDT", "PFEUSDT", "BAUSDT", "GSUSDT", "VUSDT", "MAUSDT", "BRKBUSDT", "LLYUSDT",
        "XOMUSDT", "NKEUSDT", "MCDUSDT", "SBUXUSDT", "SHOPUSDT", "SQUSDT", "ABNBUSDT",
        "SNAPUSDT", "PINSUSDT", "RBLXUSDT", "SPOTUSDT", "DKNGUSDT", "ROKUUSDT", "ZMUSDT", "DOCUUSDT",
        "OKTAUSDT", "DDOGUSDT", "NETUSDT", "MDBUSDT", "ZSUSDT",
        "COSTUSDT", "WMTUSDT", "KOUSDT", "PEPUSDT", "CRWDUSDT", "PANWUSDT", "TXNUSDT",
        "IBMUSDT", "CSCOUSDT", "ADBEUSDT", "CRMUSDT", "PYPLUSDT", "SMCIUSDT", "HPEUSDT",
        "RIVNUSDT", "LCIDUSDT", "NIOUSDT", "XPEVUSDT", "LIUSDT", "BIDUUSDT", "JDUSDT"
    )

    val EXCLUDED_DELISTED = setOf(
        "MKRUSDT", "EOSUSDT", "FTMUSDT", "OCEANUSDT", "AGIXUSDT", "RNDRUSDT", "OMGUSDT", "LUNAUSDT"
    )

    @Volatile
    private var dynamicTradFi: Set<String> = emptySet()

    fun updateDynamicTradFi(symbols: Set<String>) {
        if (symbols.isNotEmpty()) {
            dynamicTradFi = symbols.map { it.trim().uppercase(Locale.US).replace("_", "") }.toHashSet()
        }
    }

    fun dynamicTradFiCount(): Int = dynamicTradFi.size

    fun isTradFi(symbol: String): Boolean {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        if (norm == "SPXUSDT") return false // SPX6900 is a crypto token
        return dynamicTradFi.contains(norm) ||
            EXCLUDED_TRADFI.contains(norm) ||
            norm.endsWith("STOCKUSDT") || norm.endsWith("ETFUSDT") ||
            norm.endsWith("OILUSDT") ||
            norm.startsWith("XAU") || norm.startsWith("XAG") || norm.startsWith("USD") ||
            norm.startsWith("EUR") || norm.startsWith("GBP") || norm.startsWith("JPY")
    }

    fun isDelisted(symbol: String): Boolean {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        return EXCLUDED_DELISTED.contains(norm)
    }

    fun isExcluded(symbol: String): Boolean = isExcludedForTrading(symbol, allowBtc = false)

    fun isExcludedForTrading(symbol: String, allowBtc: Boolean = false): Boolean {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        return (!allowBtc && norm == "BTCUSDT") || isTradFi(norm) || isDelisted(norm)
    }

    fun exclusionTag(symbol: String): String = when {
        isTradFi(symbol) -> "TRADFI"
        isDelisted(symbol) -> "DELISTED"
        else -> ""
    }
}


fun kyivTimeZone(): java.util.TimeZone {
    val tz = java.util.TimeZone.getTimeZone("Europe/Kyiv")
    if (!tz.id.equals("GMT", ignoreCase = true)) return tz
    val legacy = java.util.TimeZone.getTimeZone("Europe/Kiev")
    return if (!legacy.id.equals("GMT", ignoreCase = true)) legacy else java.util.TimeZone.getTimeZone("GMT+2")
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
    val change24hPct: Double,
    val fundingCycleHours: Int = 8,
    /** When lastPrice was received. A price that stopped updating must not be preferred over a fresh REST price. */
    val priceTsMs: Long = System.currentTimeMillis()
)

data class SignalRecord(
    val id: String,
    val symbol: String,
    val mexcSymbol: String,
    val exchange: String = ExchangeConfig.MEXC,
    val strategy: String,
    val direction: String,
    val session: String,
    val marketRegime: String = "SIDEWAYS_CHOP",
    val aiProb: Double,
    val expectedEvR: Double,
    val entryPrice: Double,
    val makerEntryPrice: Double,
    val tpPrice: Double,
    val slPrice: Double,
    val tpReason: String = "Вільний трейл",
    val slReason: String = "ATR Stop",
    val tp1Price: Double = 0.0,
    val tp1Reason: String = "",
    val tp1ClosePct: Int = 0,
    val tp2Price: Double = 0.0,
    val tp2Reason: String = "",
    val tp2ClosePct: Int = 0,
    val breakevenPrice: Double = 0.0,
    val fvgMagnetPrice: Double = 0.0,
    val activeSlPrice: Double = 0.0,
    var trailingSlActive: Boolean = false,
    var trailingSlReason: String = "",
    var trailingSlUpdatedAt: Long = 0L,
    var tp1HitRecorded: Boolean = false,
    var tp1HitPrice: Double = 0.0,
    var tp2HitRecorded: Boolean = false,
    var tp2HitPrice: Double = 0.0,
    var slMovedToBe: Boolean = false,
    var accruedFundingPct: Double = 0.0,
    val fundingExact: Boolean = false,
    val structuralConfluence: Double = 0.0,
    val oiDeltaPct: Double = 0.0,
    val spreadPct: Double = 0.0,
    val fundingBps: Double = 0.0,
    val nextFundingTime: Long = 0L,
    val obImbalance: Double = 0.0,
    val btcCorr24: Double = 0.0,
    val btcCorr72: Double = 0.0,
    val btcBeta24: Double = 1.0,
    val btcBetaDown: Double = 1.0,
    val btcLag1h: Double = 0.0,
    val rs24Pct: Double = 0.0,
    val btcImpulse1h: Double = 0.0,
    val depositUsdt: Double = 1000.0,
    val riskGrade: String = "A PRO",
    val aiLeverage: Int = 5,
    val liqSafeMaxLev: Int = 10,
    val riskPct: Double = 2.5,
    val riskUsdt: Double = 25.0,
    val positionSizeUsdt: Double = 0.0,
    val marginUsdt: Double = 0.0,
    val positionQty: Double = 0.0,
    val estProfitUsdt: Double = 0.0,
    val estLiqPrice: Double = 0.0,
    val belowMinNotional: Boolean = false,
    val aiRiskMult: Double = 1.0,
    val aiRiskReason: String = "",
    val targetRr: Double = 4.5,
    val maxHoldHours: Int = 240,
    val createdAt: Long = System.currentTimeMillis(),
    val ttlExpiresAt: Long = System.currentTimeMillis() + 60L * 60L * 1000L,
    val marketEntry: Boolean = true,
    var makerFilled: Boolean = false,
    var makerFilledAt: Long = 0L,
    var userEntered: Boolean = false,
    var userEntryPrice: Double = 0.0,
    var userEnteredAt: Long = 0L,
    var entryTimingStatus: String = "PLACE_NOW",
    var entryTimingLabel: String = "⚡ Ринковий вхід (0.02% Taker)",
    var entryTimingScore: Int = 95,
    var entryAlertSent: Boolean = false,
    var tp1AlertSent: Boolean = false,
    var tp2AlertSent: Boolean = false,
    var exitWarnSent: Boolean = false,
    var setupRiskMult: Double = 1.0,
    var setupRiskTag: String = "",
    var pyramid1AlertSent: Boolean = false,
    var pyramid2AlertSent: Boolean = false,
    var pyramidTriggered: Boolean = false,
    var pyramidEntryPrice: Double = 0.0,
    var pyramid2Triggered: Boolean = false,
    var pyramid2EntryPrice: Double = 0.0,
    var pyramidTriggeredAt: Long = 0L,
    var tradeAdvisory: String = "",
    var status: String = "TRACKING",
    var exitPrice: Double = 0.0,
    var exitAt: Long = 0L,
    var pnlPct: Double = 0.0,
    var pnlR: Double = 0.0,
    var pnlUsdt: Double = 0.0,
    var learned: Boolean = false,
    var note: String = ""
) {
    fun effectiveBtcCorr(): Double = maxOf(btcCorr24, btcCorr72)
    fun effectiveSlPrice(): Double = if (activeSlPrice > 0.0) activeSlPrice else slPrice

    /** What to type on the exchange: the margin in dollars and the leverage. Empty until the size is known. */
    fun stakeText(): String = if (marginUsdt > 0.0) "${PriceFmt.usd(marginUsdt)} × ${aiLeverage}x" else ""

    /** The trade is not opened by the user yet and the tested 90 minutes for the entry are not over. */
    fun entryIsOpen(): Boolean = !userEntered && status == "TRACKING" && entryTimingStatus != "CHASE_GUARD"

    fun canonicalEngine(): String = when (strategy) {
        "S1_SHORT", "S1_4H_SQUEEZE" -> "S1_SHORT"
        "TURTLE_C4", "TURTLE_C4_LONG", "4H_TURTLE_C4" -> "TURTLE_C4"
        "Q2_LONG_BO" -> "Q2_LONG_BO"
        else -> strategy
    }

    fun isOpenTrailStrategy(): Boolean =
        canonicalEngine() == "S1_SHORT" || canonicalEngine() == "TURTLE_C4" || canonicalEngine() == "Q2_LONG_BO"

    fun hasFixedTakeProfit(): Boolean =
        canonicalEngine() == "S1_SHORT" && tpPrice > 0.0

    fun isPyramidEligible(): Boolean = false

    fun isFlush24hStrategy(): Boolean = false

    fun isInBreakeven(): Boolean {
        if (slMovedToBe) return true
        val sl = effectiveSlPrice()
        val base = when {
            userEntryPrice > 0.0 -> userEntryPrice
            makerEntryPrice > 0.0 -> makerEntryPrice
            else -> entryPrice
        }
        if (sl <= 0.0 || base <= 0.0) return false
        return if (direction == "LONG") sl >= base else sl <= base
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

    /** When the position was really opened: only funding settled after this moment is paid. */
    fun positionOpenedAt(): Long = when {
        userEnteredAt > 0L -> userEnteredAt
        makerFilledAt > 0L -> makerFilledAt
        else -> createdAt
    }

    /**
     * v28.12: the result of a closed trade with the funding the exchange really charged instead of the estimate (rate at
     * the entry x number of payments), which was wrong by up to 2R for trades held for weeks. A payment is charged on
     * the current value of the position, hence [priceAt].
     */
    fun withExactFunding(settlements: List<Pair<Long, Double>>, priceAt: (Long) -> Double): SignalRecord {
        val entry = if (userEntryPrice > 0.0) userEntryPrice else if (makerEntryPrice > 0.0) makerEntryPrice else entryPrice
        if (!entry.isFinite() || entry <= 0.0 || exitAt <= 0L) return this
        val from = positionOpenedAt()
        var sum = 0.0
        for ((ts, rate) in settlements) {
            if (ts <= from || ts > exitAt) continue
            val px = priceAt(ts)
            sum += rate * (if (px.isFinite() && px > 0.0) px / entry else 1.0)
        }
        val weight = (1.0 + remainingWeightFrac()) * 0.5 + (if (pyramidTriggered) 0.25 else 0.0)
        val exactPct = (if (direction == "LONG") -sum else sum) * 100.0 * weight
        val delta = exactPct - accruedFundingPct
        val slFrac = (kotlin.math.abs(entry - slPrice) / entry).coerceAtLeast(0.005)
        val newR = pnlR + delta / 100.0 / slFrac
        return copy(
            accruedFundingPct = exactPct,
            fundingExact = true,
            pnlPct = pnlPct + delta,
            pnlR = newR,
            pnlUsdt = pnlUsdt + (if (positionSizeUsdt > 0.0) positionSizeUsdt * delta / 100.0 else riskUsdt * delta / 100.0 / slFrac),
            status = if (status == "WIN" || status == "LOSS") (if (newR > 0.0) "WIN" else "LOSS") else status
        )
    }

    fun estimateFundingAccrualPct(exitTsMs: Long = System.currentTimeMillis()): Double {
        val startTs = positionOpenedAt()
        if (startTs <= 0L || exitTsMs <= startTs || !fundingBps.isFinite() || fundingBps == 0.0) return 0.0
        val eightH = 8L * 3600L * 1000L
        // Support up to 60-day (180 x 8h) holding periods for 4H Turtle-Bull C4
        val payments = ((exitTsMs / eightH) - (startTs / eightH)).coerceIn(0L, 180L).toInt()
        if (payments <= 0) return 0.0
        val dirSign = if (direction == "LONG") -1.0 else 1.0
        val avgWeight = (1.0 + remainingWeightFrac()) * 0.5 + (if (pyramidTriggered) 0.25 else 0.0)
        val perPaymentPct = fundingBps / 100.0
        return (dirSign * perPaymentPct * payments.toDouble() * avgWeight).coerceIn(-15.0, 15.0)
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
        if (!baseEntry.isFinite() || baseEntry <= 0.0 || !finalExitPrice.isFinite() || finalExitPrice <= 0.0) {
            return Triple(0.0, 0.0, 0.0)
        }
        val origRiskDist = kotlin.math.abs(baseEntry - slPrice).coerceAtLeast(baseEntry * 0.005)
        val slFrac = (origRiskDist / baseEntry).coerceAtLeast(0.005)
        val isLong = direction == "LONG"

        val mkFee = ExchangeConfig.makerFeeFrac(exchange, symbol)
        val tkFee = ExchangeConfig.takerFeeFrac(exchange, symbol)
        val inFee = if (marketEntry) tkFee else mkFee
        val makerExitFeeFrac = inFee + mkFee
        val takerExitFeeFrac = inFee + tkFee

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
            val px1 = if (tp1HitPrice > 0.0) tp1HitPrice else tp1Price
            wPct += p1 * legNetPct(px1, false)
            wR += p1 * legNetR(px1, false)
            remW -= p1
        }
        if (tp2HitRecorded && tp2Price > 0.0) {
            val p2 = (if (tp2ClosePct > 0) tp2ClosePct else 35).coerceIn(10, 80) / 100.0
            val px2 = if (tp2HitPrice > 0.0) tp2HitPrice else tp2Price
            val clampedP2 = p2.coerceAtMost(remW - 0.10).coerceAtLeast(0.05)
            wPct += clampedP2 * legNetPct(px2, false)
            wR += clampedP2 * legNetR(px2, false)
            remW -= clampedP2
        }

        remW = remW.coerceIn(0.10, 1.0)
        wPct += remW * legNetPct(finalExitPrice, finalIsTakerExit)
        wR += remW * legNetR(finalExitPrice, finalIsTakerExit)

        if (pyramidTriggered && pyramidEntryPrice > 0.0) {
            val pyrGrossPct = if (isLong) ((finalExitPrice - pyramidEntryPrice) / pyramidEntryPrice) * 100.0
            else ((pyramidEntryPrice - finalExitPrice) / pyramidEntryPrice) * 100.0
            val pyrFeeFrac = tkFee + (if (finalIsTakerExit) tkFee else mkFee)
            val pyrGrossR = if (isLong) (finalExitPrice - pyramidEntryPrice) / origRiskDist
            else (pyramidEntryPrice - finalExitPrice) / origRiskDist
            wPct += 0.50 * (pyrGrossPct - pyrFeeFrac * 100.0)
            wR += 0.50 * (pyrGrossR - pyrFeeFrac / slFrac)
        }
        if (pyramid2Triggered && pyramid2EntryPrice > 0.0) {
            val pyr2GrossPct = if (isLong) ((finalExitPrice - pyramid2EntryPrice) / pyramid2EntryPrice) * 100.0
            else ((pyramid2EntryPrice - finalExitPrice) / pyramid2EntryPrice) * 100.0
            val pyr2FeeFrac = tkFee + (if (finalIsTakerExit) tkFee else mkFee)
            val pyr2GrossR = if (isLong) (finalExitPrice - pyramid2EntryPrice) / origRiskDist
            else (pyramid2EntryPrice - finalExitPrice) / origRiskDist
            wPct += 0.35 * (pyr2GrossPct - pyr2FeeFrac * 100.0)
            wR += 0.35 * (pyr2GrossR - pyr2FeeFrac / slFrac)
        }

        val fundPct = if (includeFunding) estimateFundingAccrualPct(exitTsMs) else 0.0
        wPct += fundPct
        wR += (fundPct / 100.0) / slFrac

        // v28.10: USDT result = notional x net %. (riskUsdt already contains the fees, so riskUsdt x wR
        // charged them twice, and it was wrong whenever the user's entry price differed from the signal.)
        val wUsdt = if (positionSizeUsdt > 0.0) {
            positionSizeUsdt * (wPct / 100.0)
        } else if (riskUsdt > 0.0) {
            riskUsdt * wR
        } else 0.0

        return Triple(wPct, wR, wUsdt)
    }

    fun withRiskPlan(plan: RiskPlan): SignalRecord = copy(
        depositUsdt = plan.depositUsdt,
        riskGrade = plan.riskGrade,
        aiLeverage = plan.leverage,
        liqSafeMaxLev = plan.liqSafeMaxLev,
        riskPct = plan.riskPct,
        riskUsdt = plan.riskUsdt,
        positionSizeUsdt = plan.positionSizeUsdt,
        marginUsdt = plan.marginUsdt,
        positionQty = plan.positionQty,
        estProfitUsdt = plan.estProfitUsdt,
        estLiqPrice = plan.estLiqPrice,
        belowMinNotional = plan.belowMinNotional,
        aiRiskMult = plan.aiRiskMult,
        aiRiskReason = plan.aiRiskReason
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("symbol", symbol)
        put("mexcSymbol", mexcSymbol)
        put("exchange", ExchangeConfig.normalize(exchange))
        put("strategy", strategy)
        put("direction", direction)
        put("session", session)
        put("marketRegime", marketRegime)
        put("aiProb", aiProb)
        put("expectedEvR", expectedEvR)
        put("entryPrice", entryPrice)
        put("makerEntryPrice", makerEntryPrice)
        put("tpPrice", tpPrice)
        put("slPrice", slPrice)
        put("tpReason", tpReason)
        put("slReason", slReason)
        put("tp1Price", tp1Price)
        put("tp1Reason", tp1Reason)
        put("tp1ClosePct", tp1ClosePct)
        put("tp2Price", tp2Price)
        put("tp2Reason", tp2Reason)
        put("tp2ClosePct", tp2ClosePct)
        put("breakevenPrice", breakevenPrice)
        put("fvgMagnetPrice", fvgMagnetPrice)
        put("activeSlPrice", activeSlPrice)
        put("trailingSlActive", trailingSlActive)
        put("trailingSlReason", trailingSlReason)
        put("trailingSlUpdatedAt", trailingSlUpdatedAt)
        put("tp1HitRecorded", tp1HitRecorded)
        put("tp1HitPrice", tp1HitPrice)
        put("tp2HitRecorded", tp2HitRecorded)
        put("tp2HitPrice", tp2HitPrice)
        put("slMovedToBe", slMovedToBe)
        put("inBreakeven", isInBreakeven())
        put("accruedFundingPct", accruedFundingPct)
        put("fundingExact", fundingExact)
        put("structuralConfluence", structuralConfluence)
        put("oiDeltaPct", oiDeltaPct)
        put("spreadPct", spreadPct)
        put("fundingBps", fundingBps)
        put("nextFundingTime", nextFundingTime)
        put("obImbalance", obImbalance)
        put("btcCorr24", btcCorr24)
        put("btcCorr72", btcCorr72)
        put("btcBeta24", btcBeta24)
        put("btcBetaDown", btcBetaDown)
        put("btcLag1h", btcLag1h)
        put("rs24Pct", rs24Pct)
        put("btcImpulse1h", btcImpulse1h)
        put("depositUsdt", depositUsdt)
        put("riskGrade", riskGrade)
        put("aiLeverage", aiLeverage)
        put("liqSafeMaxLev", liqSafeMaxLev)
        put("riskPct", riskPct)
        put("riskUsdt", riskUsdt)
        put("positionSizeUsdt", positionSizeUsdt)
        put("marginUsdt", marginUsdt)
        put("positionQty", positionQty)
        put("estProfitUsdt", estProfitUsdt)
        put("estLiqPrice", estLiqPrice)
        put("belowMinNotional", belowMinNotional)
        put("aiRiskMult", aiRiskMult)
        put("aiRiskReason", aiRiskReason)
        put("targetRr", targetRr)
        put("maxHoldHours", maxHoldHours)
        put("createdAt", createdAt)
        put("ttlExpiresAt", ttlExpiresAt)
        put("marketEntry", marketEntry)
        put("makerFilled", makerFilled)
        put("makerFilledAt", makerFilledAt)
        put("userEntered", userEntered)
        put("userEntryPrice", userEntryPrice)
        put("userEnteredAt", userEnteredAt)
        put("entryTimingStatus", entryTimingStatus)
        put("entryTimingLabel", entryTimingLabel)
        put("entryTimingScore", entryTimingScore)
        put("entryAlertSent", entryAlertSent)
        put("tp1AlertSent", tp1AlertSent)
        put("tp2AlertSent", tp2AlertSent)
        put("exitWarnSent", exitWarnSent)
        put("setupRiskMult", setupRiskMult)
        put("setupRiskTag", setupRiskTag)
        put("pyramid1AlertSent", pyramid1AlertSent)
        put("pyramid2AlertSent", pyramid2AlertSent)
        put("pyramidTriggered", pyramidTriggered)
        put("pyramidEntryPrice", pyramidEntryPrice)
        put("pyramid2Triggered", pyramid2Triggered)
        put("pyramid2EntryPrice", pyramid2EntryPrice)
        put("pyramidTriggeredAt", pyramidTriggeredAt)
        put("tradeAdvisory", tradeAdvisory)
        put("status", status)
        put("exitPrice", exitPrice)
        put("exitAt", exitAt)
        put("pnlPct", pnlPct)
        put("pnlR", pnlR)
        put("pnlUsdt", pnlUsdt)
        put("learned", learned)
        put("note", note)
    }

    companion object {
        fun fromJson(o: JSONObject): SignalRecord {
            val rawSym = o.optString("symbol", "")
            val ex = ExchangeConfig.normalize(o.optString("exchange", ExchangeConfig.MEXC))
            val pairSym = o.optString("mexcSymbol", "").ifBlank { ExchangeConfig.formatPairSymbol(ex, rawSym) }
            return SignalRecord(
                id = o.optString("id"),
                symbol = rawSym,
                mexcSymbol = pairSym,
                exchange = ex,
                strategy = o.optString("strategy"),
                direction = o.optString("direction"),
                session = o.optString("session"),
                marketRegime = o.optString("marketRegime", "SIDEWAYS_CHOP"),
                aiProb = o.optDouble("aiProb", 0.65),
                expectedEvR = o.optDouble("expectedEvR", 0.25),
                entryPrice = o.optDouble("entryPrice", 0.0),
                makerEntryPrice = o.optDouble("makerEntryPrice", 0.0),
                tpPrice = o.optDouble("tpPrice", 0.0),
                slPrice = o.optDouble("slPrice", 0.0),
                tpReason = o.optString("tpReason", "Вільний трейл"),
                slReason = o.optString("slReason", "ATR Stop"),
                tp1Price = o.optDouble("tp1Price", 0.0),
                tp1Reason = o.optString("tp1Reason", ""),
                tp1ClosePct = o.optInt("tp1ClosePct", 0),
                tp2Price = o.optDouble("tp2Price", 0.0),
                tp2Reason = o.optString("tp2Reason", ""),
                tp2ClosePct = o.optInt("tp2ClosePct", 0),
                breakevenPrice = o.optDouble("breakevenPrice", 0.0),
                fvgMagnetPrice = o.optDouble("fvgMagnetPrice", 0.0),
                activeSlPrice = o.optDouble("activeSlPrice", 0.0),
                trailingSlActive = o.optBoolean("trailingSlActive", false),
                trailingSlReason = o.optString("trailingSlReason", ""),
                trailingSlUpdatedAt = o.optLong("trailingSlUpdatedAt", 0L),
                tp1HitRecorded = o.optBoolean("tp1HitRecorded", false),
                tp1HitPrice = o.optDouble("tp1HitPrice", 0.0),
                tp2HitRecorded = o.optBoolean("tp2HitRecorded", false),
                tp2HitPrice = o.optDouble("tp2HitPrice", 0.0),
                slMovedToBe = o.optBoolean("slMovedToBe", false),
                accruedFundingPct = o.optDouble("accruedFundingPct", 0.0),
                fundingExact = o.optBoolean("fundingExact", false),
                structuralConfluence = o.optDouble("structuralConfluence", 0.0),
                oiDeltaPct = o.optDouble("oiDeltaPct", 0.0),
                spreadPct = o.optDouble("spreadPct", 0.0),
                fundingBps = o.optDouble("fundingBps", 0.0),
                nextFundingTime = o.optLong("nextFundingTime", 0L),
                obImbalance = o.optDouble("obImbalance", 0.0),
                btcCorr24 = o.optDouble("btcCorr24", 0.0),
                btcCorr72 = o.optDouble("btcCorr72", 0.0),
                btcBeta24 = o.optDouble("btcBeta24", 1.0),
                btcBetaDown = o.optDouble("btcBetaDown", 1.0),
                btcLag1h = o.optDouble("btcLag1h", 0.0),
                rs24Pct = o.optDouble("rs24Pct", 0.0),
                btcImpulse1h = o.optDouble("btcImpulse1h", 0.0),
                depositUsdt = o.optDouble("depositUsdt", 1000.0),
                riskGrade = o.optString("riskGrade", "A PRO"),
                aiLeverage = o.optInt("aiLeverage", 5),
                liqSafeMaxLev = o.optInt("liqSafeMaxLev", 10),
                riskPct = o.optDouble("riskPct", 2.5),
                riskUsdt = o.optDouble("riskUsdt", 25.0),
                positionSizeUsdt = o.optDouble("positionSizeUsdt", 0.0),
                marginUsdt = o.optDouble("marginUsdt", 0.0),
                positionQty = o.optDouble("positionQty", 0.0),
                estProfitUsdt = o.optDouble("estProfitUsdt", 0.0),
                estLiqPrice = o.optDouble("estLiqPrice", 0.0),
                belowMinNotional = o.optBoolean("belowMinNotional", false),
                aiRiskMult = o.optDouble("aiRiskMult", 1.0),
                aiRiskReason = o.optString("aiRiskReason", ""),
                targetRr = o.optDouble("targetRr", 4.5),
                maxHoldHours = o.optInt("maxHoldHours", 240),
                createdAt = o.optLong("createdAt", System.currentTimeMillis()),
                ttlExpiresAt = o.optLong("ttlExpiresAt", System.currentTimeMillis() + 60L * 60L * 1000L),
                marketEntry = o.optBoolean("marketEntry", false),
                makerFilled = o.optBoolean("makerFilled", false),
                makerFilledAt = o.optLong("makerFilledAt", 0L),
                userEntered = o.optBoolean("userEntered", false),
                userEntryPrice = o.optDouble("userEntryPrice", 0.0),
                userEnteredAt = o.optLong("userEnteredAt", 0L),
                entryTimingStatus = o.optString("entryTimingStatus", "WAIT_PULLBACK"),
                entryTimingLabel = o.optString("entryTimingLabel", "⏳ Чекай підходу до Maker"),
                entryTimingScore = o.optInt("entryTimingScore", 50),
                entryAlertSent = o.optBoolean("entryAlertSent", false),
                tp1AlertSent = o.optBoolean("tp1AlertSent", false),
                tp2AlertSent = o.optBoolean("tp2AlertSent", false),
                exitWarnSent = o.optBoolean("exitWarnSent", false),
                setupRiskMult = o.optDouble("setupRiskMult", 1.0),
                setupRiskTag = o.optString("setupRiskTag", ""),
                pyramid1AlertSent = o.optBoolean("pyramid1AlertSent", false),
                pyramid2AlertSent = o.optBoolean("pyramid2AlertSent", false),
                pyramidTriggered = o.optBoolean("pyramidTriggered", false),
                pyramidEntryPrice = o.optDouble("pyramidEntryPrice", 0.0),
                pyramid2Triggered = o.optBoolean("pyramid2Triggered", false),
                pyramid2EntryPrice = o.optDouble("pyramid2EntryPrice", 0.0),
                pyramidTriggeredAt = o.optLong("pyramidTriggeredAt", 0L),
                tradeAdvisory = o.optString("tradeAdvisory", ""),
                status = o.optString("status", "TRACKING"),
                exitPrice = o.optDouble("exitPrice", 0.0),
                exitAt = o.optLong("exitAt", 0L),
                pnlPct = o.optDouble("pnlPct", 0.0),
                pnlR = o.optDouble("pnlR", 0.0),
                pnlUsdt = o.optDouble("pnlUsdt", 0.0),
                learned = o.optBoolean("learned", false),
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
    // Capital, Vault, Monthly HWM (40% work / 60% Safe) & Annual Safe->Work (70%)
    val depositUsdt: Double = 1000.0,
    val vaultUsdt: Double = 0.0,
    val hwmDepositUsdt: Double = 1000.0,
    // v28.13: planned loss per trade in % of the working deposit, separate for S1 shorts and Turtle-C4 longs
    val riskS1Pct: Double = DEFAULT_RISK_S1,
    val riskC4Pct: Double = DEFAULT_RISK_C4,
    val maxLeverage: Int = 20,
    val maxMarginPctPerTrade: Double = 30.0,
    // Autonomous PRO-3 Core (v28.10): app automatically selects S1_SHORT / TURTLE_C4 / CLEAN C+ Spot / USDT Shield
    val engineS1ShortEnabled: Boolean = true,
    val engineQ2LongEnabled: Boolean = true,
    val useMarketEntry: Boolean = true,
    val minS1Breadth4h: Int = AiBrainEngine.S1_MIN_BREADTH,
    val regimeRouterEnabled: Boolean = true,
    // Verified 6y Risk Guards: 3-SL Guard ON, BE Slot Unlock ON, Trailing ON; overfitted layers OFF
    val ddBrakeEnabled: Boolean = false,
    val engine3SlGuardEnabled: Boolean = true,
    val coinMemoryEnabled: Boolean = false,
    val coinMemoryWindowDays: Int = 120,
    val coinMemoryMaxConsecSl: Int = 2,
    val beSlotUnlockEnabled: Boolean = true,
    val pyramidEnabled: Boolean = false,
    val trailingStopEnabled: Boolean = true,
    val dailyTarget: Int = 6,
    val maxSlots: Int = 4,
    val maxSameDir: Int = 4,
    val strictMakerFill: Boolean = true,
    // Clean High-Liquidity Crypto Universe (>= $5M/24h scale-invariant verified floor)
    val hotCoinsEnabled: Boolean = true,
    val hotCoinsLimit: Int = 150,
    val maxSpreadPct: Double = 0.12,
    val minVolume24hUsd: Double = 5_000_000.0,
    val excludeTradFi: Boolean = true,
    // Daily Loss Cap, Monthly HWM (40% work / 60% Safe), Annual Safe Transfer (70%) & Safety Guards
    val dailyLossCapEnabled: Boolean = true,
    val dailyLossCapR: Double = 4.0,
    val dailyLossCapPct: Double = 10.0,
    val weeklyAutoCompoundEnabled: Boolean = true,
    val weeklyCompoundSharePct: Double = 40.0,
    val lastWeeklyCompoundKey: String = "",
    val lastWeeklyAddedUsdt: Double = 0.0,
    val lastWeeklyVaultAddedUsdt: Double = 0.0,
    val lastWeeklyCompoundAt: Long = 0L,
    val annualVaultTransferEnabled: Boolean = true,
    val annualVaultTransferPct: Double = 70.0,
    val lastAnnualVaultTransferYear: Int = 0,
    val lastAnnualVaultMovedUsdt: Double = 0.0,
    // Optional working deposit ceiling (USDT, 0 = unlimited; excess profit above cap goes 100% to Safe)
    val maxWorkingDepositUsdt: Double = 0.0,
    val macroNewsGuardEnabled: Boolean = true,
    val sleepGuardEnabled: Boolean = false,
    // v28.13: loud alarm for new signals between 23:00 and 08:00 Kyiv time
    val nightAlarmEnabled: Boolean = true,
    // v28.10 optional "careful profile": Turtle-C4 at half risk and half-size Spot (37.5% instead of 75%)
    val safeProfileEnabled: Boolean = false,
    // v28.14: risk of Turtle-C4 follows the calmness of BTC (x0.5 .. x1.5), no new C4 while its ATR14(1D) is above 4.5%
    val c4CalmRiskEnabled: Boolean = true,
    // v28.14: stops are not moved between 00:00 and 08:00 Kyiv time
    val nightStopsFrozen: Boolean = true,
    // v28.16, rules for a long decline: S1 on weak coins also above EMA50 of BTC, a closer stop of Turtle-C4 while EMA50 of BTC
    // is not above EMA200, C4 for 30 days at most, Spot only while EMA200 of BTC rises
    val declineRulesEnabled: Boolean = true,
    // v28.12: a new Spot cycle is skipped when this many Turtle-C4 trades are already open (0 = rule off)
    val spotSkipC4Count: Int = DEFAULT_SPOT_SKIP_C4,
    val fundingInPnlEnabled: Boolean = true,
    val autoRestartOnBoot: Boolean = true,
    // Scanner & Security-Hardened PC Bridge (OFF by default + random auth token!)
    val scanIntervalSec: Int = 60,
    val pcPort: Int = 8765,
    val pcBroadcastEnabled: Boolean = false,
    val pcAuthToken: String = "",
    val watchlistCsv: String = DEFAULT_WATCHLIST
) {
    /** "S1 3.0% / C4 1.0–3.0%" for texts; one number for C4 when its risk does not follow BTC. */
    fun riskLabel(): String = if (c4CalmRiskEnabled) {
        String.format(java.util.Locale.US, "S1 %.1f%% / C4 %.1f–%.1f%%", riskS1Pct, riskC4Pct * 0.5, riskC4Pct * 1.5)
    } else {
        String.format(java.util.Locale.US, "S1 %.1f%% / C4 %.1f%%", riskS1Pct, riskC4Pct)
    }

    fun toJson(includeSecrets: Boolean = true): JSONObject = JSONObject().apply {
        put("exchange", ExchangeConfig.normalize(exchange))
        put("exchangeLabel", ExchangeConfig.displayName(exchange))
        put("githubOwner", githubOwner)
        put("githubRepo", githubRepo)
        if (includeSecrets) {
            put("githubToken", githubToken)
            put("telegramBotToken", telegramBotToken)
            put("telegramChatId", telegramChatId)
            put("pcAuthToken", pcAuthToken)
        }
        put("telegramEnabled", telegramEnabled)
        put("depositUsdt", depositUsdt)
        put("vaultUsdt", vaultUsdt)
        put("hwmDepositUsdt", hwmDepositUsdt)
        put("riskS1Pct", riskS1Pct)
        put("riskC4Pct", riskC4Pct)
        put("maxLeverage", maxLeverage)
        put("maxMarginPctPerTrade", maxMarginPctPerTrade)
        put("engineS1ShortEnabled", engineS1ShortEnabled)
        put("engineQ2LongEnabled", engineQ2LongEnabled)
        put("useMarketEntry", useMarketEntry)
        put("minS1Breadth4h", minS1Breadth4h)
        put("regimeRouterEnabled", regimeRouterEnabled)
        put("ddBrakeEnabled", ddBrakeEnabled)
        put("engine3SlGuardEnabled", engine3SlGuardEnabled)
        put("coinMemoryEnabled", coinMemoryEnabled)
        put("coinMemoryWindowDays", coinMemoryWindowDays)
        put("coinMemoryMaxConsecSl", coinMemoryMaxConsecSl)
        put("beSlotUnlockEnabled", beSlotUnlockEnabled)
        put("pyramidEnabled", pyramidEnabled)
        put("trailingStopEnabled", trailingStopEnabled)
        put("dailyTarget", dailyTarget)
        put("maxSlots", maxSlots)
        put("maxSameDir", maxSameDir)
        put("strictMakerFill", strictMakerFill)
        put("hotCoinsEnabled", hotCoinsEnabled)
        put("hotCoinsLimit", hotCoinsLimit)
        put("maxSpreadPct", maxSpreadPct)
        put("minVolume24hUsd", minVolume24hUsd)
        put("excludeTradFi", excludeTradFi)
        put("dailyLossCapEnabled", dailyLossCapEnabled)
        put("dailyLossCapR", dailyLossCapR)
        put("dailyLossCapPct", dailyLossCapPct)
        put("weeklyAutoCompoundEnabled", weeklyAutoCompoundEnabled)
        put("weeklyCompoundSharePct", weeklyCompoundSharePct)
        put("lastWeeklyCompoundKey", lastWeeklyCompoundKey)
        put("lastWeeklyAddedUsdt", lastWeeklyAddedUsdt)
        put("lastWeeklyVaultAddedUsdt", lastWeeklyVaultAddedUsdt)
        put("lastWeeklyCompoundAt", lastWeeklyCompoundAt)
        put("annualVaultTransferEnabled", annualVaultTransferEnabled)
        put("annualVaultTransferPct", annualVaultTransferPct)
        put("lastAnnualVaultTransferYear", lastAnnualVaultTransferYear)
        put("lastAnnualVaultMovedUsdt", lastAnnualVaultMovedUsdt)
        put("maxWorkingDepositUsdt", maxWorkingDepositUsdt)
        put("macroNewsGuardEnabled", macroNewsGuardEnabled)
        put("sleepGuardEnabled", sleepGuardEnabled)
        put("nightAlarmEnabled", nightAlarmEnabled)
        put("safeProfileEnabled", safeProfileEnabled)
        put("c4CalmRiskEnabled", c4CalmRiskEnabled)
        put("nightStopsFrozen", nightStopsFrozen)
        put("declineRulesEnabled", declineRulesEnabled)
        put("spotSkipC4Count", spotSkipC4Count)
        put("fundingInPnlEnabled", fundingInPnlEnabled)
        put("autoRestartOnBoot", autoRestartOnBoot)
        put("scanIntervalSec", scanIntervalSec)
        put("pcPort", pcPort)
        put("pcBroadcastEnabled", pcBroadcastEnabled)
        put("watchlistCsv", watchlistCsv)
    }

    companion object {
        const val DEFAULT_SPOT_SKIP_C4 = 3
        const val DEFAULT_RISK_S1 = 3.0
        const val DEFAULT_RISK_C4 = 2.0

        /** Before v28.13 both strategies used one number (2.2%). An own value keeps its scale: 2.2 -> 3.0 / 2.0, 1.1 -> 1.5 / 1.0. */
        fun splitOldRisk(oldPct: Double): Pair<Double, Double> {
            val k = (if (oldPct.isFinite() && oldPct > 0.0) oldPct else 2.2) / 2.2
            fun norm(v: Double) = (kotlin.math.round(v * 10.0) / 10.0).coerceIn(0.25, 5.0)
            return Pair(norm(DEFAULT_RISK_S1 * k), norm(DEFAULT_RISK_C4 * k))
        }

        /** Ceilings below this are treated as "no ceiling". */
        const val MIN_DEPOSIT_CEILING = 100.0

        const val DEFAULT_WATCHLIST =
            "ETHUSDT,SOLUSDT,XRPUSDT,BNBUSDT,DOGEUSDT,ADAUSDT,AVAXUSDT,LINKUSDT,SUIUSDT,TONUSDT,DOTUSDT,LTCUSDT,BCHUSDT,NEARUSDT,APTUSDT,UNIUSDT,AAVEUSDT,ARBUSDT,OPUSDT,PEPEUSDT,SHIBUSDT,ORDIUSDT,RLCUSDT,APEUSDT,FLOWUSDT,MANTAUSDT,JTOUSDT,DASHUSDT,ZECUSDT,GALAUSDT,PENDLEUSDT,GRTUSDT,ZILUSDT,ONDOUSDT,SKYUSDT,CRVUSDT,JASMYUSDT,AXSUSDT,KASUSDT,CFXUSDT,CHZUSDT,SUSHIUSDT,COMPUSDT,SNXUSDT,LDOUSDT,CAKEUSDT,FETUSDT,RENDERUSDT,TAOUSDT,WLDUSDT,ENAUSDT,ETHFIUSDT,JUPUSDT,PYTHUSDT,EIGENUSDT,STRKUSDT,ZKUSDT,ZROUSDT,AKTUSDT,ARKMUSDT,AIXBTUSDT,GRASSUSDT,IOSTUSDT,LPTUSDT,TIAUSDT,DYMUSDT,AEVOUSDT,WUSDT,IOUSDT,SANDUSDT,MANAUSDT,ENJUSDT,ROSEUSDT,MINAUSDT,KAVAUSDT,THETAUSDT,EGLDUSDT,ENSUSDT,BLURUSDT,GMTUSDT,MAGICUSDT,WIFUSDT,POPCATUSDT,PNUTUSDT,BOMEUSDT,BRETTUSDT,NEIROUSDT,MEWUSDT,TURBOUSDT,NOTUSDT,VIRTUALUSDT,FLOKIUSDT,BONKUSDT,INJUSDT,SEIUSDT,STXUSDT,IMXUSDT,RUNEUSDT,HYPEUSDT,DYDXUSDT,GMXUSDT,TRXUSDT,XLMUSDT,HBARUSDT,FILUSDT,ATOMUSDT,ETCUSDT,ICPUSDT,ALGOUSDT,VETUSDT,XMRUSDT"

        const val DEFAULT_WATCHLIST_BYBIT =
            "ETHUSDT,SOLUSDT,XRPUSDT,BNBUSDT,DOGEUSDT,ADAUSDT,AVAXUSDT,LINKUSDT,SUIUSDT,TONUSDT,DOTUSDT,LTCUSDT,BCHUSDT,NEARUSDT,APTUSDT,UNIUSDT,AAVEUSDT,ARBUSDT,OPUSDT,ZECUSDT,ONDOUSDT,SKYUSDT,CRVUSDT,JASMYUSDT,AXSUSDT,KASUSDT,CFXUSDT,CHZUSDT,SUSHIUSDT,APEUSDT,COMPUSDT,SNXUSDT,LDOUSDT,CAKEUSDT,FETUSDT,RENDERUSDT,TAOUSDT,WLDUSDT,ENAUSDT,ETHFIUSDT,JUPUSDT,PYTHUSDT,JTOUSDT,EIGENUSDT,STRKUSDT,ZKUSDT,ZROUSDT,AKTUSDT,ARKMUSDT,AIXBTUSDT,GRASSUSDT,IOSTUSDT,LPTUSDT,TIAUSDT,DYMUSDT,MANTAUSDT,AEVOUSDT,WUSDT,IOUSDT,GALAUSDT,SANDUSDT,MANAUSDT,ENJUSDT,FLOWUSDT,ROSEUSDT,MINAUSDT,KAVAUSDT,THETAUSDT,EGLDUSDT,ENSUSDT,BLURUSDT,GMTUSDT,MAGICUSDT,WIFUSDT,POPCATUSDT,PNUTUSDT,BOMEUSDT,BRETTUSDT,MEWUSDT,NOTUSDT,VIRTUALUSDT,1000FLOKIUSDT,1000BONKUSDT,1000PEPEUSDT,1000SHIBUSDT,MOODENGUSDT,GOATUSDT,PENGUUSDT,DOGSUSDT,TRUMPUSDT,INJUSDT,SEIUSDT,TRXUSDT,XLMUSDT,HBARUSDT,HYPEUSDT"

        const val DEFAULT_WATCHLIST_BINANCE = DEFAULT_WATCHLIST_BYBIT
    }
}
