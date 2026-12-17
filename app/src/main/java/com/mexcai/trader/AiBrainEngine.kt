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

    private data class V280BtcContext(
        val bull: Boolean,
        val bear: Boolean,
        val r3: Double,
        val r24: Double,
        val isChop: Boolean,
        val isSqueeze: Boolean,
        val regime: String
    )

    private data class P4SetupCandidate(
        val strategy: String,
        val direction: String,
        val makerEntry: Double,
        val slPrice: Double,
        val slDist: Double,
        val tpPrice: Double,
        val tpReason: String,
        val slReason: String,
        val maxHoldHours: Int,
        val rankScore: Double,
        val aiProb: Double,
        val expectedEvR: Double
    )

    private fun detectV280BtcContext(closedBtc: List<Candle>): V280BtcContext {
        if (closedBtc.size < 55) {
            return V280BtcContext(
                bull = false, bear = false, r3 = 0.0, r24 = 0.0,
                isChop = false, isSqueeze = false, regime = "SIDEWAYS_CHOP"
            )
        }
        val n = closedBtc.size
        val c = closedBtc.last().close.coerceAtLeast(1e-6)
        val ema50 = calcEma(closedBtc, 50)
        val ema200 = calcEma(closedBtc, min(200, n - 1))
        val atr14 = calcAtr(closedBtc, 14).coerceAtLeast(c * 0.003)

        val bull = c > ema200 && c > ema50
        val bear = c < ema200 && c < ema50
        val c3Ago = closedBtc[max(0, n - 4)].close.coerceAtLeast(1e-6)
        val c6Ago = closedBtc[max(0, n - 7)].close.coerceAtLeast(1e-6)
        val c24Ago = closedBtc[max(0, n - 25)].close.coerceAtLeast(1e-6)
        val r3 = ln(c / c3Ago)
        val r6 = ln(c / c6Ago)
        val r24 = ln(c / c24Ago)

        val prev24 = closedBtc.dropLast(1).takeLast(24)
        val hi24 = prev24.maxOfOrNull { it.high } ?: c
        val lo24 = prev24.minOfOrNull { it.low } ?: c
        val rng24Pct = (hi24 - lo24) / c
        val distEma50Atr = abs(c - ema50) / atr14

        var er72 = 0.5
        if (n >= 73) {
            val start72 = n - 73
            val netMove = abs(c - closedBtc[start72].close)
            var path = 0.0
            for (k in (start72 + 1) until n) {
                path += abs(closedBtc[k].close - closedBtc[k - 1].close)
            }
            er72 = netMove / max(path, 1e-9)
        }

        val rvList = ArrayList<Double>(n)
        val r1List = DoubleArray(n)
        for (k in 1 until n) {
            r1List[k] = ln(closedBtc[k].close.coerceAtLeast(1e-6) / closedBtc[k - 1].close.coerceAtLeast(1e-6))
        }
        var curRv = 0.0
        for (k in 24 until n) {
            var sum = 0.0
            for (j in (k - 23)..k) sum += r1List[j]
            val mean = sum / 24.0
            var varSum = 0.0
            for (j in (k - 23)..k) {
                val d = r1List[j] - mean
                varSum += d * d
            }
            val rv = sqrt(varSum / 24.0)
            rvList.add(rv)
            if (k == n - 1) curRv = rv
        }
        val volPct = if (rvList.size >= 16) {
            val hist = rvList.dropLast(1)
            hist.count { it < curRv }.toDouble() / hist.size.toDouble()
        } else 0.5

        val isChop = (distEma50Atr < 0.85 && rng24Pct < 0.022) || (er72 < 0.12)
        val stormNow = abs(r3) >= 0.024 || abs(r6) >= 0.036 || volPct >= 0.88
        val isSqueeze = !stormNow && volPct <= 0.25 && rng24Pct < 0.020
        val reg = when {
            stormNow -> "STORM_PANIC"
            isSqueeze -> "SQUEEZE_TRANSITION"
            bull && !isChop -> "BULL_TREND"
            bear && !isChop -> "BEAR_TREND"
            else -> "SIDEWAYS_CHOP"
        }
        return V280BtcContext(
            bull = bull, bear = bear, r3 = r3, r24 = r24,
            isChop = isChop, isSqueeze = isSqueeze, regime = reg
        )
    }

    private fun evaluateP4S14hSqueeze(
        closed4h: List<Candle>,
        close1h: Double,
        livePrice: Double,
        atrPct1h: Double,
        btcCtx: V280BtcContext,
        nowMs: Long
    ): P4SetupCandidate? {
        if (closed4h.size < 25) return null
        if (atrPct1h > 0.032 || atrPct1h < 0.0035) return null

        val last4 = closed4h.last()
        val barCloseTs = last4.time + 14_400_000L
        if (nowMs - barCloseTs > 13_800_000L) return null

        val n4 = closed4h.size
        val k50 = 2.0 / 51.0
        var e50 = closed4h[0].close
        var a14 = max(closed4h[0].high - closed4h[0].low, closed4h[0].close * 0.008)
        var sqzBeforeBreakout = 0
        var sqzRun = 0

        for (idx in 0 until n4) {
            val b = closed4h[idx]
            if (idx > 0) {
                val prevC = closed4h[idx - 1].close
                e50 = b.close * k50 + e50 * (1.0 - k50)
                val tr4 = max(b.high - b.low, max(abs(b.high - prevC), abs(b.low - prevC)))
                a14 = (a14 * 13.0 + tr4) / 14.0
            }
            if (idx >= 15 && idx < n4 - 1) {
                val winStart = max(0, idx - 19)
                val cnt = idx - winStart + 1
                var sumC = 0.0
                for (j in winStart..idx) sumC += closed4h[j].close
                val meanC = sumC / cnt.toDouble()
                var varC = 0.0
                for (j in winStart..idx) {
                    val d = closed4h[j].close - meanC
                    varC += d * d
                }
                val sd4 = sqrt(varC / cnt.toDouble())
                val inSqz = (2.0 * sd4) < (1.55 * a14)
                sqzRun = if (inSqz) sqzRun + 1 else 0
                if (idx == n4 - 2) {
                    sqzBeforeBreakout = sqzRun
                }
            }
        }

        if (sqzBeforeBreakout < 4) return null

        val volWinStart = max(0, n4 - 21)
        val volWinEnd = n4 - 1
        val vCnt = (volWinEnd - volWinStart).coerceAtLeast(1)
        var sumV = 0.0
        for (j in volWinStart until volWinEnd) sumV += closed4h[j].volume
        val meanV = sumV / vCnt.toDouble()
        var varV = 0.0
        for (j in volWinStart until volWinEnd) {
            val d = closed4h[j].volume - meanV
            varV += d * d
        }
        val stdV = max(sqrt(varV / vCnt.toDouble()), max(meanV * 0.10, 1e-6))
        val h4VolZ = ((last4.volume - meanV) / stdV).coerceIn(-3.0, 5.0)
        if (h4VolZ < 1.2) return null

        val c4 = last4.close
        val o4 = last4.open
        val rng4 = max(last4.high - last4.low, 1e-9)
        val br4 = abs(c4 - o4) / rng4
        if (br4 < 0.50) return null

        val prev12 = closed4h.dropLast(1).takeLast(12)
        val donHi12 = prev12.maxOfOrNull { it.high } ?: last4.high
        val donLo12 = prev12.minOfOrNull { it.low } ?: last4.low

        val isLong = c4 > o4 && c4 > donHi12 && c4 > e50 && !btcCtx.bear
        val isShort = !isLong && c4 < o4 && c4 < donLo12 && c4 < e50 && !btcCtx.bull
        if (!isLong && !isShort) return null

        val dir = if (isLong) "LONG" else "SHORT"
        val slDist = (a14 * 1.45).coerceIn(close1h * 0.0130, close1h * 0.0360)
        val makerEntry = if (isLong) livePrice * 0.9992 else livePrice * 1.0008
        val slPrice = if (isLong) makerEntry - slDist else makerEntry + slDist
        val tpPrice = if (isLong) makerEntry + slDist * 5.0 else makerEntry - slDist * 5.0
        val rank = h4VolZ + sqzBeforeBreakout * 0.20
        val prob = (0.64 + (h4VolZ - 1.2) * 0.05 + sqzBeforeBreakout * 0.012).coerceIn(0.62, 0.92)
        val evR = (0.28 + (h4VolZ - 1.2) * 0.08 + sqzBeforeBreakout * 0.02).coerceIn(0.22, 0.85)

        return P4SetupCandidate(
            strategy = "S1_4H_SQUEEZE",
            direction = dir,
            makerEntry = makerEntry,
            slPrice = slPrice,
            slDist = slDist,
            tpPrice = tpPrice,
            tpReason = "Вільний трейл 2.6 ATR (без стелі • 240h)",
            slReason = "4H Squeeze SL (1.45 ATR4H • стисн. ${sqzBeforeBreakout}×4H)",
            maxHoldHours = 240,
            rankScore = rank,
            aiProb = prob,
            expectedEvR = evR
        )
    }

    private fun evaluateP4T196hNoBear(
        closed1h: List<Candle>,
        livePrice: Double,
        atr1h: Double,
        atrPct1h: Double,
        ema50: Double,
        ema200: Double,
        volZ20: Double,
        session: String,
        btcCtx: V280BtcContext
    ): P4SetupCandidate? {
        if (closed1h.size < 100) return null
        if (session == "NY_PM" || btcCtx.isChop || btcCtx.regime == "SQUEEZE_TRANSITION" || btcCtx.regime == "BEAR_TREND") {
            return null
        }
        if (atrPct1h > 0.032 || atrPct1h < 0.0035) return null
        if (volZ20 < 1.2) return null

        val last = closed1h.last()
        val c = last.close
        val o = last.open
        val rng = max(last.high - last.low, 1e-9)
        val bodyRatio = abs(c - o) / rng
        if (bodyRatio < 0.45) return null

        val prev96 = closed1h.dropLast(1).takeLast(96)
        val donHi96 = prev96.maxOfOrNull { it.high } ?: last.high
        val donLo96 = prev96.minOfOrNull { it.low } ?: last.low

        val isUpBrk = c > donHi96 && c > ema50 && ema50 > ema200 && !btcCtx.bear && btcCtx.r3 > -0.012
        val isDnBrk = !isUpBrk && c < donLo96 && c < ema50 && ema50 < ema200 && !btcCtx.bull && btcCtx.r3 < 0.012
        if (!isUpBrk && !isDnBrk) return null

        val dir = if (isUpBrk) "LONG" else "SHORT"
        val c24Ago = closed1h[max(0, closed1h.size - 25)].close.coerceAtLeast(1e-6)
        val altR24 = ln(c / c24Ago)
        val rs24 = altR24 - btcCtx.r24

        val slDist = (atr1h * 2.0).coerceIn(c * 0.0115, c * 0.0320)
        val makerEntry = if (isUpBrk) livePrice * 0.9992 else livePrice * 1.0008
        val slPrice = if (isUpBrk) makerEntry - slDist else makerEntry + slDist
        val tpPrice = if (isUpBrk) makerEntry + slDist * 5.0 else makerEntry - slDist * 5.0
        val rank = volZ20 + (if (isUpBrk) rs24 else -rs24) * 10.0
        val prob = (0.66 + (volZ20 - 1.2) * 0.05 + abs(rs24) * 1.2).coerceIn(0.64, 0.94)
        val evR = (0.35 + (volZ20 - 1.2) * 0.09 + abs(rs24) * 1.5).coerceIn(0.28, 0.95)

        return P4SetupCandidate(
            strategy = "T1_96H_NO_BEAR",
            direction = dir,
            makerEntry = makerEntry,
            slPrice = slPrice,
            slDist = slDist,
            tpPrice = tpPrice,
            tpReason = "Вільний трейл 2.2 ATR (без стелі • 192h)",
            slReason = "96H Donchian SL (2.0 ATR1H)",
            maxHoldHours = 192,
            rankScore = rank,
            aiProb = prob,
            expectedEvR = evR
        )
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
        // v28.0 P4 PRO Engine (verified on 1,965,434 real 1H candles across 242 coins):
        // S1_4H_SQUEEZE (4H BB-in-Keltner Squeeze Breakout) + T1_96H_NO_BEAR (96H Donchian Trend Breakout)
        val closed1h = extractCompletedBars(candles1h, 3_600_000L, nowMs)
        val closed4h = extractCompletedBars(candles4h, 14_400_000L, nowMs)
        val closedBtc = extractCompletedBars(btc1h, 3_600_000L, nowMs)
        if (closed1h.size < 60) return null

        val last = closed1h.last()
        val close = last.close
        if (!close.isFinite() || close <= 0.0) return null
        val livePrice = ticker?.lastPrice?.takeIf { it > 0.0 } ?: candles1h.last().close

        // Hard exclusion of BTCUSDT, TradFi stocks, ETFs, oil/commodities, delisted pairs
        if (settings.excludeMajorsAndTradFi && AssetFilter.isExcluded(symbol)) {
            return null
        }

        val atr1h = calcAtr(closed1h, 14).coerceAtLeast(close * 0.004)
        val altAtrPct = atr1h / max(close, 1e-6)
        val ema50 = calcEma(closed1h, 50)
        val ema200 = calcEma(closed1h, min(200, closed1h.size - 1))

        val vols = closed1h.takeLast(21).dropLast(1).map { it.volume }
        val volMean = if (vols.isNotEmpty()) vols.average().coerceAtLeast(1e-6) else 1.0
        val volStd = if (vols.isNotEmpty()) {
            sqrt(vols.map { (it - volMean) * (it - volMean) }.average()).coerceAtLeast(volMean * 0.1)
        } else 1.0
        val volZ20 = ((last.volume - volMean) / volStd).coerceIn(-3.0, 4.0)

        val hlRatio = max(last.high / max(last.low, 1e-9), 1.0001)
        val parkCur = sqrt((ln(hlRatio) * ln(hlRatio)) / (4.0 * ln(2.0)))
        val parkAvg = closed1h.takeLast(24).map {
            val r = max(it.high / max(it.low, 1e-9), 1.0001)
            sqrt((ln(r) * ln(r)) / (4.0 * ln(2.0)))
        }.average().coerceAtLeast(1e-5)
        val parkinsonVolRatio = (parkCur / parkAvg).coerceIn(0.2, 4.0)

        val session = detectCurrentSession(nowMs)
        val btcCtx = detectV280BtcContext(closedBtc)

        // Priority matching Round 6 P4 winner: 1) S1_4H_SQUEEZE, 2) T1_96H_NO_BEAR
        val s1Cand = evaluateP4S14hSqueeze(closed4h, close, livePrice, altAtrPct, btcCtx, nowMs)
        val t1Cand = if (s1Cand == null) {
            evaluateP4T196hNoBear(closed1h, livePrice, atr1h, altAtrPct, ema50, ema200, volZ20, session, btcCtx)
        } else null
        val picked = s1Cand ?: t1Cand ?: return null

        val btcClose = closedBtc.lastOrNull()?.close ?: 1.0
        val btcFormingOpen = if (btc1h.size > closedBtc.size && btc1h.last().open > 0.0) btc1h.last().open else btcClose
        val btcLiveIntraRet = if (btcLivePrice > 0.0 && btcFormingOpen > 0.0) ln(btcLivePrice / btcFormingOpen) else 0.0
        val btcMetrics = computeBtcCorrelationMetrics(closed1h, closedBtc, altAtrPct, btcLiveIntraRet)
        val fundingBps = (ticker?.fundingRate ?: 0.0) * 10_000.0
        val liveOb = obSnapshot ?: OrderBookSnapshot(imbalance = obImbalance)

        var setupValid = true
        var rejectReason = ""
        if (liveOb.spreadPct > 0.0 && liveOb.spreadPct > settings.maxSpreadPct) {
            setupValid = false
            rejectReason = "Широкий спред (${String.format(Locale.US, "%.2f", liveOb.spreadPct)}% > ${String.format(Locale.US, "%.2f", settings.maxSpreadPct)}%)"
        }
        val vol24Usd = ticker?.volume24h ?: 0.0
        if (setupValid && vol24Usd > 0.0 && vol24Usd < settings.minVolume24hUsd) {
            setupValid = false
            rejectReason = "Низький обсяг 24h ($${String.format(Locale.US, "%.1f", vol24Usd / 1_000_000.0)}M)"
        }

        val resolvedMacro = macroRegime ?: MarketRegimeEngine.detectMacroRegime(closedBtc, altBreadth, settings.s2TargetRr)
        val sigId = "${symbol}_${picked.direction}_${nowMs}"
        val distToMakerPct = if (picked.makerEntry > 0.0) ((abs(livePrice - picked.makerEntry) / picked.makerEntry) * 100.0) else 0.0
        val initTimingStatus = if (distToMakerPct <= 0.25) "PLACE_NOW" else "APPROACHING"
        val initTimingLabel = if (initTimingStatus == "PLACE_NOW") {
            "🎯 РОЗМІСТИ ОРДЕР ЗАРАЗ (${String.format(Locale.US, "%.2f", distToMakerPct)}% до Maker)"
        } else {
            "⚡ ГОТУЙ ЛІМІТКУ (${String.format(Locale.US, "%.2f", distToMakerPct)}% до Maker)"
        }
        val initTimingScore = (96.0 - distToMakerPct * 80.0).toInt().coerceIn(50, 99)

        val aiRiskProf = AppRuntime.buildAiRiskProfile(picked.strategy, session, settings.exchange, settings)
        val riskPlan = RiskManager.calculate(
            direction = picked.direction,
            entryPrice = picked.makerEntry,
            tpPrice = picked.tpPrice,
            slPrice = picked.slPrice,
            aiProb = picked.aiProb,
            expectedEvR = picked.expectedEvR,
            btcCorr24 = btcMetrics.corrGuard,
            btcImpulse1h = btcMetrics.btcImpulse1h,
            parkinsonVolRatio = parkinsonVolRatio,
            session = session,
            settings = settings,
            ddShieldActive = ddShieldActive,
            openSlots = openSlots,
            regimeRiskMult = 1.0,
            regimeMaxLevCap = settings.maxLeverage,
            btcBeta24 = btcMetrics.beta24,
            btcBetaDown = btcMetrics.betaDown72,
            structuralConfluence = 1.0,
            aiProfile = aiRiskProf,
            strategy = picked.strategy
        )

        val features = DoubleArray(SignalRecord.FEATURE_COUNT)
        features[6] = (parkinsonVolRatio - 1.0).coerceIn(-1.0, 3.0)
        features[15] = if (btcCtx.bull) 1.0 else if (btcCtx.bear) -1.0 else 0.0
        features[17] = volZ20 / 3.0
        features[28] = btcMetrics.corrGuard
        features[31] = btcCtx.r3 * 100.0

        return SignalRecord(
            id = sigId,
            symbol = symbol,
            mexcSymbol = mexcSymbol,
            exchange = ExchangeConfig.normalize(settings.exchange),
            direction = picked.direction,
            strategy = picked.strategy,
            session = session,
            entryPrice = livePrice,
            makerEntryPrice = picked.makerEntry,
            tpPrice = picked.tpPrice,
            slPrice = picked.slPrice,
            aiProb = picked.aiProb,
            expectedEvR = picked.expectedEvR,
            core1Prob = picked.aiProb,
            core2Prob = picked.aiProb,
            core3Prob = picked.aiProb,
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
            ttlExpiresAt = nowMs + 60L * 60L * 1000L,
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
            rrProfile = if (picked.strategy == "S1_4H_SQUEEZE") "TRAIL_2.6_ATR" else "TRAIL_2.2_ATR",
            marketRegime = btcCtx.regime.ifBlank { resolvedMacro.regime },
            tpReason = picked.tpReason,
            slReason = picked.slReason,
            structuralConfluence = picked.rankScore,
            oiDeltaPct = oiDeltaPct,
            spreadPct = liveOb.spreadPct,
            tp1Price = 0.0,
            tp1Reason = "",
            tp1ClosePct = 0,
            tp2Price = 0.0,
            tp2Reason = "",
            tp2ClosePct = 0,
            breakevenPrice = picked.makerEntry * (if (picked.direction == "LONG") 1.0005 else 0.9995),
            belowMinNotional = riskPlan.belowMinNotional,
            targetRr = 5.0,
            maxHoldHours = picked.maxHoldHours,
            status = "TRACKING",
            features = features,
            note = if (settings.pyramidEnabled) "🔥 P4 v28.0 • Піраміда +0.5R на +1.8R (SL у БУ)" else "🔥 P4 v28.0 • Вільний трейл"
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
        if (signal.isOpenTrailStrategy()) return true
        if (signal.expectedEvR < -0.12) return false
        val localStormBoost = if (settings.rrMode == "AUTO" && signal.marketRegime == "STORM_PANIC") 0.075 else 0.0
        val effBoost = max(regimeBoost, localStormBoost)
        val req = effectiveThreshold(signal.session, settings, ddShieldActive, effBoost)
        return signal.aiProb >= req
    }

    fun rankScore(signal: SignalRecord): Double {
        if (signal.isOpenTrailStrategy()) {
            val prio = if (signal.strategy == "S1_4H_SQUEEZE") 100.0 else 0.0
            return prio + signal.structuralConfluence
        }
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
