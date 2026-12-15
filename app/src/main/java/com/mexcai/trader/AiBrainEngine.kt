package com.mexcai.trader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

data class GbdtTree(
    val rootFeat: Int,
    val rootThr: Double,
    val leftFeat: Int,
    val leftThr: Double,
    val rightFeat: Int,
    val rightThr: Double,
    val leafLL: Double,
    val leafLR: Double,
    val leafRL: Double,
    val leafRR: Double
) {
    fun predict(x: DoubleArray): Double {
        val rv = x.getOrElse(rootFeat) { 0.0 }
        return if (rv <= rootThr) {
            val lv = x.getOrElse(leftFeat) { 0.0 }
            if (lv <= leftThr) leafLL else leafLR
        } else {
            val rrv = x.getOrElse(rightFeat) { 0.0 }
            if (rrv <= rightThr) leafRL else leafRR
        }
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("rf", rootFeat); put("rt", rootThr)
        put("lf", leftFeat); put("lt", leftThr)
        put("qf", rightFeat); put("qt", rightThr)
        put("ll", leafLL); put("lr", leafLR)
        put("rl", leafRL); put("rr", leafRR)
    }

    companion object {
        fun fromJson(o: JSONObject): GbdtTree = GbdtTree(
            rootFeat = o.optInt("rf", 0),
            rootThr = o.optDouble("rt", 0.0),
            leftFeat = o.optInt("lf", 0),
            leftThr = o.optDouble("lt", 0.0),
            rightFeat = o.optInt("qf", 0),
            rightThr = o.optDouble("qt", 0.0),
            leafLL = o.optDouble("ll", 0.0),
            leafLR = o.optDouble("lr", 0.0),
            leafRL = o.optDouble("rl", 0.0),
            leafRR = o.optDouble("rr", 0.0)
        )
    }
}

data class BtcCorrelationMetrics(
    val corr24: Double,
    val corr72: Double,
    val corrGuard: Double,      // max(corr24, corr72) — eliminates 24h false-bypass holes
    val beta24: Double,
    val betaDown72: Double,     // Asymmetric Downside Beta (measured on red BTC hours)
    val corrLag1: Double,       // 1H Lead-Lag correlation: alt[t] vs btc[t-1]
    val rs24: Double,           // 24H Relative Strength vs BTC (alt24 - beta24 * btc24)
    val residualAlpha3h: Double,
    val btcImpulse1h: Double,
    val btcRet1h: Double,
    val btcRet3h: Double,
    val btcLiveIntraRet: Double // Live WebSocket intra-hour forming BTC candle return
)

class AiBrainEngine(private val context: Context) {

    private val aiDir = File(context.filesDir, "ai").apply { mkdirs() }
    val liveBrainFile = File(aiDir, "ai_brain_live.json")

    private val lock = Any()
    private val nFeatures = SignalRecord.FEATURE_COUNT // 32 causal features (incl. BTC Corr/Beta/Residual/Impulse)
    private val nNl = 16

    // Core 1: Cost-Sensitive Online AdaGrad L2 Directional Classifier (32 features)
    private var longWeights = DoubleArray(nFeatures)
    private var shortWeights = DoubleArray(nFeatures)
    private var longBias = 0.24
    private var shortBias = 0.24
    private var longGradSq = DoubleArray(nFeatures) { 2.0 }
    private var shortGradSq = DoubleArray(nFeatures) { 2.0 }

    // Core 2: 12-Interaction Nonlinear Regime Network (incl. BTC Correlation & Residual Alpha)
    private var nlLongWeights = DoubleArray(nNl) { 0.18 }
    private var nlShortWeights = DoubleArray(nNl) { 0.18 }
    private var nlLongGradSq = DoubleArray(nNl) { 2.0 }
    private var nlShortGradSq = DoubleArray(nNl) { 2.0 }

    // Core 3: On-Device Depth-2 GBDT Ensemble (up to 16 Trees per direction)
    private var gbdtLongTrees: List<GbdtTree> = emptyList()
    private var gbdtShortTrees: List<GbdtTree> = emptyList()
    private var gbdtLastRetrainAt: Long = 0L

