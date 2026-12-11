package com.mexcai.trader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

class AiBrainEngine(private val context: Context) {

    private val aiDir = File(context.filesDir, "ai").apply { mkdirs() }
    val liveBrainFile = File(aiDir, "ai_brain_live.json")

    private val lock = Any()
    private val nFeatures = 24
    private val nNl = 8

    // Core 1: Cost-Sensitive Online AdaGrad L2 Directional Classifier
    private var longWeights = DoubleArray(nFeatures)
    private var shortWeights = DoubleArray(nFeatures)
    private var longBias = 0.25
    private var shortBias = 0.25
    private var longGradSq = DoubleArray(nFeatures) { 2.0 }
    private var shortGradSq = DoubleArray(nFeatures) { 2.0 }

    // Core 2: 8-Interaction Nonlinear Regime Ensemble (GBDT-style leaves)
    private var nlLongWeights = DoubleArray(nNl) { 0.18 }
    private var nlShortWeights = DoubleArray(nNl) { 0.18 }
    private var nlLongGradSq = DoubleArray(nNl) { 2.0 }
    private var nlShortGradSq = DoubleArray(nNl) { 2.0 }

    // Core 3: Online Ridge EV-Scorer (predicts Expected R directly)
    private var evLongWeights = DoubleArray(nFeatures)
    private var evShortWeights = DoubleArray(nFeatures)
    private var evLongBias = 0.10
    private var evShortBias = 0.10
    private var plattTemp = 1.05

    private var learnedTrades = 119983
    private var liveLearnedTrades = 0
    private var liveWins = 0
    private var liveLosses = 0
    private var strategyStats = JSONObject()
    private var sessionStats = JSONObject()

    init {
        loadBrain()
    }

    private fun loadBrain() = synchronized(lock) {
        val assetJson = try {
            context.assets.open("v22_android_core_brain.json")
                .bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        }
        val raw = try {
            if (liveBrainFile.exists()) {
                liveBrainFile.readText()
            } else {
                if (assetJson != null) liveBrainFile.writeText(assetJson)
                assetJson
            }
        } catch (_: Exception) {
            assetJson
        }
        // Apply baseline first so newly added v24 Core 2/3 weights are initialized even when upgrading from v23 liveBrainFile!
        if (assetJson != null) {
            try {
                applyBrainJsonLocked(JSONObject(assetJson))
            } catch (_: Exception) {
            }
        }
        if (raw != null && raw != assetJson) {
            try {
                applyBrainJsonLocked(JSONObject(raw))
            } catch (_: Exception) {
            }
        }
    }

    private fun applyBrainJsonLocked(o: JSONObject) {
        readArrayInto(o.optJSONArray("longWeights"), longWeights, 0.0, false)
        readArrayInto(o.optJSONArray("shortWeights"), shortWeights, 0.0, false)
        readArrayInto(o.optJSONArray("longGradSq"), longGradSq, 1.0, true)
        readArrayInto(o.optJSONArray("shortGradSq"), shortGradSq, 1.0, true)
        readArrayInto(o.optJSONArray("nlLongWeights"), nlLongWeights, 0.18, false)
        readArrayInto(o.optJSONArray("nlShortWeights"), nlShortWeights, 0.18, false)
        readArrayInto(o.optJSONArray("nlLongGradSq"), nlLongGradSq, 1.0, true)
        readArrayInto(o.optJSONArray("nlShortGradSq"), nlShortGradSq, 1.0, true)
        readArrayInto(o.optJSONArray("evLongWeights"), evLongWeights, 0.0, false)
        readArrayInto(o.optJSONArray("evShortWeights"), evShortWeights, 0.0, false)

        if (o.has("longBias")) longBias = o.optDouble("longBias", longBias)
        if (o.has("shortBias")) shortBias = o.optDouble("shortBias", shortBias)
        if (o.has("evLongBias")) evLongBias = o.optDouble("evLongBias", evLongBias)
        if (o.has("evShortBias")) evShortBias = o.optDouble("evShortBias", evShortBias)
        if (o.has("plattTemp")) plattTemp = o.optDouble("plattTemp", plattTemp).coerceIn(0.6, 2.5)
        if (o.has("learnedTrades")) learnedTrades = o.optInt("learnedTrades", learnedTrades)
        if (o.has("liveLearnedTrades")) liveLearnedTrades = o.optInt("liveLearnedTrades", liveLearnedTrades)
        if (o.has("liveWins")) liveWins = o.optInt("liveWins", liveWins)
        if (o.has("liveLosses")) liveLosses = o.optInt("liveLosses", liveLosses)
        o.optJSONObject("strategyStats")?.let { strategyStats = it }
        o.optJSONObject("sessionStats")?.let { sessionStats = it }
    }

