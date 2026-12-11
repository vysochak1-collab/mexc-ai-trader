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

class AiBrainEngine(private val context: Context) {

    private val aiDir = File(context.filesDir, "ai").apply { mkdirs() }
    val liveBrainFile = File(aiDir, "ai_brain_live.json")

    private val lock = Any()
    private val nFeatures = 24

    private var longWeights = DoubleArray(nFeatures)
    private var shortWeights = DoubleArray(nFeatures)
    private var longBias = 0.22
    private var shortBias = 0.24
    private var longGradSq = DoubleArray(nFeatures) { 1.0 }
    private var shortGradSq = DoubleArray(nFeatures) { 1.0 }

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
        val raw = try {
            if (liveBrainFile.exists()) {
                liveBrainFile.readText()
            } else {
                val assetJson = context.assets.open("v22_android_core_brain.json")
                    .bufferedReader().use { it.readText() }
                liveBrainFile.writeText(assetJson)
                assetJson
            }
        } catch (_: Exception) {
            null
        }
        if (raw != null) {
            applyBrainJsonLocked(JSONObject(raw))
        }
    }

    private fun applyBrainJsonLocked(o: JSONObject) {
        val lw = o.optJSONArray("longWeights")
        val sw = o.optJSONArray("shortWeights")
        val lg = o.optJSONArray("longGradSq")
        val sg = o.optJSONArray("shortGradSq")
        for (i in 0 until nFeatures) {
            if (lw != null && i < lw.length()) longWeights[i] = lw.optDouble(i, 0.0)
            if (sw != null && i < sw.length()) shortWeights[i] = sw.optDouble(i, 0.0)
            if (lg != null && i < lg.length()) longGradSq[i] = max(0.01, lg.optDouble(i, 1.0))
            if (sg != null && i < sg.length()) shortGradSq[i] = max(0.01, sg.optDouble(i, 1.0))
        }
        longBias = o.optDouble("longBias", 0.22)
        shortBias = o.optDouble("shortBias", 0.24)
        learnedTrades = o.optInt("learnedTrades", 119983)
        liveLearnedTrades = o.optInt("liveLearnedTrades", 0)
        liveWins = o.optInt("liveWins", 0)
        liveLosses = o.optInt("liveLosses", 0)
        strategyStats = o.optJSONObject("strategyStats") ?: JSONObject()
        sessionStats = o.optJSONObject("sessionStats") ?: JSONObject()
    }

    fun toBrainJson(): JSONObject = synchronized(lock) {
        JSONObject().apply {
            put("schema", "23.0-core-brain")
            put("version", "v23.0-online-live")
            put("updatedAt", System.currentTimeMillis())
            put("longWeights", JSONArray().apply { longWeights.forEach { put(it) } })
            put("shortWeights", JSONArray().apply { shortWeights.forEach { put(it) } })
            put("longBias", longBias)
            put("shortBias", shortBias)
            put("longGradSq", JSONArray().apply { longGradSq.forEach { put(it) } })
            put("shortGradSq", JSONArray().apply { shortGradSq.forEach { put(it) } })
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
     * Evaluates a symbol using REAL 1H + 4H + 1D candles, BTC macro regime, Funding Rate, and L2 Order Book.
     * Always returns an evaluated SignalRecord candidate (with Strategy + Session + AI P_dir + Entry/TP/SL)
     * so both automated scanning and manual chart entries record exact strategy/session context.
     */
    fun evaluateSymbol(
        symbol: String,
        mexcSymbol: String,
        candles1h: List<Candle>,
        candles4h: List<Candle>,
        btc1h: List<Candle>,
        ticker: TickerSnapshot?,
        obImbalance: Double,
        altBreadth: Double,
        settings: AppSettings
    ): SignalRecord? {
        if (candles1h.size < 60) return null
        val last = candles1h.last()
        val prev = candles1h[candles1h.size - 2]
        val close = ticker?.lastPrice?.takeIf { it > 0.0 } ?: last.close
        val atr1h = calcAtr(candles1h, 14).coerceAtLeast(close * 0.004)
        val ema20 = calcEma(candles1h, 20)
        val ema50 = calcEma(candles1h, 50)
        val rsi14 = calcRsi(candles1h, 14)

        // Prior 24h High/Low (causal PDH/PDL proxy from completed 1H bars)
        val lookback24 = candles1h.dropLast(1).takeLast(24)
        val pdh = lookback24.maxOfOrNull { it.high } ?: close * 1.02
        val pdl = lookback24.minOfOrNull { it.low } ?: close * 0.98

        // 4H context
        val midClose = candles4h.lastOrNull()?.close ?: close
        val midEma20 = if (candles4h.size >= 25) calcEma(candles4h, 20) else ema50
        val midAtr = if (candles4h.size >= 16) calcAtr(candles4h, 14) else atr1h * 2.0
        val midHi = candles4h.takeLast(12).maxOfOrNull { it.high } ?: pdh
        val midLo = candles4h.takeLast(12).minOfOrNull { it.low } ?: pdl
        val midRangePos = if (midHi > midLo) ((close - midLo) / (midHi - midLo)).coerceIn(0.0, 1.0) else 0.5
        val midTrendUp = midClose > midEma20

        // BTC macro regime
        val btcClose = btc1h.lastOrNull()?.close ?: 1.0
        val btcEma50 = if (btc1h.size >= 55) calcEma(btc1h, 50) else btcClose
        val btcEma200 = if (btc1h.size >= 120) calcEma(btc1h, min(200, btc1h.size - 1)) else btcEma50
        val btcRegime200 = if (btcClose > btcEma200) 1.0 else -1.0
        val btcMidTrend = ((btcClose - btcEma50) / max(btcEma50 * 0.01, 1e-6)).coerceIn(-3.0, 3.0)

        // Microstructure & Volatility
        val hlRatio = max(last.high / max(last.low, 1e-9), 1.0001)
        val parkinsonCur = sqrt((ln(hlRatio) * ln(hlRatio)) / (4.0 * ln(2.0)))
        val parkinsonAvg = candles1h.takeLast(24).map {
            val r = max(it.high / max(it.low, 1e-9), 1.0001)
            sqrt((ln(r) * ln(r)) / (4.0 * ln(2.0)))
        }.average().coerceAtLeast(1e-5)
        val parkinsonVolRatio = (parkinsonCur / parkinsonAvg).coerceIn(0.2, 4.0)

        val candleRange = max(last.high - last.low, 1e-9)
        val bodyRatio = (abs(last.close - last.open) / candleRange).coerceIn(0.0, 1.0)
        val wickRatio = (1.0 - bodyRatio).coerceIn(0.0, 1.0)

        val vols = candles1h.takeLast(21).dropLast(1).map { it.volume }
        val volMean = vols.average().coerceAtLeast(1e-6)
        val volStd = sqrt(vols.map { (it - volMean) * (it - volMean) }.average()).coerceAtLeast(volMean * 0.1)
        val volZ20 = ((last.volume - volMean) / volStd).coerceIn(-3.0, 4.0)

        val ofiNorm = (((last.close - last.open) / candleRange) * (1.0 + 0.25 * volZ20.coerceIn(-1.0, 2.0)))
            .coerceIn(-2.0, 2.0)
        val prevOfi = ((prev.close - prev.open) / max(prev.high - prev.low, 1e-9))
        val cvdSlope = (ofiNorm - prevOfi).coerceIn(-2.0, 2.0)

        // Funding & Session
        val fundingBps = (ticker?.fundingRate ?: 0.0) * 10_000.0
        val nowMs = System.currentTimeMillis()
        val nextFundMs = ticker?.nextFundingTime ?: (nowMs + 4L * 3600L * 1000L)
        val hoursToFunding = (((nextFundMs - nowMs).coerceAtLeast(0L)) / 3_600_000.0).coerceIn(0.0, 8.0)
        val session = detectCurrentSession(nowMs)

        // Assemble 24-feature vector (matches v22_android_core_brain.json)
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
            ((close - ema20) / atr1h).coerceIn(-4.0, 4.0),             // 10: ema20DistAtr
            ((close - ema50) / atr1h).coerceIn(-4.0, 4.0),             // 11: ema50DistAtr
            ((rsi14 - 50.0) / 25.0).coerceIn(-2.0, 2.0),               // 12: rsi14Norm
            ofiNorm,                                                   // 13: ofiNorm
            cvdSlope,                                                  // 14: cvdSlope
            btcRegime200,                                              // 15: btcRegime200
            btcMidTrend / 3.0,                                         // 16: btcMidTrend
            volZ20 / 3.0,                                              // 17: volZ20
            wickRatio,                                                 // 18: wickRatio
            obImbalance,                                               // 19: live L2 OrderBook Imbalance
            if (session == "ASIA") 1.0 else 0.0,                       // 20
            if (session == "LONDON") 1.0 else 0.0,                     // 21
            if (session == "NY_OPEN") 1.0 else 0.0,                    // 22
            if (session == "NY_PM") 1.0 else 0.0                       // 23
        )

        // Score LONG and SHORT via Online AdaGrad L2 Brain
        val (pLong, pShort) = synchronized(lock) {
            val zL = longBias + dot(longWeights, features)
            val zS = shortBias + dot(shortWeights, features)
            Pair(sigmoid(zL), sigmoid(zS))
        }

        // Elite 3-Core Strategy Selection (S1, S2, S4 from v22.0)
        val direction = if (pLong >= pShort) "LONG" else "SHORT"
        val aiProb = max(pLong, pShort)

        val strategy = when {
            session == "ASIA" && (midRangePos <= 0.30 || midRangePos >= 0.70 || abs(rsi14 - 50.0) > 10.0) ->
                "S4_ASIA_RANGE_REVERT"
            (session == "NY_PM" || hoursToFunding <= 2.5 || abs(fundingBps) >= 1.2) ->
                "S1_NY_PM_FUNDING_DRIFT"
            (midTrendUp && direction == "LONG") || (!midTrendUp && direction == "SHORT") ->
                "S2_MTF_4H_SWING_CONT"
            else ->
                "S1_NY_PM_FUNDING_DRIFT"
        }

        // Strict Maker Entry + P_S86 TP/SL geometry
        val disc = settings.makerDiscountPct
        val makerEntry = if (direction == "LONG") close * (1.0 - disc) else close * (1.0 + disc)
        val tpDist = max(atr1h * 0.85, close * 0.0055)
        val slDist = max(atr1h * 2.40, close * 0.0170)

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
            entryPrice = close,
            makerEntryPrice = makerEntry,
            tpPrice = tpPrice,
            slPrice = slPrice,
            aiProb = aiProb,
            fundingBps = fundingBps,
            obImbalance = obImbalance,
            createdAt = nowMs,
            ttlExpiresAt = nowMs + ttlMs,
            status = "TRACKING",
            features = features
        )
    }

    fun passesThreshold(signal: SignalRecord, settings: AppSettings): Boolean {
        val required = if (signal.session == "NY_OPEN") {
            settings.pDirThreshold + settings.nyOpenBoost
        } else {
            settings.pDirThreshold
        }
        return signal.aiProb >= required
    }

    /**
     * Online AdaGrad L2 Self-Learning step executed after EVERY resolved signal (WIN or LOSS).
     */
    fun learnFromOutcome(record: SignalRecord) = synchronized(lock) {
        if (record.learned) return
        val isWin = record.status == "WIN" || (record.status == "CLOSED_MANUAL" && record.pnlPct > 0.0)
        val y = if (isWin) 1.0 else 0.0
        val w = if (record.direction == "LONG") longWeights else shortWeights
        val gSq = if (record.direction == "LONG") longGradSq else shortGradSq
        val bias = if (record.direction == "LONG") longBias else shortBias

        val pred = sigmoid(bias + dot(w, record.features))
        val err = pred - y
        val lr = 0.045
        val l2 = 0.002

        for (i in 0 until nFeatures) {
            val xi = record.features.getOrElse(i) { 0.0 }.coerceIn(-4.0, 4.0)
            val grad = err * xi + l2 * w[i]
            gSq[i] = (gSq[i] + grad * grad).coerceAtMost(1000.0)
            w[i] = (w[i] - lr * grad / (sqrt(gSq[i]) + 1e-6)).coerceIn(-2.5, 2.5)
        }
        val newBias = (bias - lr * err * 0.5).coerceIn(-1.5, 1.5)
        if (record.direction == "LONG") longBias = newBias else shortBias = newBias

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
            put("schema", "23.0-portable-ai-bundle")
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
            // Blend weights 50/50 if only a brain file was imported in merge mode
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