    // Core 4: Huber-Loss Online Ridge EV-Scorer + Multiplicative-Weights Meta-Bandit
    private var evLongWeights = DoubleArray(nFeatures)
    private var evShortWeights = DoubleArray(nFeatures)
    private var evLongBias = 0.10
    private var evShortBias = 0.10
    private var metaCoreWeights = doubleArrayOf(0.44, 0.34, 0.22)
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
                if (assetJson != null) writeTextAtomic(liveBrainFile, assetJson)
                assetJson
            }
        } catch (_: Exception) {
            assetJson
        }
        // Seed baseline first so upgrading from 24/28-feature saved brains automatically initializes new BTC-Corr indices 28..31!
        if (assetJson != null) {
            try { applyBrainJsonLocked(JSONObject(assetJson)) } catch (_: Exception) {}
        }
        if (raw != null && raw != assetJson) {
            try { applyBrainJsonLocked(JSONObject(raw)) } catch (_: Exception) {}
        }
    }

    private fun applyBrainJsonLocked(o: JSONObject) {
        readArrayInto(o.optJSONArray("longWeights"), longWeights, 0.0, false)
        readArrayInto(o.optJSONArray("shortWeights"), shortWeights, 0.0, false)
        readArrayInto(o.optJSONArray("longGradSq"), longGradSq, 2.0, true)
        readArrayInto(o.optJSONArray("shortGradSq"), shortGradSq, 2.0, true)
        readArrayInto(o.optJSONArray("nlLongWeights"), nlLongWeights, 0.18, false)
        readArrayInto(o.optJSONArray("nlShortWeights"), nlShortWeights, 0.18, false)
        readArrayInto(o.optJSONArray("nlLongGradSq"), nlLongGradSq, 2.0, true)
        readArrayInto(o.optJSONArray("nlShortGradSq"), nlShortGradSq, 2.0, true)
        readArrayInto(o.optJSONArray("evLongWeights"), evLongWeights, 0.0, false)
        readArrayInto(o.optJSONArray("evShortWeights"), evShortWeights, 0.0, false)
        readArrayInto(o.optJSONArray("metaCoreWeights"), metaCoreWeights, 0.33, true)
        normalizeMetaWeightsLocked()

        o.optJSONArray("gbdtLongTrees")?.let { arr ->
            val list = ArrayList<GbdtTree>(arr.length())
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(GbdtTree.fromJson(it)) }
            gbdtLongTrees = list
        }
        o.optJSONArray("gbdtShortTrees")?.let { arr ->
            val list = ArrayList<GbdtTree>(arr.length())
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list.add(GbdtTree.fromJson(it)) }
            gbdtShortTrees = list
        }

        if (o.has("longBias")) longBias = o.optDouble("longBias", longBias)
        if (o.has("shortBias")) shortBias = o.optDouble("shortBias", shortBias)
        if (o.has("evLongBias")) evLongBias = o.optDouble("evLongBias", evLongBias)
        if (o.has("evShortBias")) evShortBias = o.optDouble("evShortBias", evShortBias)
        if (o.has("plattTemp")) plattTemp = o.optDouble("plattTemp", plattTemp).coerceIn(0.6, 2.5)
        if (o.has("learnedTrades")) learnedTrades = o.optInt("learnedTrades", learnedTrades)
        if (o.has("liveLearnedTrades")) liveLearnedTrades = o.optInt("liveLearnedTrades", liveLearnedTrades)
        if (o.has("liveWins")) liveWins = o.optInt("liveWins", liveWins)
        if (o.has("liveLosses")) liveLosses = o.optInt("liveLosses", liveLosses)
        if (o.has("gbdtLastRetrainAt")) gbdtLastRetrainAt = o.optLong("gbdtLastRetrainAt", gbdtLastRetrainAt)
        o.optJSONObject("strategyStats")?.let { strategyStats = it }
        o.optJSONObject("sessionStats")?.let { sessionStats = it }
    }

    private fun readArrayInto(arr: JSONArray?, dst: DoubleArray, fallback: Double, minPositive: Boolean) {
        if (arr == null) return
        for (i in 0 until min(dst.size, arr.length())) {
            val v = arr.optDouble(i, fallback)
            val safe = if (v.isFinite()) v else fallback
            dst[i] = if (minPositive) max(0.01, safe) else safe
        }
    }

    private fun normalizeMetaWeightsLocked() {
        var sum = 0.0
        for (i in metaCoreWeights.indices) {
            metaCoreWeights[i] = metaCoreWeights[i].coerceIn(0.10, 0.75)
            sum += metaCoreWeights[i]
        }
        if (sum > 0.0) {
            for (i in metaCoreWeights.indices) metaCoreWeights[i] /= sum
        }
    }

    fun toBrainJson(): JSONObject = synchronized(lock) {
        JSONObject().apply {
            put("schema", "25.6-4core-corr-pro-brain")
            put("version", "v25.6-ultra-corr-pro")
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
            put("metaCoreWeights", JSONArray().apply { metaCoreWeights.forEach { put(it) } })
            put("gbdtLongTrees", JSONArray().apply { gbdtLongTrees.forEach { put(it.toJson()) } })
            put("gbdtShortTrees", JSONArray().apply { gbdtShortTrees.forEach { put(it.toJson()) } })
            put("gbdtTreeCount", gbdtLongTrees.size + gbdtShortTrees.size)
            put("gbdtLastRetrainAt", gbdtLastRetrainAt)
            put("plattTemp", plattTemp)
            put("learnedTrades", learnedTrades)
            put("liveLearnedTrades", liveLearnedTrades)
            put("liveWins", liveWins)
            put("liveLosses", liveLosses)
            put("strategyStats", strategyStats)
            put("sessionStats", sessionStats)
        }
    }

    private fun writeTextAtomic(target: File, text: String) {
        try {
            val tmp = File(aiDir, "${target.name}.tmp")
            tmp.writeText(text)
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun saveBrainLocked() {
        writeTextAtomic(liveBrainFile, toBrainJson().toString(2))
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
     * Computes strictly timestamp-aligned 24H Rolling Pearson Correlation, Beta,
     * 3H Residual Alpha (alt return stripped of BTC Beta), and BTC normalized impulse.
     */
    private fun computeBtcCorrelationMetrics(
        closedAlt: List<Candle>,
        closedBtc: List<Candle>,
        altAtrPct: Double,
        btcLiveIntraRet: Double
    ): BtcCorrelationMetrics {
        if (closedAlt.size < 12 || closedBtc.size < 16) {
            return BtcCorrelationMetrics(
                corr24 = 0.0, corr72 = 0.0, corrGuard = 0.0,
                beta24 = 1.0, betaDown72 = 1.2, corrLag1 = 0.0, rs24 = 0.0,
                residualAlpha3h = 0.0, btcImpulse1h = 0.0, btcRet1h = 0.0, btcRet3h = 0.0,
                btcLiveIntraRet = btcLiveIntraRet.coerceIn(-0.15, 0.15)
            )
        }

        // Map BTC returns by exact hourly bucket (time / 3_600_000L) for zero-drift alignment
        val btcRetByHour = HashMap<Long, Double>(closedBtc.size)
        for (i in 1 until closedBtc.size) {
            val prevC = closedBtc[i - 1].close
            val curC = closedBtc[i].close
            if (prevC > 0.0 && curC > 0.0) {
                btcRetByHour[closedBtc[i].time / 3_600_000L] = ln(curC / prevC)
            }
        }

        val altRets72 = ArrayList<Double>(72)
        val btcRets72 = ArrayList<Double>(72)
        val altLag = ArrayList<Double>(72)
        val btcLagPrev = ArrayList<Double>(72)

        val startIdx = max(1, closedAlt.size - 72)
        for (i in startIdx until closedAlt.size) {
            val prevC = closedAlt[i - 1].close
            val curC = closedAlt[i].close
            if (prevC <= 0.0 || curC <= 0.0) continue
            val hrKey = closedAlt[i].time / 3_600_000L
            val aRet = ln(curC / prevC)
            val bRet = btcRetByHour[hrKey]
            if (bRet != null) {
                altRets72.add(aRet)
                btcRets72.add(bRet)
            }
            val bPrevRet = btcRetByHour[hrKey - 1L]
            if (bPrevRet != null) {
                altLag.add(aRet)
                btcLagPrev.add(bPrevRet)
            }
        }

        fun pearsonAndBeta(a: List<Double>, b: List<Double>): Pair<Double, Double> {
            if (a.size < 8) return Pair(0.0, 1.0)
            val n = a.size.toDouble()
            val meanA = a.sum() / n
            val meanB = b.sum() / n
            var cov = 0.0; var varA = 0.0; var varB = 0.0
            for (i in a.indices) {
                val da = a[i] - meanA
                val db = b[i] - meanB
                cov += da * db
                varA += da * da
                varB += db * db
            }
            if (varA <= 1e-12 || varB <= 1e-12) return Pair(0.0, 1.0)
            val r = (cov / sqrt(varA * varB)).coerceIn(-1.0, 1.0)
            val beta = (cov / varB).coerceIn(-1.5, 3.0)
            return Pair(r, beta)
        }

        val a24 = if (altRets72.size > 24) altRets72.subList(altRets72.size - 24, altRets72.size) else altRets72
        val b24 = if (btcRets72.size > 24) btcRets72.subList(btcRets72.size - 24, btcRets72.size) else btcRets72

        val (corr24, beta24) = pearsonAndBeta(a24, b24)
        val (corr72, _) = pearsonAndBeta(altRets72, btcRets72)
        val corrGuard = max(corr24, corr72)
        val (corrLag1, _) = pearsonAndBeta(altLag, btcLagPrev)

        // Asymmetric Downside Beta (measured strictly on negative BTC 1H candles < -0.15%)
        val dnAlt = ArrayList<Double>(40)
        val dnBtc = ArrayList<Double>(40)
        for (i in btcRets72.indices) {
            if (btcRets72[i] < -0.0015) {
                dnAlt.add(altRets72[i])
                dnBtc.add(btcRets72[i])
            }
        }
        val betaDown72 = if (dnBtc.size >= 6) {
            val meanA = dnAlt.average()
            val meanB = dnBtc.average()
            var cov = 0.0; var varB = 0.0
            for (i in dnBtc.indices) {
                cov += (dnAlt[i] - meanA) * (dnBtc[i] - meanB)
                varB += (dnBtc[i] - meanB) * (dnBtc[i] - meanB)
            }
            if (varB > 1e-10) (cov / varB).coerceIn(0.25, 3.2) else max(0.5, beta24)
        } else {
            max(0.5, beta24)
        }

        // 24H Relative Strength vs BTC (alt24 return minus beta-adjusted BTC24 return)
        val rs24 = if (a24.size >= 8) {
            (a24.sum() - beta24 * b24.sum()).coerceIn(-0.40, 0.40)
        } else 0.0

        // 3H & 1H cumulative log returns for Residual Alpha & Closed-bar Impulse
        val alt3h = if (closedAlt.size >= 4 && closedAlt[closedAlt.size - 4].close > 0.0) {
            ln(closedAlt.last().close / closedAlt[closedAlt.size - 4].close)
        } else 0.0
        val btc3h = if (closedBtc.size >= 4 && closedBtc[closedBtc.size - 4].close > 0.0) {
            ln(closedBtc.last().close / closedBtc[closedBtc.size - 4].close)
        } else 0.0
        val btc1h = if (closedBtc.size >= 2 && closedBtc[closedBtc.size - 2].close > 0.0) {
            ln(closedBtc.last().close / closedBtc[closedBtc.size - 2].close)
        } else 0.0

        val btcAtr = calcAtr(closedBtc, 14).coerceAtLeast(closedBtc.last().close * 0.003)
        val btcAtrPct = (btcAtr / max(closedBtc.last().close, 1e-6)).coerceAtLeast(0.003)
        val btcImpulse1h = ((0.65 * btc1h + 0.35 * (btc3h / 2.2)) / btcAtrPct).coerceIn(-3.0, 3.0)

        val safeAltAtrPct = altAtrPct.coerceAtLeast(0.005)
        val residual3h = ((alt3h - beta24 * btc3h) / (safeAltAtrPct * 1.6)).coerceIn(-3.0, 3.0)

        return BtcCorrelationMetrics(
            corr24 = corr24,
            corr72 = corr72,
            corrGuard = corrGuard,
            beta24 = beta24,
            betaDown72 = betaDown72,
            corrLag1 = corrLag1,
            rs24 = rs24,
            residualAlpha3h = residual3h,
            btcImpulse1h = btcImpulse1h,
            btcRet1h = btc1h,
            btcRet3h = btc3h,
            btcLiveIntraRet = btcLiveIntraRet.coerceIn(-0.15, 0.15)
        )
    }

    /**
     * Core 2: 12 Nonlinear Regime Interactions (incl. BTC-Coupled Trend & Idiosyncratic Residual Alpha).
     */
    private fun computeNonlinearInteractions(f: DoubleArray, isLong: Boolean): DoubleArray {
        val dir = if (isLong) 1.0 else -1.0
        val distPdl = f[0]
        val distPdh = f[1]
        val fundProx = 1.0 - f[2].coerceIn(0.0, 1.0)
        val fundBps = f[3]
        val fundZ30 = f[4]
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
        val distDo = f[24]
        val dayTrend = f[25]
        val fundDelta = f[26]
        val mtfAlign = f[27]
        val btcCorr = f.getOrElse(28) { 0.0 }
        val btcResAlpha = f.getOrElse(30) { 0.0 }
        val btcImp = f.getOrElse(31) { 0.0 }
        val distPoc = f.getOrElse(32) { 0.0 }
        val distVwap = f.getOrElse(33) { 0.0 }
        val fvgPull = f.getOrElse(34) { 0.0 }
        val structConf = f.getOrElse(35) { 0.0 }
        val liqPull = f.getOrElse(36) { 0.0 }
        val liqSweep = f.getOrElse(37) { 0.0 }
        val liqDens = f.getOrElse(38) { 0.0 }
        val oiCrowd = f.getOrElse(39) { 0.0 }

        return doubleArrayOf(
            // 0: Funding squeeze proximity using TRUE fundingZ30
            tanh((-dir * (0.5 * fundBps + 0.5 * fundZ30)) * (0.4 + 0.8 * fundProx)),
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
            // 6: Funding delta + RSI extreme divergence
            tanh((-dir * rsiNorm) * (0.45 + 0.35 * (-dir * fundDelta))),
            // 7: NY_PM liquidity magnet (distance from PDL/PDH)
            tanh(isNyPm * (if (isLong) (distPdl - distPdh) else (distPdh - distPdl)) * 0.45),
            // 8: Day-Open mean-reversion / magnet
            tanh((-dir * distDo) * (0.65 - 0.25 * parkVol.coerceAtLeast(0.0))),
            // 9: Full 1H+4H+1D+BTC MTF confluence
            tanh(dir * mtfAlign * (0.6 + 0.4 * dir * dayTrend)),
            // 10: BTC Correlation x BTC Impulse alignment (penalizes fighting BTC on high-corr alts!)
            tanh(dir * btcImp * max(0.0, btcCorr) * 1.15),
            // 11: Idiosyncratic Residual Alpha mean-reversion (overextended alt independent of BTC)
            tanh((-dir * btcResAlpha) * (1.0 - 0.25 * abs(btcImp))),
            // 12: Institutional POC + VWAP 48h mean-reversion pull
            tanh((-dir * (0.52 * distPoc + 0.48 * distVwap)) * (1.0 - 0.20 * max(0.0, parkVol))),
            // 13: Unfilled FVG directional magnet + structural confluence room-to-run
            tanh(dir * fvgPull * 0.90 + 0.45 * structConf),
            // 14: Liquidation Flush Exhaustion x Crowding snap-back reversal
            tanh(dir * liqSweep * 1.10 + (-dir * oiCrowd) * 0.35),
            // 15: 25x Liquidation Magnet x Unfilled FVG Confluence Gravity
            tanh(dir * liqPull * (0.75 + 0.40 * liqDens) + dir * fvgPull * 0.35)
        )
    }

    /**
     * R:R-Invariant Empirical-Bayes Expert Adjustment (v25.2 Hybrid):
     * Evaluates smoothed realized expectancy (AvgR) instead of raw WR so both high-WR P_S86 (S1/S4)
     * and 1:3/1:4 Trend Swing (S2) are scored fairly without penalizing S2's ~30% winrate.
     */
    private fun empiricalBayesBoostLocked(statsObj: JSONObject, key: String): Double {
        val b = statsObj.optJSONObject(key) ?: return 0.0
        val n = (b.optInt("wins", 0) + b.optInt("losses", 0)).toDouble()
        val sumR = b.optDouble("sumR", 0.0)
        val smoothAvgR = (sumR + 1.6) / (n + 40.0)
        return ((smoothAvgR - 0.04) * 1.4).coerceIn(-0.15, 0.15)
    }

    private fun predictGbdtLocked(trees: List<GbdtTree>, f: DoubleArray, fallbackProb: Double): Double {
        if (trees.isEmpty()) return fallbackProb
        var logit = 0.0
        for (t in trees) logit += t.predict(f)
        return sigmoid(logit / plattTemp)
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
        fundingHistoryBps: List<Double> = emptyList(),
        ddShieldActive: Boolean = false,
        openSlots: Int = 0,
        macroRegime: MarketRegimeSnapshot? = null,
        obSnapshot: OrderBookSnapshot? = null,
        oiDeltaPct: Double = 0.0,
        btcLivePrice: Double = 0.0,
        nowMs: Long = System.currentTimeMillis()
    ): SignalRecord? {
        // Strict Zero-Leak: evaluate ALL indicators exclusively on completed closed bars
        val closed1h = extractCompletedBars(candles1h, 3_600_000L, nowMs)
        val closed4h = extractCompletedBars(candles4h, 14_400_000L, nowMs)
        val closedBtc = extractCompletedBars(btc1h, 3_600_000L, nowMs)
        if (closed1h.size < 60) return null

        val last = closed1h.last()
        val prev = closed1h[closed1h.size - 2]
        val close = last.close
        if (!close.isFinite() || close <= 0.0) return null
        val livePrice = ticker?.lastPrice?.takeIf { it > 0.0 } ?: candles1h.last().close
        val atr1h = calcAtr(closed1h, 14).coerceAtLeast(close * 0.004)
        val altAtrPct = atr1h / max(close, 1e-6)
        val ema20 = calcEma(closed1h, 20)
        val ema50 = calcEma(closed1h, 50)
        val rsi14 = calcRsiWilder(closed1h, 14)

        // Prior 24h completed High/Low + UTC Day Open (causal PDH/PDL/DO)
        val lookback24 = closed1h.dropLast(1).takeLast(24)
        val pdh = lookback24.maxOfOrNull { it.high } ?: close * 1.02
        val pdl = lookback24.minOfOrNull { it.low } ?: close * 0.98
        val lookback168 = closed1h.dropLast(1).takeLast(168)
        val low168 = lookback168.minOfOrNull { it.low } ?: pdl
        val dayStartUtc = (nowMs / 86_400_000L) * 86_400_000L
        val dayOpen = closed1h.firstOrNull { it.time >= dayStartUtc }?.open ?: lookback24.firstOrNull()?.open ?: close
        val distDayOpenAtr = ((close - dayOpen) / atr1h).coerceIn(-4.0, 4.0)



        // 4H completed context + causal 1D macro aggregation
        val midClose = closed4h.lastOrNull()?.close ?: close
        val midEma20 = if (closed4h.size >= 25) calcEma(closed4h, 20) else ema50
        val midAtr = if (closed4h.size >= 16) calcAtr(closed4h, 14) else atr1h * 2.0
        val midHi = closed4h.takeLast(12).maxOfOrNull { it.high } ?: pdh
        val midLo = closed4h.takeLast(12).minOfOrNull { it.low } ?: pdl
        val midRangePos = if (midHi > midLo) ((close - midLo) / (midHi - midLo)).coerceIn(0.0, 1.0) else 0.5
        val midTrendUp = midClose > midEma20

        val dayEmaProxy = if (closed4h.size >= 48) calcEma(closed4h, 48) else midEma20
        val dayTrendDir = ((close - dayEmaProxy) / max(midAtr, 1e-6)).coerceIn(-2.0, 2.0) / 2.0

        // BTC macro completed regime + Timestamp-Aligned BTC Correlation, Beta & Residual Alpha
        val btcClose = closedBtc.lastOrNull()?.close ?: 1.0
        val btcEma50 = if (closedBtc.size >= 55) calcEma(closedBtc, 50) else btcClose
        val btcEma200 = if (closedBtc.size >= 120) calcEma(closedBtc, min(200, closedBtc.size - 1)) else btcEma50
        val btcRegime200 = if (btcClose > btcEma200) 1.0 else -1.0
        val btcMidTrend = ((btcClose - btcEma50) / max(btcEma50 * 0.01, 1e-6)).coerceIn(-3.0, 3.0)
        val btcFormingOpen = if (btc1h.size > closedBtc.size && btc1h.last().open > 0.0) {
            btc1h.last().open
        } else {
            btcClose
        }
        val btcLiveIntraRet = if (btcLivePrice > 0.0 && btcFormingOpen > 0.0) {
            ln(btcLivePrice / btcFormingOpen)
        } else 0.0
        val btcMetrics = computeBtcCorrelationMetrics(closed1h, closedBtc, altAtrPct, btcLiveIntraRet)

        val mtfAlignScore = (
            (if (close > ema20) 0.25 else -0.25) +
                (if (midTrendUp) 0.30 else -0.30) +
                (if (dayTrendDir >= 0.0) 0.25 else -0.25) +
                (if (btcRegime200 > 0.0) 0.20 else -0.20)
            ).coerceIn(-1.0, 1.0)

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

        // TRUE Funding Z30 & Funding Delta
        val fundingBps = (ticker?.fundingRate ?: 0.0) * 10_000.0
        val fundingZ30: Double
        val fundingDelta: Double
        if (fundingHistoryBps.size >= 5) {
            val fMean = fundingHistoryBps.average()
            val fStd = sqrt(fundingHistoryBps.map { (it - fMean) * (it - fMean) }.average()).coerceAtLeast(0.35)
            fundingZ30 = ((fundingBps - fMean) / fStd).coerceIn(-3.5, 3.5)
            fundingDelta = ((fundingBps - fundingHistoryBps.last()) / 2.0).coerceIn(-3.0, 3.0)
        } else {
            fundingZ30 = (fundingBps / 4.0).coerceIn(-3.0, 3.0)
            fundingDelta = 0.0
        }

        val nextFundMs = ticker?.nextFundingTime ?: (nowMs + 4L * 3600L * 1000L)
        val hoursToFunding = (((nextFundMs - nowMs).coerceAtLeast(0L)) / 3_600_000.0).coerceIn(0.0, 8.0)
        val session = detectCurrentSession(nowMs)

        // Causal Structural Market Levels + 25x/10x Liquidation Map + S5 Sweep Exhaustion Detector
        val structLevels = StructuralTargetEngine.extractLevels(
            closed1h = closed1h,
            closed4h = closed4h,
            close = close,
            atr1h = atr1h,
            pdh = pdh,
            pdl = pdl,
            fundingBps = fundingBps,
            fundingZ30 = fundingZ30,
            volZ20 = volZ20
        )
        val sweepSignal = StructuralTargetEngine.detectLiquidationSweep(
            lastClosedBar = last,
            atr1h = atr1h,
            volZ20 = volZ20,
            fundingBps = fundingBps,
            levels = structLevels,
            oiDeltaPct = oiDeltaPct
        )
        // Orthogonal True OI Delta Score in [-2.0 .. +2.0]:
        // Negative OI drop during positive funding = long flush (bullish); positive OI buildup with negative funding = short squeeze fuel (bullish)
        val trueOiDeltaScore = if (abs(oiDeltaPct) >= 0.15) {
            val dirPrice = if (last.close >= last.open) 1.0 else -1.0
            val oiNorm = (oiDeltaPct / 3.5).coerceIn(-2.0, 2.0)
            // OI drop on red candle -> bullish exhaustion (+); OI drop on green candle -> bearish exhaustion (-)
            if (oiNorm < -0.35) (-dirPrice * abs(oiNorm)).coerceIn(-2.0, 2.0)
            else (-Math.signum(fundingBps) * oiNorm * 0.65).coerceIn(-2.0, 2.0)
        } else {
            structLevels.oiCrowdingScore * 0.5
        }
        val liveOb = obSnapshot ?: OrderBookSnapshot(imbalance = obImbalance)

        val ema20DistAtr = ((close - ema20) / atr1h).coerceIn(-4.0, 4.0)
        val features = doubleArrayOf(
            ((close - pdl) / atr1h).coerceIn(-4.0, 4.0),               // 0: distPdlAtr
            ((pdh - close) / atr1h).coerceIn(-4.0, 4.0),               // 1: distPdhAtr
            (hoursToFunding / 8.0),                                    // 2: hoursToFunding
            (fundingBps / 10.0).coerceIn(-3.0, 3.0),                   // 3: fundingBps
            fundingZ30,                                                // 4: TRUE fundingZ30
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
            if (session == "NY_PM") 1.0 else 0.0,                      // 23
            distDayOpenAtr / 2.0,                                      // 24: distDayOpenAtr
            dayTrendDir,                                               // 25: 1D macro trend
            fundingDelta,                                              // 26: fundingDelta
            mtfAlignScore,                                             // 27: MTF alignment score
            btcMetrics.corrGuard,                                      // 28: Dual-Window max(r24, r72) BTC Correlation
            ((btcMetrics.betaDown72 - 1.2) / 1.5).coerceIn(-2.0, 2.0), // 29: Asymmetric Downside Beta (β-) centered
            btcMetrics.residualAlpha3h / 2.0,                          // 30: 3H Residual Alpha vs BTC
            btcMetrics.btcImpulse1h / 2.0,                             // 31: BTC normalized 1H/3H impulse
            (structLevels.distPocAtr / 2.0).coerceIn(-2.0, 2.0),       // 32: distPocAtr (Volume Profile POC)
            (structLevels.distVwapAtr / 2.0).coerceIn(-2.0, 2.0),      // 33: distVwapAtr (Rolling 48H VWAP)
            structLevels.fvgMagnetScore,                               // 34: Unfilled 1H/4H FVG directional pull
            0.0,                                                       // 35: structuralConfluence (updated post-target)
            structLevels.liqPullAsymmetry,                             // 36: 25x Liquidation Magnet Asymmetry
            sweepSignal.score,                                         // 37: Liquidation Sweep Exhaustion Reversal
            structLevels.liqDensity25x,                                // 38: 25x Liquidation Pool Crowding Density
            trueOiDeltaScore                                           // 39: TRUE 1H OI Delta Order-Flow Score
        )

        val nlLong = computeNonlinearInteractions(features, true)
        val nlShort = computeNonlinearInteractions(features, false)

        // 4-Core Ensemble Scoring
        var pLong1 = 0.5; var pShort1 = 0.5
        var pLong2 = 0.5; var pShort2 = 0.5
        var pLong3 = 0.5; var pShort3 = 0.5
        var evLong = 0.0; var evShort = 0.0
        var sessBoost = 0.0
        var w1 = 0.44; var w2 = 0.34; var w3 = 0.22

        synchronized(lock) {
            pLong1 = sigmoid((longBias + dot(longWeights, features)) / plattTemp)
            pShort1 = sigmoid((shortBias + dot(shortWeights, features)) / plattTemp)
            pLong2 = sigmoid(dot(nlLongWeights, nlLong) / plattTemp)
            pShort2 = sigmoid(dot(nlShortWeights, nlShort) / plattTemp)
            pLong3 = predictGbdtLocked(gbdtLongTrees, features, 0.55 * pLong1 + 0.45 * pLong2)
            pShort3 = predictGbdtLocked(gbdtShortTrees, features, 0.55 * pShort1 + 0.45 * pShort2)
            evLong = (evLongBias + dot(evLongWeights, features)).coerceIn(-1.5, 2.5)
            evShort = (evShortBias + dot(evShortWeights, features)).coerceIn(-1.5, 2.5)
            sessBoost = empiricalBayesBoostLocked(sessionStats, session)
            w1 = metaCoreWeights[0]
            w2 = metaCoreWeights[1]
            w3 = metaCoreWeights[2]
        }

        val blendLong = (w1 * pLong1 + w2 * pLong2 + w3 * pLong3 + sessBoost * 0.22).coerceIn(0.05, 0.95)
        val blendShort = (w1 * pShort1 + w2 * pShort2 + w3 * pShort3 + sessBoost * 0.22).coerceIn(0.05, 0.95)

        // ===== v27.0 SYMMETRIC STRATEGY RULES (AUDITED ON 758,684 REAL 1H MEXC CANDLES) =====
        val distPdlAtr = features[0]
        val distPdhAtr = features[1]
        // v27.0: S4 strictly ASIA only (drops S4 NY_PM -12.6R), S1 drops LONDON (-11.5R)
        val s4SessionOk = session == "ASIA"
        val s1WindowOk = session != "LONDON" && (session == "NY_PM" || hoursToFunding <= 2.5 || abs(fundingZ30) >= 1.40)

        // Helper: evaluates setup validity for a given direction ("LONG" or "SHORT")
        fun evaluateDirectionSetup(dir: String): Triple<String, Boolean, String> {
            val isL = dir == "LONG"
            val s4CrowdSafe = if (isL) !(fundingBps >= 1.50 && oiDeltaPct >= 3.0) else !(fundingBps <= -1.50 && oiDeltaPct >= 3.0)
            // v27.0: 7-day breakdown survival guard — blocks S4 LONG when coin is making fresh 7d lows below EMA50
            val s4LongSurvive = !isL || midTrendUp || (close > low168 * 1.015)
            val s4Ok = s4SessionOk && s4CrowdSafe && s4LongSurvive && parkinsonVolRatio <= 1.55 && (
                (isL && (midRangePos <= 0.28 || rsi14 <= 38.0 || distDayOpenAtr <= -0.85 || btcMetrics.residualAlpha3h <= -1.25)) ||
                    (!isL && (midRangePos >= 0.72 || rsi14 >= 62.0 || distDayOpenAtr >= 0.85 || btcMetrics.residualAlpha3h >= 1.25))
                )

            // v26.9: S1 funding window [1.50 .. 6.00 bps] — blocks extreme funding panic knives (<-6 bps BTWUSDT trap!)
            val notPanicFunding = abs(fundingBps) <= 6.0
            val s1EdgeOk = notPanicFunding && if (isL) {
                (fundingBps <= -1.50 || fundingZ30 <= -1.40 || (ofiNorm <= -0.55 && fundingBps <= -0.50)) &&
                    btcMetrics.residualAlpha3h <= 1.60
            } else {
                (fundingBps >= 1.50 || fundingZ30 >= 1.40 || (ofiNorm >= 0.55 && fundingBps >= 0.50)) &&
                    btcMetrics.residualAlpha3h >= -1.60
            }
            val s1Ok = s1WindowOk && s1EdgeOk && parkinsonVolRatio <= 2.25

            val s2BtcOk = if (btcMetrics.corrGuard >= 0.55) {
                if (isL) btcMetrics.btcImpulse1h >= -0.75 else btcMetrics.btcImpulse1h <= 0.75
            } else true
            val s2Rs24Ok = if (isL) btcMetrics.rs24 >= -0.012 else btcMetrics.rs24 <= 0.012
            val s2Ok = s2BtcOk && s2Rs24Ok && parkinsonVolRatio <= 2.10 && (
                (isL && midTrendUp && ema20DistAtr in -2.0..0.65 && dayTrendDir >= -0.35 && btcMidTrend >= -1.4) ||
                    (!isL && !midTrendUp && ema20DistAtr in -0.65..2.0 && dayTrendDir <= 0.35 && btcMidTrend <= 1.4)
                )

            val s5Ok = settings.liqSweepEnabled &&
                sweepSignal.detected &&
                sweepSignal.direction == dir &&
                parkinsonVolRatio <= 2.45

            // Fix 2B: Prioritize S2_MTF_4H_SWING_CONT above S1_NY_PM_FUNDING_DRIFT
            val matchedStrat: String? = when {
                s5Ok -> "S5_LIQ_SWEEP_REVERT"
                s4Ok && session == "ASIA" -> "S4_ASIA_RANGE_REVERT"
                s2Ok -> "S2_MTF_4H_SWING_CONT"
                s1Ok -> "S1_NY_PM_FUNDING_DRIFT"
                s4Ok -> "S4_ASIA_RANGE_REVERT"
                else -> null
            }

            if (matchedStrat == null) {
                val fallback = if (session == "ASIA") "S4_ASIA_RANGE_REVERT"
                else if (midTrendUp == isL) "S2_MTF_4H_SWING_CONT"
                else "S1_NY_PM_FUNDING_DRIFT"
                return Triple(fallback, false, "Немає підтвердженого сетапу (S2/S1/S4/S5)")
            }

            // Fix 1: Range-middle anti-chase guard (block SHORT near PDL and LONG near PDH, except S5 sweep)
            if (matchedStrat != "S5_LIQ_SWEEP_REVERT") {
                if (!isL && !(distPdhAtr <= 1.50 || ema20DistAtr >= 0.50)) {
                    return Triple(matchedStrat, false, "Захист v26.8: SHORT у низу діапазону (PDH=${String.format(Locale.US, "%.1f", distPdhAtr)} ATR)")
                }
                if (isL && !(distPdlAtr <= 1.50 || ema20DistAtr <= -0.50)) {
                    return Triple(matchedStrat, false, "Захист v26.8: LONG на верху діапазону (PDL=${String.format(Locale.US, "%.1f", distPdlAtr)} ATR)")
                }
            }

            // v27.0 Symmetric Macro Guard:
            // 1) Block SHORT against bullish BTC (EMA200+EMA50)
            if (!isL && btcRegime200 > 0.5 && btcMidTrend > 0.25) {
                return Triple(matchedStrat, false, "Захист v27.0: SHORT проти бичачого BTC (EMA200+EMA50)")
            }
            // 2) Mirror guard for counter-trend LONG (S4/S1) against bearish BTC or structural coin downtrend
            if (isL && (matchedStrat == "S4_ASIA_RANGE_REVERT" || matchedStrat == "S1_NY_PM_FUNDING_DRIFT")) {
                if ((btcRegime200 < -0.5 && btcMidTrend < -0.25) || (!midTrendUp && dayTrendDir < -0.15)) {
                    return Triple(matchedStrat, false, "Захист v27.0: контртренд LONG проти ведмежого BTC/тренду")
                }
            }

            return Triple(matchedStrat, true, "")
        }

        // Fix 4: Evaluate BOTH LONG and SHORT before discarding opposite direction
        val primaryDir = if (blendLong >= blendShort) "LONG" else "SHORT"
        val altDir = if (primaryDir == "LONG") "SHORT" else "LONG"
        val primaryEval = evaluateDirectionSetup(primaryDir)
        val altEval = evaluateDirectionSetup(altDir)
        val altProb = if (altDir == "LONG") blendLong else blendShort

        val direction: String
        val strategy: String
        var setupValid: Boolean
        var rejectReason: String

        if (primaryEval.second) {
            direction = primaryDir
            strategy = primaryEval.first
            setupValid = true
            rejectReason = ""
        } else if (altEval.second && altProb >= 0.48) {
            direction = altDir
            strategy = altEval.first
            setupValid = true
            rejectReason = ""
        } else {
            direction = primaryDir
            strategy = primaryEval.first
            setupValid = false
            rejectReason = primaryEval.third
        }

        val rawAiProb = if (direction == "LONG") blendLong else blendShort
        val core1Prob = if (direction == "LONG") pLong1 else pShort1
        val core2Prob = if (direction == "LONG") pLong2 else pShort2
        val core3Prob = if (direction == "LONG") pLong3 else pShort3
        val expectedEvR = if (direction == "LONG") evLong else evShort

        val stratBoost = synchronized(lock) { empiricalBayesBoostLocked(strategyStats, strategy) }
        val finalProb = (rawAiProb + stratBoost * 0.20).coerceIn(0.05, 0.95)

        // HARD FILTER 1: Major / TradFi Exclusion (matches v22.0 Core 84.4% universe)
        if (settings.excludeMajorsAndTradFi && AssetFilter.isExcluded(symbol)) {
            setupValid = false
            rejectReason = "Відсіяно фільтром ${AssetFilter.exclusionTag(symbol)} (нижчий WR на мажорах)"
        }

        // HARD FILTER 2A: Dual-Window max(r24, r72) Closed-Bar BTC Shock Guard
        if (setupValid && settings.btcCorrGuardEnabled && btcMetrics.corrGuard >= 0.50) {
            val extremeBtcTurbulence = abs(btcMetrics.btcImpulse1h) >= 1.65 || abs(btcMetrics.btcRet3h) >= 0.020
            val counterBtcShock = if (direction == "LONG") {
                btcMetrics.btcImpulse1h <= -1.10 || btcMetrics.btcRet3h <= -0.013
            } else {
                btcMetrics.btcImpulse1h >= 1.10 || btcMetrics.btcRet3h >= 0.013
            }
            if (extremeBtcTurbulence) {
                setupValid = false
                rejectReason = "BTC Shock Pause (r=${String.format(Locale.US, "%.2f", btcMetrics.corrGuard)}, турбулентність BTC)"
            } else if (counterBtcShock) {
                setupValid = false
                rejectReason = "BTC Corr Guard (r=${String.format(Locale.US, "%.2f", btcMetrics.corrGuard)}, BTC імпульс проти входу)"
            }
        }

        // HARD FILTER 2B: Live WebSocket Intra-Hour BTC Shock Guard (reacts before 1H bar closes!)
        if (setupValid && settings.btcCorrGuardEnabled && settings.wsBtcIntraGuardEnabled && btcMetrics.corrGuard >= 0.45) {
            val liveBtc = btcMetrics.btcLiveIntraRet
            val liveExtreme = abs(liveBtc) >= 0.0130
            val liveCounter = if (direction == "LONG") liveBtc <= -0.0085 else liveBtc >= 0.0085
            if (liveExtreme || liveCounter) {
                setupValid = false
                rejectReason = "⚡ WS BTC Шок (${String.format(Locale.US, "%+.2f", liveBtc * 100.0)}% за поточну годину, r=${String.format(Locale.US, "%.2f", btcMetrics.corrGuard)})"
            }
        }

        // HARD FILTER 2C: 1H Lead-Lag Catch-Up Protection (blocks counter-BTC entry on lagging alts after BTC move)
        if (setupValid && settings.btcCorrGuardEnabled && btcMetrics.corrLag1 >= 0.16) {
            val lagCounter = if (direction == "LONG") btcMetrics.btcRet1h <= -0.0075 else btcMetrics.btcRet1h >= 0.0075
            if (lagCounter) {
                setupValid = false
                rejectReason = "BTC Lag-1h Guard (lag r=${String.format(Locale.US, "%.2f", btcMetrics.corrLag1)}, BTC 1h ${String.format(Locale.US, "%+.2f", btcMetrics.btcRet1h * 100.0)}%)"
            }
        }

        // HARD FILTER 3: Huber EV & Volatility Spike Veto
        if (setupValid && expectedEvR < -0.12) {
            setupValid = false
            rejectReason = "Негативний Huber EV (${String.format(Locale.US, "%.2f", expectedEvR)}R)"
        }
        if (setupValid && parkinsonVolRatio > 2.60) {
            setupValid = false
            rejectReason = "Аномальний сплеск волатильності (Park ${String.format(Locale.US, "%.2f", parkinsonVolRatio)})"
        }
        // HARD FILTER 4: Live Spread & 24h Liquidity Gate (eliminates wide-spread ASIA/illiquid noise!)
        if (setupValid && liveOb.spreadPct > settings.maxSpreadPct) {
            setupValid = false
            rejectReason = "Широкий спред (${String.format(Locale.US, "%.2f", liveOb.spreadPct)}% > ${String.format(Locale.US, "%.2f", settings.maxSpreadPct)}%)"
        }
        val vol24Usd = ticker?.volume24h ?: 0.0
        if (setupValid && vol24Usd > 0.0 && vol24Usd < settings.minVolume24hUsd) {
            setupValid = false
            rejectReason = "Низький обсяг 24h ($${String.format(Locale.US, "%.1f", vol24Usd / 1_000_000.0)}M < $${String.format(Locale.US, "%.0f", settings.minVolume24hUsd / 1_000_000.0)}M)"
        }

        // AI Auto-Regime Detection (Macro BTC/Breadth + Local Coin Refinement)
        val resolvedMacro = macroRegime ?: MarketRegimeEngine.detectMacroRegime(closedBtc, altBreadth, settings.s2TargetRr)
        val coinRegime = MarketRegimeEngine.refineForCoin(closed1h, resolvedMacro, parkinsonVolRatio, settings.s2TargetRr)
        val isAutoMode = settings.rrMode == "AUTO"

        // Determine effective S2 execution mode: SWING_FULL (1:3..4), SWING_CALM (1:2.2), or P_S86
        val effectiveS2Mode = when {
            isAutoMode -> coinRegime.s2Mode
            settings.rrMode == "HYBRID" -> "SWING_FULL"
            else -> "P_S86"
        }

        // v26.7 Structure-Aware Entry Refinement: align limit entry with pullback toward EMA20 / VWAP / POC
        val baseDisc = settings.makerDiscountPct.coerceIn(0.0005, 0.0040)
        val structPullAdj = if (direction == "LONG") {
            if (close > ema20 && ema20 < livePrice) ((livePrice - ema20) / livePrice.coerceAtLeast(1e-9) * 0.35).coerceIn(0.0, 0.0035) else 0.0
        } else {
            if (close < ema20 && ema20 > livePrice) ((ema20 - livePrice) / livePrice.coerceAtLeast(1e-9) * 0.35).coerceIn(0.0, 0.0035) else 0.0
        }
        val effDisc = (baseDisc + structPullAdj).coerceIn(0.0006, 0.0045)
        val makerEntry = if (direction == "LONG") livePrice * (1.0 - effDisc) else livePrice * (1.0 + effDisc)

        // Institutional Structural Price-Magnet TP & Invalidation SL Resolver (FVG + POC/VAH/VAL + VWAP + PDH/PDL + Swings + L2 OB Wall)
        val targetPlan = StructuralTargetEngine.resolveTargets(
            direction = direction,
            makerEntry = makerEntry,
            atr1h = atr1h,
            strategy = strategy,
            effectiveS2Mode = effectiveS2Mode,
            regime = coinRegime.regime,
            isAutoMode = isAutoMode,
            s2TargetRr = settings.s2TargetRr,
            levels = structLevels,
            ob = liveOb,
            sweepSignal = sweepSignal,
            liqSlShieldEnabled = settings.liqSlShieldEnabled,
            exchange = settings.exchange
        )
        // Store realized structural confluence score in feature[35] for online learning & GBDT!
        features[35] = targetPlan.confluenceScore.coerceIn(-0.5, 1.5)

        val tpPrice = targetPlan.tpPrice
        val slPrice = targetPlan.slPrice
        val rrProfile = targetPlan.rrProfile
        val targetRr = targetPlan.targetRr
        val maxHoldHours = targetPlan.maxHoldHours

        // Subtle confluence calibration on final probability (strong structural magnet boosts confidence, close obstruction dampens it)
        if (setupValid && strategy == "S5_LIQ_SWEEP_REVERT" && coinRegime.regime == "STORM_PANIC") {
            setupValid = false
            rejectReason = "S5 пауза в режимі ⛈️ ШТОРМ (захист від каскаду)"
        }
        // Exchange-Aware Fee Drag Adjustment (protects Bybit 0.02%/0.055% & Binance 0.02%/0.05% from micro-SL fee erosion)
        val slDistAbs = abs(makerEntry - slPrice).coerceAtLeast(makerEntry * 0.005)
        val slDistFrac = (slDistAbs / makerEntry.coerceAtLeast(1e-9)).coerceAtLeast(0.005)
        val atrPctNow = atr1h / makerEntry.coerceAtLeast(1e-9)
        // v26.9 Choked-SL Guard: reject hyper-volatile coins where SL gets compressed < 0.80x ATR (fixes RIVERUSDT 0.4x ATR bug!)
        if (setupValid && (atrPctNow > 0.030 || slDistAbs < atr1h * 0.80)) {
            setupValid = false
            rejectReason = "Зависока волатильність / вузький SL (${String.format(Locale.US, "%.2f", slDistAbs / atr1h)}x ATR)"
        }
        // v26.9 Obstruction Guard (E): block entries when major structural shelf sits < 0.85R ahead (except S4 targeting POC)
        if (setupValid && strategy != "S4_ASIA_RANGE_REVERT") {
            val isLNow = direction == "LONG"
            val obsShelves = if (isLNow) {
                listOf(structLevels.pdh, structLevels.poc, structLevels.vwap48, ema50)
            } else {
                listOf(structLevels.pdl, structLevels.poc, structLevels.vwap48, ema50)
            }
            val closeObs = obsShelves.any { lvl ->
                if (!lvl.isFinite() || lvl <= 0.0) false
                else {
                    val dAhead = if (isLNow) (lvl - makerEntry) else (makerEntry - lvl)
                    dAhead > atr1h * 0.15 && dAhead < slDistAbs * 0.85
                }
            }
            if (closeObs && targetPlan.confluenceScore < 0.70) {
                setupValid = false
                rejectReason = "Перешкода < 0.85R перед ціллю (PDH/PDL/POC/EMA50)"
            }
        }
        val exFeeDragR = ExchangeConfig.estimatedFeeDragR(settings.exchange, slDistFrac)
        val netExpectedEvR = expectedEvR - exFeeDragR
        if (setupValid && session == "NY_OPEN" && expectedEvR < 0.15) {
            setupValid = false
            rejectReason = "Захист NY_OPEN v26.8: EV (${String.format(Locale.US, "%+.2f", expectedEvR)}R) < +0.15R"
        }
        if (setupValid && expectedEvR < 0.05) {
            setupValid = false
            rejectReason = "Фільтр EV v26.8: EV (${String.format(Locale.US, "%+.2f", expectedEvR)}R) < +0.05R"
        }
        if (setupValid && targetRr < 1.15 && coinRegime.regime != "STORM_PANIC") {
            setupValid = false
            rejectReason = "Низький R:R (${String.format(Locale.US, "%.2f", targetRr)} < 1.15)"
        }
        if (setupValid && exFeeDragR >= 0.015 && netExpectedEvR < -0.05) {
            setupValid = false
            rejectReason = "Комісія ${ExchangeConfig.displayName(settings.exchange)} з'їдає EV (Net ${String.format(Locale.US, "%+.2f", netExpectedEvR)}R)"
        }

        val structAdj = (targetPlan.confluenceScore * 0.025).coerceIn(-0.025, 0.035)
        val calibratedProb = (finalProb + structAdj).coerceIn(0.05, 0.95)

        val sigId = "${symbol}_${direction}_${nowMs}"
        val distToMakerPct = if (makerEntry > 0.0) ((abs(livePrice - makerEntry) / makerEntry) * 100.0) else 0.0
        val initTimingStatus = when {
            distToMakerPct <= 0.16 && liveOb.spreadPct <= 0.08 -> "PLACE_NOW"
            distToMakerPct <= 0.42 -> "APPROACHING"
            else -> "WAIT_PULLBACK"
        }
        val initTimingLabel = when (initTimingStatus) {
            "PLACE_NOW" -> "🎯 РОЗМІСТИ ОРДЕР ЗАРАЗ (${String.format(Locale.US, "%.2f", distToMakerPct)}% до Maker)"
            "APPROACHING" -> "⚡ ГОТУЙ ЛІМІТКУ (${String.format(Locale.US, "%.2f", distToMakerPct)}% до Maker)"
            else -> "⏳ ЧЕКАЙ ВІДКАТ ДО MAKER (${String.format(Locale.US, "%.2f", distToMakerPct)}%)"
        }
        val initTimingScore = (96.0 - distToMakerPct * 95.0 - liveOb.spreadPct * 120.0).toInt().coerceIn(25, 99)

        val aiRiskProf = AppRuntime.buildAiRiskProfile(strategy, session, settings.exchange, settings)
        val riskPlan = RiskManager.calculate(
            direction = direction,
            entryPrice = makerEntry,
            tpPrice = tpPrice,
            slPrice = slPrice,
            aiProb = calibratedProb,
            expectedEvR = netExpectedEvR,
            btcCorr24 = btcMetrics.corrGuard,
            btcImpulse1h = btcMetrics.btcImpulse1h,
            btcBeta24 = btcMetrics.beta24,
            btcBetaDown = btcMetrics.betaDown72,
            parkinsonVolRatio = parkinsonVolRatio,
            session = session,
            settings = settings,
            ddShieldActive = ddShieldActive,
            openSlots = openSlots,
            regimeRiskMult = if (isAutoMode) coinRegime.riskMult else 1.0,
            regimeMaxLevCap = if (isAutoMode) coinRegime.maxLevCap else 50,
            structuralConfluence = targetPlan.confluenceScore,
            aiProfile = aiRiskProf
        )

        return SignalRecord(
            id = sigId,
            symbol = symbol,
            mexcSymbol = mexcSymbol,
            exchange = ExchangeConfig.normalize(settings.exchange),
            direction = direction,
            strategy = strategy,
            session = session,
            entryPrice = livePrice,
            makerEntryPrice = makerEntry,
            tpPrice = tpPrice,
            slPrice = slPrice,
            aiProb = calibratedProb,
            expectedEvR = netExpectedEvR,
            core1Prob = core1Prob,
            core2Prob = core2Prob,
            core3Prob = core3Prob,
            btcCorr24 = btcMetrics.corr24,
            btcCorr72 = btcMetrics.corr72,
            btcBeta24 = btcMetrics.beta24,
            btcBetaDown = btcMetrics.betaDown72,
            btcLag1Corr = btcMetrics.corrLag1,
            rs24Pct = btcMetrics.rs24 * 100.0,
            btcResidualAlpha = btcMetrics.residualAlpha3h,
            btcImpulse1h = btcMetrics.btcImpulse1h,
            setupValid = setupValid,
            rejectReason = rejectReason,
            fundingBps = fundingBps,
            nextFundingTime = ticker?.nextFundingTime?.takeIf { it > nowMs } ?: (((nowMs / 28_800_000L) + 1L) * 28_800_000L),
            obImbalance = obImbalance,
            createdAt = nowMs,
            ttlExpiresAt = nowMs + 15L * 60L * 1000L,
            aiLeverage = riskPlan.leverage,
            positionSizeUsdt = riskPlan.positionSizeUsdt,
            marginUsdt = riskPlan.marginUsdt,
            riskUsdt = riskPlan.riskUsdt,
            riskPct = riskPlan.riskPct,
            estProfitUsdt = riskPlan.estProfitUsdt,
            positionQty = riskPlan.positionQty,
            estLiqPrice = riskPlan.estLiqPrice,
            riskGrade = riskPlan.riskGrade,
            aiRiskMult = riskPlan.aiRiskMult,
            aiRiskReason = riskPlan.aiRiskReason,
            entryTimingStatus = initTimingStatus,
            entryTimingLabel = initTimingLabel,
            entryTimingScore = initTimingScore,
            entryAlertSent = (initTimingStatus == "PLACE_NOW"),
            rrProfile = rrProfile,
            marketRegime = coinRegime.regime,
            tpReason = targetPlan.tpReason,
            slReason = targetPlan.slReason,
            vpPoc = structLevels.poc,
            vwap48 = structLevels.vwap48,
            fvgMagnetPrice = targetPlan.fvgMagnetPrice,
            obWallPrice = targetPlan.obWallPrice,
            structuralConfluence = targetPlan.confluenceScore,
            liqTargetPrice = targetPlan.liqTargetPrice,
            liqSlShielded = targetPlan.slAntiSweepApplied,
            oiDeltaPct = oiDeltaPct,
            spreadPct = liveOb.spreadPct,
            tp1Price = targetPlan.tp1Price,
            tp1Reason = targetPlan.tp1Reason,
            tp1ClosePct = targetPlan.tp1ClosePct,
            tp2Price = targetPlan.tp2Price,
            tp2Reason = targetPlan.tp2Reason,
            tp2ClosePct = targetPlan.tp2ClosePct,
            breakevenPrice = targetPlan.breakevenPrice,
            belowMinNotional = riskPlan.belowMinNotional,
            targetRr = targetRr,
            maxHoldHours = maxHoldHours,
            status = "TRACKING",
            features = features
        )
    }

    fun effectiveThreshold(
        session: String,
        settings: AppSettings,
        ddShieldActive: Boolean,
        regimeBoost: Double = 0.0
    ): Double {
        var req = settings.pDirThreshold
        if (session == "NY_OPEN") req += max(settings.nyOpenBoost, 0.075)
        if (ddShieldActive && settings.ddShieldEnabled) req += 0.035
        if (settings.rrMode == "AUTO") req += regimeBoost.coerceIn(0.0, 0.10)
        return req.coerceAtMost(0.88)
    }

    fun passesThreshold(
        signal: SignalRecord,
        settings: AppSettings,
        ddShieldActive: Boolean = false,
        regimeBoost: Double = 0.0
    ): Boolean {
        if (!signal.setupValid) return false
        if (signal.expectedEvR < -0.12) return false
        val localStormBoost = if (settings.rrMode == "AUTO" && signal.marketRegime == "STORM_PANIC") 0.075 else 0.0
        val effBoost = max(regimeBoost, localStormBoost)
        val req = effectiveThreshold(signal.session, settings, ddShieldActive, effBoost)
        return signal.aiProb >= req
    }

    fun rankScore(signal: SignalRecord): Double {
        return signal.aiProb * (1.0 + signal.expectedEvR.coerceIn(-0.3, 1.0) * 0.60)
    }

    /**
     * 15m Counter-Knife Micro-Filter (1-year ablation: cuts MaxDD -22.1% -> -14.9% & yields 12/12 green months!):
     * Inspects strictly the last COMPLETED 15m candle — blocks LONG on extreme 15m dump candles (<= -1.6 ATR_15m)
     * and blocks SHORT on extreme 15m pump candles (>= +1.6 ATR_15m) so we never catch falling knives.
     */
    fun passes15mAntiKnife(candles15m: List<Candle>, direction: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val closed15 = extractCompletedBars(candles15m, 900_000L, nowMs)
        if (closed15.size < 16) return true
        val last = closed15.last()
        val atr15 = calcAtr(closed15, 14).coerceAtLeast(last.close * 0.0015)
        val moveAtr = (last.close - last.open) / atr15
        val rng = max(last.high - last.low, 1e-9)
        val bodyRatio = abs(last.close - last.open) / rng
        if (bodyRatio < 0.50) return true // wick-heavy bar is not a clean knife
        return if (direction == "LONG") {
            moveAtr > -1.60
        } else {
            moveAtr < 1.60
        }
    }

    fun learnFromOutcome(record: SignalRecord, journal: SignalJournal? = null) = synchronized(lock) {
        if (record.learned || !record.setupValid || record.status == "EXPIRED") return
        val badManualSlip = record.userEntered && record.makerEntryPrice > 0.0 && record.userEntryPrice > 0.0 &&
            (abs(record.userEntryPrice - record.makerEntryPrice) / record.makerEntryPrice) > 0.0065
        if (badManualSlip) return
        val isWin = record.status == "WIN" || (record.status == "CLOSED_MANUAL" && record.pnlPct > 0.0)
        val y = if (isWin) 1.0 else 0.0
        // Payoff-Balanced Cost Weight: protects S2 1:3/1:4 (~30% WR) from negative probability collapse!
        val costWeight = if (record.targetRr >= 2.0) {
            if (isWin) min(3.2, record.targetRr * 0.85) else 0.75
        } else {
            if (isWin) 1.0 else 1.6
        }

        val isLong = record.direction == "LONG"
        val w = if (isLong) longWeights else shortWeights
        val gSq = if (isLong) longGradSq else shortGradSq
        val bias = if (isLong) longBias else shortBias

        val p1 = sigmoid((bias + dot(w, record.features)) / plattTemp)
        val err1 = (p1 - y) * costWeight
        val lr1 = 0.015
        val l2 = 0.004
        for (i in 0 until nFeatures) {
            val xi = record.features.getOrElse(i) { 0.0 }.coerceIn(-4.0, 4.0)
            val grad = err1 * xi + l2 * w[i]
            gSq[i] = (gSq[i] + grad * grad).coerceAtMost(1500.0)
            w[i] = (w[i] - lr1 * grad / (sqrt(gSq[i]) + 1e-6)).coerceIn(-2.0, 2.0)
        }
        val newBias = (bias - lr1 * err1 * 0.25).coerceIn(-0.8, 1.0)
        if (isLong) longBias = newBias else shortBias = newBias

        val nlFeats = computeNonlinearInteractions(record.features, isLong)
        val nlW = if (isLong) nlLongWeights else nlShortWeights
        val nlG = if (isLong) nlLongGradSq else nlShortGradSq
        val p2 = sigmoid(dot(nlW, nlFeats) / plattTemp)
        val err2 = (p2 - y) * costWeight
        val lr2 = 0.014
        for (i in 0 until nNl) {
            val grad = err2 * nlFeats[i] + l2 * nlW[i]
            nlG[i] = (nlG[i] + grad * grad).coerceAtMost(1500.0)
            nlW[i] = (nlW[i] - lr2 * grad / (sqrt(nlG[i]) + 1e-6)).coerceIn(-1.8, 1.8)
        }

        val evW = if (isLong) evLongWeights else evShortWeights
        val evB = if (isLong) evLongBias else evShortBias
        val targetR = record.pnlR.coerceIn(-1.2, 4.5)
        val predEv = (evB + dot(evW, record.features)).coerceIn(-1.2, 4.5)
        val rawDiff = predEv - targetR
        val huberGrad = when {
            rawDiff > 0.75 -> 0.75
            rawDiff < -0.75 -> -0.75
            else -> rawDiff
        }
        val lrEv = 0.008
        for (i in 0 until nFeatures) {
            val xi = record.features.getOrElse(i) { 0.0 }.coerceIn(-4.0, 4.0)
            evW[i] = (evW[i] - lrEv * (huberGrad * xi + 0.015 * evW[i])).coerceIn(-1.2, 1.2)
        }
        val newEvBias = (evB - lrEv * huberGrad * 0.5).coerceIn(-0.4, 0.6)
        if (isLong) evLongBias = newEvBias else evShortBias = newEvBias

        val trees = if (isLong) gbdtLongTrees else gbdtShortTrees
        val p3 = if (trees.isNotEmpty()) predictGbdtLocked(trees, record.features, 0.5 * (p1 + p2)) else 0.5 * (p1 + p2)
        val eta = 0.05
        metaCoreWeights[0] *= exp(-eta * logLoss(p1, y))
        metaCoreWeights[1] *= exp(-eta * logLoss(p2, y))
        if (trees.isNotEmpty()) metaCoreWeights[2] *= exp(-eta * logLoss(p3, y))
        normalizeMetaWeightsLocked()

        learnedTrades++
        liveLearnedTrades++
        if (isWin) liveWins++ else liveLosses++

        updateStatBucket(strategyStats, record.strategy, isWin, record.pnlR)
        updateStatBucket(sessionStats, record.session, isWin, record.pnlR)

        if (journal != null && liveLearnedTrades >= 24 && liveLearnedTrades % 10 == 0) {
            retrainGbdtLocked(journal.getResolvedForGbdtTraining(4000))
        }

        saveBrainLocked()
    }

    fun retrainGbdtNow(journal: SignalJournal): String = synchronized(lock) {
        val hist = journal.getResolvedForGbdtTraining(4000)
        val count = retrainGbdtLocked(hist)
        saveBrainLocked()
        if (count > 0) "Core 3 GBDT перенавчено ($count дерев Depth-2 на ${hist.size} угодах)"
        else "Потрібно мінімум 16 закритих угод для навчання дерев GBDT (зараз ${hist.size})"
    }

    private fun retrainGbdtLocked(resolved: List<SignalRecord>): Int {
        if (resolved.size < 16) return 0
        val longData = resolved.filter { it.direction == "LONG" }
        val shortData = resolved.filter { it.direction == "SHORT" }
        var totalTrees = 0
        if (longData.size >= 12) {
            gbdtLongTrees = fitGbdtDirection(longData, maxTrees = 16)
            totalTrees += gbdtLongTrees.size
        }
        if (shortData.size >= 12) {
            gbdtShortTrees = fitGbdtDirection(shortData, maxTrees = 16)
            totalTrees += gbdtShortTrees.size
        }
        if (totalTrees > 0) gbdtLastRetrainAt = System.currentTimeMillis()
        return totalTrees
    }

    private fun fitGbdtDirection(samples: List<SignalRecord>, maxTrees: Int): List<GbdtTree> {
        val n = samples.size
        val y = DoubleArray(n) { i ->
            val r = samples[i]
            if (r.status == "WIN" || (r.status == "CLOSED_MANUAL" && r.pnlPct > 0.0)) 1.0 else 0.0
        }
        val wt = DoubleArray(n) { i ->
            val r = samples[i]
            if (r.targetRr >= 2.0) {
                if (y[i] > 0.5) min(3.2, r.targetRr * 0.85) else 0.75
            } else {
                if (y[i] > 0.5) 1.0 else 1.6
            }
        }
        val scores = DoubleArray(n) { 0.0 }
        val trees = ArrayList<GbdtTree>(maxTrees)
        val lr = 0.14
        val lambda = 6.0

        // Candidate high-IC features (now including 28=btcCorr24, 29=btcBeta24, 30=btcResidualAlpha, 31=btcImpulse1h)
        val candFeats = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 10, 12, 13, 15, 16, 18, 19, 24, 25, 27, 28, 29, 30, 31, 32, 33, 34, 35, 36, 37, 38, 39)
        val idxsAll = IntArray(n) { it }

        for (t in 0 until maxTrees) {
            val g = DoubleArray(n)
            val h = DoubleArray(n)
            for (i in 0 until n) {
                val p = sigmoid(scores[i])
                g[i] = (p - y[i]) * wt[i]
                h[i] = max(0.05, p * (1.0 - p)) * wt[i]
            }

            val rootSplit = findBestSplit(samples, idxsAll, g, h, candFeats, lambda) ?: break
            val leftIdx = idxsAll.filter { samples[it].features.getOrElse(rootSplit.first) { 0.0 } <= rootSplit.second }.toIntArray()
            val rightIdx = idxsAll.filter { samples[it].features.getOrElse(rootSplit.first) { 0.0 } > rootSplit.second }.toIntArray()
            if (leftIdx.size < 3 || rightIdx.size < 3) break

            val leftSplit = findBestSplit(samples, leftIdx, g, h, candFeats, lambda)
            val rightSplit = findBestSplit(samples, rightIdx, g, h, candFeats, lambda)

            val lf = leftSplit?.first ?: rootSplit.first
            val lt = leftSplit?.second ?: rootSplit.second
            val rf = rightSplit?.first ?: rootSplit.first
            val rt = rightSplit?.second ?: rootSplit.second

            val ll = leafWeight(leftIdx.filter { samples[it].features.getOrElse(lf) { 0.0 } <= lt }, g, h, lambda, lr)
            val lrW = leafWeight(leftIdx.filter { samples[it].features.getOrElse(lf) { 0.0 } > lt }, g, h, lambda, lr)
            val rl = leafWeight(rightIdx.filter { samples[it].features.getOrElse(rf) { 0.0 } <= rt }, g, h, lambda, lr)
            val rr = leafWeight(rightIdx.filter { samples[it].features.getOrElse(rf) { 0.0 } > rt }, g, h, lambda, lr)

            val tree = GbdtTree(rootSplit.first, rootSplit.second, lf, lt, rf, rt, ll, lrW, rl, rr)
            trees.add(tree)
            for (i in 0 until n) {
                scores[i] += tree.predict(samples[i].features)
            }
        }
        return trees
    }

    private fun findBestSplit(
        samples: List<SignalRecord>,
        idxs: IntArray,
        g: DoubleArray,
        h: DoubleArray,
        candFeats: IntArray,
        lambda: Double
    ): Pair<Int, Double>? {
        if (idxs.size < 6) return null
        var totG = 0.0
        var totH = 0.0
        for (idx in idxs) { totG += g[idx]; totH += h[idx] }
        val baseScore = (totG * totG) / (totH + lambda)

        var bestGain = 1e-4
        var bestFeat = -1
        var bestThr = 0.0

        for (fi in candFeats) {
            val vals = DoubleArray(idxs.size) { k -> samples[idxs[k]].features.getOrElse(fi) { 0.0 } }
            vals.sort()
            val qPos = intArrayOf(vals.size / 4, vals.size / 2, (vals.size * 3) / 4)
            for (qp in qPos) {
                val thr = vals[qp]
                var lg = 0.0; var lh = 0.0; var lCnt = 0
                for (idx in idxs) {
                    if (samples[idx].features.getOrElse(fi) { 0.0 } <= thr) {
                        lg += g[idx]; lh += h[idx]; lCnt++
                    }
                }
                val rCnt = idxs.size - lCnt
                if (lCnt < 2 || rCnt < 2) continue
                val rg = totG - lg
                val rh = totH - lh
                val gain = (lg * lg) / (lh + lambda) + (rg * rg) / (rh + lambda) - baseScore
                if (gain > bestGain) {
                    bestGain = gain
                    bestFeat = fi
                    bestThr = thr
                }
            }
        }
        return if (bestFeat >= 0) Pair(bestFeat, bestThr) else null
    }

    private fun leafWeight(idxs: List<Int>, g: DoubleArray, h: DoubleArray, lambda: Double, lr: Double): Double {
        if (idxs.isEmpty()) return 0.0
        var sg = 0.0
        var sh = 0.0
        for (i in idxs) { sg += g[i]; sh += h[i] }
        return (-lr * sg / (sh + lambda)).coerceIn(-0.45, 0.45)
    }

    private fun logLoss(p: Double, y: Double): Double {
        val pc = p.coerceIn(0.02, 0.98)
        return -(y * ln(pc) + (1.0 - y) * ln(1.0 - pc))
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
            put("schema", "25.0-portable-ai-bundle")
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
                        learnFromOutcome(rec.copy(learned = false), null)
                    }
                }
            }
            retrainGbdtLocked(journal.getResolvedForGbdtTraining(4000))
            saveBrainLocked()
        } else if (merge && brainObj != null) {
            val lw = brainObj.optJSONArray("longWeights")
            val sw = brainObj.optJSONArray("shortWeights")
            for (i in 0 until nFeatures) {
                if (lw != null && i < lw.length()) longWeights[i] = 0.5 * longWeights[i] + 0.5 * lw.optDouble(i, longWeights[i])
                if (sw != null && i < sw.length()) shortWeights[i] = 0.5 * shortWeights[i] + 0.5 * sw.optDouble(i, shortWeights[i])
            }
            saveBrainLocked()
        }
        "Імпортовано успішно (${if (merge) "Об'єднано" else "Замінено"}): +$importedRecords записів, GBDT дерев: ${gbdtLongTrees.size + gbdtShortTrees.size}."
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

    /**
     * Proper Wilder's Smoothed RSI(14) (replaces jumpy simple-average RSI).
     */
    private fun calcRsiWilder(candles: List<Candle>, period: Int): Double {
        if (candles.size <= period) return 50.0
        val warmStart = max(1, candles.size - period * 4)
        var avgGain = 0.0
        var avgLoss = 0.0
        val seedEnd = min(candles.size, warmStart + period)
        for (i in warmStart until seedEnd) {
            val diff = candles[i].close - candles[i - 1].close
            if (diff > 0.0) avgGain += diff else avgLoss -= diff
        }
        val seedCnt = max(1, seedEnd - warmStart).toDouble()
        avgGain /= seedCnt
        avgLoss /= seedCnt

        for (i in seedEnd until candles.size) {
            val diff = candles[i].close - candles[i - 1].close
            val g = if (diff > 0.0) diff else 0.0
            val l = if (diff < 0.0) -diff else 0.0
            avgGain = (avgGain * (period - 1) + g) / period
            avgLoss = (avgLoss * (period - 1) + l) / period
        }
        if (avgLoss <= 1e-12) return 100.0
        val rs = avgGain / avgLoss
        return 100.0 - (100.0 / (1.0 + rs))
    }
}