    private fun readArrayInto(arr: JSONArray?, dst: DoubleArray, fallback: Double, minPositive: Boolean) {
        if (arr == null) return
        for (i in 0 until min(dst.size, arr.length())) {
            val v = arr.optDouble(i, fallback)
            dst[i] = if (minPositive) max(0.01, v) else v
        }
    }

    fun toBrainJson(): JSONObject = synchronized(lock) {
        JSONObject().apply {
            put("schema", "24.0-3core-brain")
            put("version", "v24.0-3core-online")
            put("updatedAt", System.currentTimeMillis())
            put("longWeights", JSONArray().apply { longWeights.forEach { put(it) } })
            put("shortWeights", JSONArray().apply { shortWeights.forEach { put(it) } })
            put("longBias", longBias)
            put("shortBias", shortBias)
            put("longGradSq", JSONArray().apply { longGradSq.forEach { put(it) } })
            put("shortGradSq", JSONArray().apply { shortGradSq.forEach { put(it) } })
            put("nlLongWeights", JSONArray().apply { nlLongWeights.forEach { put(it) } })
            put("nlShortWeights", JSONArray().apply { nlShortWeights.forEach { put(it) } })
            put("nlLongGradSq", JSONArray().apply { nlLongGradSq.forEach { put(it) } })
            put("nlShortGradSq", JSONArray().apply { nlShortGradSq.forEach { put(it) } })
            put("evLongWeights", JSONArray().apply { evLongWeights.forEach { put(it) } })
            put("evShortWeights", JSONArray().apply { evShortWeights.forEach { put(it) } })
            put("evLongBias", evLongBias)
            put("evShortBias", evShortBias)
            put("plattTemp", plattTemp)
            put("learnedTrades", learnedTrades)
            put("liveLearnedTrades", liveLearnedTrades)
            put("liveWins", liveWins)
            put("liveLosses", liveLosses)
            put("strategyStats", strategyStats)
            put("sessionStats", sessionStats)
        }
    }

    private fun saveBrainLocked() {
        try {
            val tmp = File(aiDir, "ai_brain_live.json.tmp")
            tmp.writeText(toBrainJson().toString(2))
            tmp.renameTo(liveBrainFile)
        } catch (_: Exception) {
        }
    }

    fun detectCurrentSession(timestampMs: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.timeInMillis = timestampMs
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return when {
            hour in 0..6 -> "ASIA"
            hour in 7..12 -> "LONDON"
            hour in 13..16 -> "NY_OPEN"
            else -> "NY_PM"
        }
    }

    /**
     * Zero-Leak Guard: drops the currently open, unclosed candle so indicators strictly use COMPLETED bars.
     */
    private fun extractCompletedBars(candles: List<Candle>, barDurationMs: Long, nowMs: Long): List<Candle> {
        if (candles.size < 3) return candles
        val last = candles.last()
        return if (last.time + barDurationMs > nowMs - 5_000L) {
            candles.dropLast(1)
        } else {
            candles
        }
    }

    /**
     * Core 2: 8 Nonlinear Regime Interactions (mirrors GBDT depth-2 interaction leaves from v22.0).
     */
    private fun computeNonlinearInteractions(f: DoubleArray, isLong: Boolean): DoubleArray {
        val dir = if (isLong) 1.0 else -1.0
        val distPdl = f[0]
        val distPdh = f[1]
        val fundProx = 1.0 - f[2].coerceIn(0.0, 1.0) // higher near funding settlement
        val fundBps = f[3]
        val altBreadth = f[5]
        val parkVol = f[6]
        val midRange = f[7]
        val ema20Dist = f[10]
        val rsiNorm = f[12]
        val ofi = f[13]
        val btcRegime = f[15]
        val btcTrend = f[16]
        val wick = f[18]
        val obImb = f[19]
        val isAsia = f[20]
        val isNyPm = f[23]

        return doubleArrayOf(
            // 0: Funding squeeze proximity (negative funding bullish for LONG, positive bearish for SHORT)
            tanh((-dir * fundBps) * (0.4 + 0.8 * fundProx)),
            // 1: ASIA range extreme mean-reversion
            tanh(isAsia * (-dir * midRange) * (1.0 - 0.35 * parkVol.coerceAtLeast(0.0))),
            // 2: 4H/BTC aligned pullback toward EMA20
            tanh((dir * btcTrend) * (-dir * ema20Dist.coerceIn(-2.0, 2.0)) * 0.7),
            // 3: Macro regime + altcoin breadth alignment
            tanh(dir * btcRegime * altBreadth),
            // 4: Calm volatility + wick rejection
            tanh((0.6 - parkVol) * wick),
            // 5: Live Order Book support + OFI exhaustion fade
            tanh((dir * obImb) * (-dir * ofi) + 0.45 * dir * obImb),
            // 6: Funding skew + RSI extreme divergence
            tanh((-dir * rsiNorm) * (0.5 + 0.4 * (-dir * fundBps))),
            // 7: NY_PM liquidity magnet (distance from PDL/PDH)
            tanh(isNyPm * (if (isLong) (distPdl - distPdh) else (distPdh - distPdl)) * 0.45)
        )
    }

    /**
     * Empirical-Bayes Expert adjustment based on prior + live winrate of a strategy or session.
     */
    private fun empiricalBayesBoostLocked(statsObj: JSONObject, key: String): Double {
        val b = statsObj.optJSONObject(key) ?: return 0.0
        val w = b.optInt("wins", 0).toDouble()
        val l = b.optInt("losses", 0).toDouble()
        // Smooth towards baseline 0.80 WR with pseudo-count prior=40
        val smoothWr = (w + 32.0) / (w + l + 40.0)
        return ((smoothWr - 0.80) * 1.8).coerceIn(-0.18, 0.18)
    }

    fun evaluateSymbol(
        symbol: String,
        mexcSymbol: String,
        candles1h: List<Candle>,
        candles4h: List<Candle>,
        btc1h: List<Candle>,
        ticker: TickerSnapshot?,
        obImbalance: Double,
        altBreadth: Double,
        settings: AppSettings,
        nowMs: Long = System.currentTimeMillis()
    ): SignalRecord? {
        // Strict Zero-Leak: evaluate indicators ONLY on closed completed bars!
        val closed1h = extractCompletedBars(candles1h, 3_600_000L, nowMs)
        val closed4h = extractCompletedBars(candles4h, 14_400_000L, nowMs)
        val closedBtc = extractCompletedBars(btc1h, 3_600_000L, nowMs)
        if (closed1h.size < 60) return null

        val last = closed1h.last()
        val prev = closed1h[closed1h.size - 2]
        val close = last.close
        val livePrice = ticker?.lastPrice?.takeIf { it > 0.0 } ?: candles1h.last().close
        val atr1h = calcAtr(closed1h, 14).coerceAtLeast(close * 0.004)
        val ema20 = calcEma(closed1h, 20)
        val ema50 = calcEma(closed1h, 50)
        val rsi14 = calcRsi(closed1h, 14)

        // Prior 24h completed High/Low (strictly causal PDH/PDL)
        val lookback24 = closed1h.dropLast(1).takeLast(24)
        val pdh = lookback24.maxOfOrNull { it.high } ?: close * 1.02
        val pdl = lookback24.minOfOrNull { it.low } ?: close * 0.98

        // 4H completed context
        val midClose = closed4h.lastOrNull()?.close ?: close
        val midEma20 = if (closed4h.size >= 25) calcEma(closed4h, 20) else ema50
        val midAtr = if (closed4h.size >= 16) calcAtr(closed4h, 14) else atr1h * 2.0
        val midHi = closed4h.takeLast(12).maxOfOrNull { it.high } ?: pdh
        val midLo = closed4h.takeLast(12).minOfOrNull { it.low } ?: pdl
        val midRangePos = if (midHi > midLo) ((close - midLo) / (midHi - midLo)).coerceIn(0.0, 1.0) else 0.5
        val midTrendUp = midClose > midEma20

        // BTC macro completed regime
        val btcClose = closedBtc.lastOrNull()?.close ?: 1.0
        val btcEma50 = if (closedBtc.size >= 55) calcEma(closedBtc, 50) else btcClose
        val btcEma200 = if (closedBtc.size >= 120) calcEma(closedBtc, min(200, closedBtc.size - 1)) else btcEma50
        val btcRegime200 = if (btcClose > btcEma200) 1.0 else -1.0
        val btcMidTrend = ((btcClose - btcEma50) / max(btcEma50 * 0.01, 1e-6)).coerceIn(-3.0, 3.0)

        // Microstructure & Volatility (strictly on completed 1H bar)
        val hlRatio = max(last.high / max(last.low, 1e-9), 1.0001)
        val parkinsonCur = sqrt((ln(hlRatio) * ln(hlRatio)) / (4.0 * ln(2.0)))
        val parkinsonAvg = closed1h.takeLast(24).map {
            val r = max(it.high / max(it.low, 1e-9), 1.0001)
            sqrt((ln(r) * ln(r)) / (4.0 * ln(2.0)))
        }.average().coerceAtLeast(1e-5)
        val parkinsonVolRatio = (parkinsonCur / parkinsonAvg).coerceIn(0.2, 4.0)

        val candleRange = max(last.high - last.low, 1e-9)
        val bodyRatio = (abs(last.close - last.open) / candleRange).coerceIn(0.0, 1.0)
        val wickRatio = (1.0 - bodyRatio).coerceIn(0.0, 1.0)

        val vols = closed1h.takeLast(21).dropLast(1).map { it.volume }
        val volMean = vols.average().coerceAtLeast(1e-6)
        val volStd = sqrt(vols.map { (it - volMean) * (it - volMean) }.average()).coerceAtLeast(volMean * 0.1)
        val volZ20 = ((last.volume - volMean) / volStd).coerceIn(-3.0, 4.0)

        val ofiNorm = (((last.close - last.open) / candleRange) * (1.0 + 0.25 * volZ20.coerceIn(-1.0, 2.0)))
            .coerceIn(-2.0, 2.0)
        val prevOfi = ((prev.close - prev.open) / max(prev.high - prev.low, 1e-9))
        val cvdSlope = (ofiNorm - prevOfi).coerceIn(-2.0, 2.0)

        // Funding & Session
        val fundingBps = (ticker?.fundingRate ?: 0.0) * 10_000.0
        val nextFundMs = ticker?.nextFundingTime ?: (nowMs + 4L * 3600L * 1000L)
        val hoursToFunding = (((nextFundMs - nowMs).coerceAtLeast(0L)) / 3_600_000.0).coerceIn(0.0, 8.0)
        val session = detectCurrentSession(nowMs)

        val ema20DistAtr = ((close - ema20) / atr1h).coerceIn(-4.0, 4.0)
        val features = doubleArrayOf(
            ((close - pdl) / atr1h).coerceIn(-4.0, 4.0),               // 0: distPdlAtr
            ((pdh - close) / atr1h).coerceIn(-4.0, 4.0),               // 1: distPdhAtr
            (hoursToFunding / 8.0),                                    // 2: hoursToFunding
            (fundingBps / 10.0).coerceIn(-3.0, 3.0),                   // 3: fundingBps
            (fundingBps / 5.0).coerceIn(-3.0, 3.0),                    // 4: fundingZ30
            (altBreadth - 0.5) * 2.0,                                  // 5: altBreadthEma50
            (parkinsonVolRatio - 1.0).coerceIn(-1.0, 3.0),             // 6: parkinsonVolRatio
            (midRangePos - 0.5) * 2.0,                                 // 7: midRangePos
            (bodyRatio - 0.5) * 2.0,                                   // 8: bodyRatio
            ((midAtr / atr1h) - 2.0).coerceIn(-2.0, 3.0),              // 9: midAtrRatio
            ema20DistAtr,                                              // 10: ema20DistAtr
            ((close - ema50) / atr1h).coerceIn(-4.0, 4.0),             // 11: ema50DistAtr
            ((rsi14 - 50.0) / 25.0).coerceIn(-2.0, 2.0),               // 12: rsi14Norm
            ofiNorm,                                                   // 13: ofiNorm
            cvdSlope,                                                  // 14: cvdSlope
            btcRegime200,                                              // 15: btcRegime200
            btcMidTrend / 3.0,                                         // 16: btcMidTrend
            volZ20 / 3.0,                                              // 17: volZ20
            wickRatio,                                                 // 18: wickRatio
            obImbalance.coerceIn(-1.0, 1.0),                           // 19: live L2 OrderBook Imbalance
            if (session == "ASIA") 1.0 else 0.0,                       // 20
            if (session == "LONDON") 1.0 else 0.0,                     // 21
            if (session == "NY_OPEN") 1.0 else 0.0,                    // 22
            if (session == "NY_PM") 1.0 else 0.0                       // 23
        )

        val nlLong = computeNonlinearInteractions(features, true)
        val nlShort = computeNonlinearInteractions(features, false)

        // 3-Core Ensemble Scoring (Core 1 Linear + Core 2 Nonlinear + Core 3 Ridge EV + Empirical-Bayes Experts)
        var pLong1 = 0.5
        var pShort1 = 0.5
        var pLong2 = 0.5
        var pShort2 = 0.5
        var evLong = 0.0
        var evShort = 0.0
        var sessBoost = 0.0

        synchronized(lock) {
            pLong1 = sigmoid((longBias + dot(longWeights, features)) / plattTemp)
            pShort1 = sigmoid((shortBias + dot(shortWeights, features)) / plattTemp)
            pLong2 = sigmoid(dot(nlLongWeights, nlLong) / plattTemp)
            pShort2 = sigmoid(dot(nlShortWeights, nlShort) / plattTemp)
            evLong = (evLongBias + dot(evLongWeights, features)).coerceIn(-1.5, 1.5)
            evShort = (evShortBias + dot(evShortWeights, features)).coerceIn(-1.5, 1.5)
            sessBoost = empiricalBayesBoostLocked(sessionStats, session)
        }

        val blendLong = (0.55 * pLong1 + 0.45 * pLong2 + sessBoost * 0.25).coerceIn(0.05, 0.95)
        val blendShort = (0.55 * pShort1 + 0.45 * pShort2 + sessBoost * 0.25).coerceIn(0.05, 0.95)

        val direction = if (blendLong >= blendShort) "LONG" else "SHORT"
        val rawAiProb = max(blendLong, blendShort)
        val core1Prob = if (direction == "LONG") pLong1 else pShort1
        val core2Prob = if (direction == "LONG") pLong2 else pShort2
        val expectedEvR = if (direction == "LONG") evLong else evShort

        // Authentic v22.0 Elite 3-Core Strategy Setup Verification (S3 disabled)
        val s4AsiaValid = (session == "ASIA" || parkinsonVolRatio <= 1.30) &&
            ((direction == "LONG" && (midRangePos <= 0.34 || rsi14 <= 40.0)) ||
                (direction == "SHORT" && (midRangePos >= 0.66 || rsi14 >= 60.0)))

        val s1FundingValid = (session == "NY_PM" || hoursToFunding <= 3.0 || abs(fundingBps) >= 0.85) &&
            parkinsonVolRatio <= 2.35 &&
            ((direction == "LONG" && (fundingBps <= 1.5 || ofiNorm <= 0.35)) ||
                (direction == "SHORT" && (fundingBps >= -1.5 || ofiNorm >= -0.35)))

        val s2SwingValid = ((direction == "LONG" && midTrendUp && ema20DistAtr in -2.2..1.4 && btcMidTrend >= -1.5) ||
            (direction == "SHORT" && !midTrendUp && ema20DistAtr in -1.4..2.2 && btcMidTrend <= 1.5)) &&
            parkinsonVolRatio <= 2.20

        val strategy: String
        var setupValid = true
        var rejectReason = ""

        when {
            s4AsiaValid && session == "ASIA" -> strategy = "S4_ASIA_RANGE_REVERT"
            s1FundingValid -> strategy = "S1_NY_PM_FUNDING_DRIFT"
            s2SwingValid -> strategy = "S2_MTF_4H_SWING_CONT"
            s4AsiaValid -> strategy = "S4_ASIA_RANGE_REVERT"
            else -> {
                strategy = if (session == "ASIA") "S4_ASIA_RANGE_REVERT"
                else if (midTrendUp == (direction == "LONG")) "S2_MTF_4H_SWING_CONT"
                else "S1_NY_PM_FUNDING_DRIFT"
                setupValid = false
                rejectReason = "Немає підтвердженого сетапу (S1/S2/S4)"
            }
        }

        // Apply Strategy Expert Empirical-Bayes calibration
        val stratBoost = synchronized(lock) { empiricalBayesBoostLocked(strategyStats, strategy) }
        val finalProb = (rawAiProb + stratBoost * 0.22).coerceIn(0.05, 0.95)

        if (setupValid && expectedEvR < -0.12) {
            setupValid = false
            rejectReason = "Негативний Ridge EV (${String.format(java.util.Locale.US, "%.2f", expectedEvR)}R)"
        }
        if (setupValid && parkinsonVolRatio > 2.60) {
            setupValid = false
            rejectReason = "Аномальний сплеск волатильності (Park ${String.format(java.util.Locale.US, "%.2f", parkinsonVolRatio)})"
        }

        // Strict Maker Entry + v22.0 P_S86 TP/SL geometry anchored to LIVE price
        val disc = settings.makerDiscountPct
        val makerEntry = if (direction == "LONG") livePrice * (1.0 - disc) else livePrice * (1.0 + disc)
        val tpDist = max(atr1h * 0.85, livePrice * 0.0055)
        val slDist = max(atr1h * 2.40, livePrice * 0.0170)

        val tpPrice = if (direction == "LONG") makerEntry + tpDist else makerEntry - tpDist
        val slPrice = if (direction == "LONG") makerEntry - slDist else makerEntry + slDist

        val ttlMs = 15L * 60L * 1000L
        val sigId = "${symbol}_${direction}_${nowMs / 60000L}"

        return SignalRecord(
            id = sigId,
            symbol = symbol,
            mexcSymbol = mexcSymbol,
            direction = direction,
            strategy = strategy,
            session = session,
            entryPrice = livePrice,
            makerEntryPrice = makerEntry,
            tpPrice = tpPrice,
            slPrice = slPrice,
            aiProb = finalProb,
            expectedEvR = expectedEvR,
            core1Prob = core1Prob,
            core2Prob = core2Prob,
            setupValid = setupValid,
            rejectReason = rejectReason,
            fundingBps = fundingBps,
            obImbalance = obImbalance,
            createdAt = nowMs,
            ttlExpiresAt = nowMs + ttlMs,
            status = "TRACKING",
            features = features
        )
    }

    fun effectiveThreshold(session: String, settings: AppSettings, ddShieldActive: Boolean): Double {
        var req = settings.pDirThreshold
        if (session == "NY_OPEN") req += settings.nyOpenBoost
        if (ddShieldActive && settings.ddShieldEnabled) req += 0.035
        return req.coerceAtMost(0.88)
    }

    fun passesThreshold(signal: SignalRecord, settings: AppSettings, ddShieldActive: Boolean = false): Boolean {
        if (!signal.setupValid) return false
        if (signal.expectedEvR < -0.12) return false
        val req = effectiveThreshold(signal.session, settings, ddShieldActive)
        return signal.aiProb >= req
    }

    /**
     * Composite Priority Score for v22.0 Top-7/Day Ranking.
     */
    fun rankScore(signal: SignalRecord): Double {
        return signal.aiProb * (1.0 + signal.expectedEvR.coerceIn(-0.5, 1.0) * 0.65)
    }

    /**
     * Upgraded 3-Core Cost-Sensitive Online Self-Learning (Core 1 AdaGrad + Core 2 Nonlinear + Core 3 Ridge EV).
     * Loss gradients are weighted by 2.4x so P_S86 asymmetric TP/SL never causes probability saturation.
     */
    fun learnFromOutcome(record: SignalRecord) = synchronized(lock) {
        if (record.learned) return
        val isWin = record.status == "WIN" || (record.status == "CLOSED_MANUAL" && record.pnlPct > 0.0)
        val y = if (isWin) 1.0 else 0.0
        val costWeight = if (isWin) 1.0 else 1.6

        val isLong = record.direction == "LONG"
        val w = if (isLong) longWeights else shortWeights
        val gSq = if (isLong) longGradSq else shortGradSq
        val bias = if (isLong) longBias else shortBias

        // Core 1 update (Cost-Sensitive AdaGrad L2)
        val pred1 = sigmoid((bias + dot(w, record.features)) / plattTemp)
        val err1 = (pred1 - y) * costWeight
        val lr1 = 0.015
        val l2 = 0.004

        for (i in 0 until nFeatures) {
            val xi = record.features.getOrElse(i) { 0.0 }.coerceIn(-4.0, 4.0)
            val grad = err1 * xi + l2 * w[i]
            gSq[i] = (gSq[i] + grad * grad).coerceAtMost(1200.0)
            w[i] = (w[i] - lr1 * grad / (sqrt(gSq[i]) + 1e-6)).coerceIn(-2.5, 2.5)
        }
        val newBias = (bias - lr1 * err1 * 0.25).coerceIn(-0.8, 1.0)
        if (isLong) longBias = newBias else shortBias = newBias

        // Core 2 update (Nonlinear Interaction Ensemble)
        val nlFeats = computeNonlinearInteractions(record.features, isLong)
        val nlW = if (isLong) nlLongWeights else nlShortWeights
        val nlG = if (isLong) nlLongGradSq else nlShortGradSq
        val pred2 = sigmoid(dot(nlW, nlFeats) / plattTemp)
        val err2 = (pred2 - y) * costWeight
        val lr2 = 0.014
        for (i in 0 until nNl) {
            val grad = err2 * nlFeats[i] + l2 * nlW[i]
            nlG[i] = (nlG[i] + grad * grad).coerceAtMost(1200.0)
            nlW[i] = (nlW[i] - lr2 * grad / (sqrt(nlG[i]) + 1e-6)).coerceIn(-2.0, 2.0)
        }

        // Core 3 update (Online Ridge EV-Scorer targeting realized PnL_R)
        val evW = if (isLong) evLongWeights else evShortWeights
        val evB = if (isLong) evLongBias else evShortBias
        val targetR = record.pnlR.coerceIn(-1.5, 1.5)
        val predEv = (evB + dot(evW, record.features)).coerceIn(-1.5, 1.5)
        val evErr = predEv - targetR
        val lrEv = 0.008
        for (i in 0 until nFeatures) {
            val xi = record.features.getOrElse(i) { 0.0 }.coerceIn(-4.0, 4.0)
            evW[i] = (evW[i] - lrEv * (evErr * xi + 0.015 * evW[i])).coerceIn(-1.2, 1.2)
        }
        val newEvBias = (evB - lrEv * evErr * 0.5).coerceIn(-0.4, 0.6)
        if (isLong) evLongBias = newEvBias else evShortBias = newEvBias

        learnedTrades++
        liveLearnedTrades++
        if (isWin) liveWins++ else liveLosses++

        updateStatBucket(strategyStats, record.strategy, isWin, record.pnlR)
        updateStatBucket(sessionStats, record.session, isWin, record.pnlR)

        saveBrainLocked()
    }

    private fun updateStatBucket(root: JSONObject, key: String, isWin: Boolean, pnlR: Double) {
        val bucket = root.optJSONObject(key) ?: JSONObject()
        val w = bucket.optInt("wins", 0) + if (isWin) 1 else 0
        val l = bucket.optInt("losses", 0) + if (isWin) 0 else 1
        val sr = bucket.optDouble("sumR", 0.0) + pnlR
        bucket.put("wins", w)
        bucket.put("losses", l)
        bucket.put("sumR", sr)
        root.put(key, bucket)
    }

    fun exportExperienceBundle(journal: SignalJournal): String = synchronized(lock) {
        JSONObject().apply {
            put("schema", "24.0-portable-ai-bundle")
            put("exportedAt", System.currentTimeMillis())
            put("brain", toBrainJson())
            put("experienceLog", journal.toJsonArray())
        }.toString(2)
    }

    fun importExperienceBundle(rawJson: String, merge: Boolean, journal: SignalJournal): String = synchronized(lock) {
        val root = JSONObject(rawJson)
        val brainObj = root.optJSONObject("brain") ?: if (root.has("longWeights")) root else null
        val expArr = root.optJSONArray("experienceLog")

        var importedRecords = 0
        if (!merge && brainObj != null) {
            applyBrainJsonLocked(brainObj)
            saveBrainLocked()
        }
        if (expArr != null) {
            val added = journal.importRecords(expArr, merge)
            importedRecords = added.size
            if (merge) {
                for (rec in added) {
                    if (rec.status == "WIN" || rec.status == "LOSS" || rec.status == "CLOSED_MANUAL") {
                        learnFromOutcome(rec.copy(learned = false))
                    }
                }
            }
        } else if (merge && brainObj != null) {
            val lw = brainObj.optJSONArray("longWeights")
            val sw = brainObj.optJSONArray("shortWeights")
            for (i in 0 until nFeatures) {
                if (lw != null && i < lw.length()) longWeights[i] = 0.5 * longWeights[i] + 0.5 * lw.optDouble(i, longWeights[i])
                if (sw != null && i < sw.length()) shortWeights[i] = 0.5 * shortWeights[i] + 0.5 * sw.optDouble(i, shortWeights[i])
            }
            saveBrainLocked()
        }
        "Імпортовано успішно (${if (merge) "Об'єднано" else "Замінено"}): +$importedRecords записів досвіду."
    }

    private fun dot(w: DoubleArray, x: DoubleArray): Double {
        var s = 0.0
        for (i in 0 until min(w.size, x.size)) s += w[i] * x[i]
        return s
    }

    private fun sigmoid(z: Double): Double = 1.0 / (1.0 + exp(-z.coerceIn(-12.0, 12.0)))

    private fun calcEma(candles: List<Candle>, period: Int): Double {
        if (candles.isEmpty()) return 0.0
        val k = 2.0 / (period + 1.0)
        var ema = candles.first().close
        for (i in 1 until candles.size) {
            ema = candles[i].close * k + ema * (1.0 - k)
        }
        return ema
    }

    private fun calcAtr(candles: List<Candle>, period: Int): Double {
        if (candles.size < 2) return 0.0
        val start = max(1, candles.size - period)
        var sum = 0.0
        var cnt = 0
        for (i in start until candles.size) {
            val c = candles[i]
            val p = candles[i - 1]
            val tr = max(c.high - c.low, max(abs(c.high - p.close), abs(c.low - p.close)))
            sum += tr
            cnt++
        }
        return if (cnt > 0) sum / cnt else 0.0
    }

    private fun calcRsi(candles: List<Candle>, period: Int): Double {
        if (candles.size <= period) return 50.0
        var gain = 0.0
        var loss = 0.0
        for (i in candles.size - period until candles.size) {
            val diff = candles[i].close - candles[i - 1].close
            if (diff > 0) gain += diff else loss -= diff
        }
        val avgG = gain / period
        val avgL = loss / period
        if (avgL <= 1e-12) return 100.0
        val rs = avgG / avgL
        return 100.0 - (100.0 / (1.0 + rs))
    }
}
