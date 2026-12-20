package com.mexcai.trader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class BtcCorrelationMetrics(
    val corr24: Double,
    val corr72: Double,
    val beta24: Double,
    val betaDown: Double,
    val lag1h: Double,
    val rs24Pct: Double,
    val btcImpulse1h: Double
)


data class M3MarketState(
    val state: String = "SIDEWAYS", // BULL, BEAR, SIDEWAYS
    val er72: Double = 0.0,
    val btcAboveEma50: Boolean = false,
    val btcAboveEma200: Boolean = false,
    val labelUk: String = "⚖️ БОКОВИК (S1 ×1.00 • Q2 пауза)"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("state", state)
        put("er72", er72)
        put("btcAboveEma50", btcAboveEma50)
        put("btcAboveEma200", btcAboveEma200)
        put("labelUk", labelUk)
    }
}

data class SpotBarbellStatus(
    val btcDailyBull: Boolean = false,
    val btcPrice: Double = 0.0,
    val btcEma50_1d: Double = 0.0,
    val distPct: Double = 0.0,
    val volRsTop3: String = "",
    val labelUk: String = "📊 Спот-штанга: очікування 1D даних BTC..."
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("btcDailyBull", btcDailyBull)
        put("btcPrice", btcPrice)
        put("btcEma50_1d", btcEma50_1d)
        put("distPct", distPct)
        put("volRsTop3", volRsTop3)
        put("labelUk", labelUk)
    }
}

class AiBrainEngine(@Suppress("UNUSED_PARAMETER") private val context: Context) {
    private val lock = Any()

    private data class BtcContext(
        val bull: Boolean,
        val bear: Boolean,
        val aboveEma50: Boolean,
        val aboveEma200: Boolean,
        val r3: Double,
        val r24: Double,
        val er72: Double,
        val m3State: String,
        val regime: String
    )

    private data class EngineCandidate(
        val strategy: String,
        val direction: String,
        val entryPx: Double,
        val isMarket: Boolean,
        val slPrice: Double,
        val slDist: Double,
        val tpPrice: Double,
        val tpReason: String,
        val slReason: String,
        val maxHoldHours: Int,
        val rankScore: Double,
        val aiProb: Double,
        val expectedEvR: Double,
        val setupRiskMult: Double = 1.0,
        val setupRiskTag: String = ""
    )

    fun detectCurrentSession(timestampMs: Long = System.currentTimeMillis()): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        cal.timeInMillis = timestampMs
        val h = cal.get(Calendar.HOUR_OF_DAY)
        return when {
            h < 7 -> "ASIA"
            h < 13 -> "LONDON"
            h < 17 -> "NY_OPEN"
            else -> "NY_PM"
        }
    }

    private fun extractCompletedBars(candles: List<Candle>, barDurationMs: Long, nowMs: Long): List<Candle> {
        if (candles.size < 3) return candles
        val last = candles.last()
        return if (last.time + barDurationMs > nowMs - 5_000L) candles.dropLast(1) else candles
    }

    fun computeSpotBarbellStatus(
        btc1d: List<Candle>,
        liveBtcPrice: Double = 0.0,
        volRsLeaders: List<String> = emptyList(),
        nowMs: Long = System.currentTimeMillis()
    ): SpotBarbellStatus {
        val closed = extractCompletedBars(btc1d, 86_400_000L, nowMs)
        if (closed.size < 35) {
            return SpotBarbellStatus(labelUk = "📊 Спот-штанга: завантаження 1D свічок BTC...")
        }
        val ema50 = calcEma(closed, 50)
        val curPx = if (liveBtcPrice > 0.0) liveBtcPrice else closed.last().close
        val isBull = closed.last().close > ema50 && curPx > ema50
        val distPct = if (ema50 > 0.0) ((curPx - ema50) / ema50) * 100.0 else 0.0
        val top3Str = volRsLeaders.take(3).joinToString(" / ") { it.removeSuffix("USDT") }
        val lbl = if (isBull) {
            val altPart = if (top3Str.isNotBlank()) "40% BTC + 60% VolRS [$top3Str]" else "40% BTC + 60% VolRS-Top3"
            "🟢 БИЧИЙ РЕЖИМ (BTC +${String.format(Locale.US, "%.1f", distPct)}% > EMA50 1D) → Сейф у Спот: $altPart"
        } else {
            "🛡️ КОРЕКЦІЯ (BTC ${String.format(Locale.US, "%+.1f", distPct)}% до EMA50 1D) → Сейф у USDT Earn (100% захист)"
        }
        return SpotBarbellStatus(
            btcDailyBull = isBull,
            btcPrice = curPx,
            btcEma50_1d = ema50,
            distPct = distPct,
            volRsTop3 = top3Str,
            labelUk = lbl
        )
    }

    /**
     * Scores a coin's 30-day risk-adjusted momentum (Sharpe30 = ret30 / vol30) strictly on completed 1D bars.
     * Requires close > EMA50_1D and ret30 > 0. Returns null if coin does not qualify.
     */
    fun scoreVolRs1d(candles1d: List<Candle>, nowMs: Long = System.currentTimeMillis()): Double? {
        val closed = extractCompletedBars(candles1d, 86_400_000L, nowMs)
        if (closed.size < 35) return null
        val c = closed.last().close
        val ema50 = calcEma(closed, min(50, closed.size))
        if (!c.isFinite() || c <= 0.0 || c <= ema50) return null
        val c30 = closed[closed.size - 31].close
        if (c30 <= 0.0) return null
        val ret30 = (c / c30) - 1.0
        if (ret30 <= 0.0) return null
        val rets = DoubleArray(30)
        for (i in 0 until 30) {
            val p1 = closed[closed.size - 30 + i].close
            val p0 = closed[closed.size - 31 + i].close.coerceAtLeast(1e-9)
            rets[i] = (p1 / p0) - 1.0
        }
        val mean = rets.average()
        var varSum = 0.0
        for (x in rets) { val d = x - mean; varSum += d * d }
        val vol30 = sqrt(varSum / 30.0).coerceAtLeast(0.015)
        return ret30 / vol30
    }

    fun computeM3MarketState(btc1h: List<Candle>, nowMs: Long = System.currentTimeMillis()): M3MarketState {
        val closed = extractCompletedBars(btc1h, 3_600_000L, nowMs)
        val ctx = detectBtcContext(closed)
        val erStr = String.format(Locale.US, "%.2f", ctx.er72)
        val lbl = when {
            ctx.m3State == "BULL" -> "🟢 БИЧИЙ ТРЕНД (ER72=$erStr) → Q2 LONG ×1.25 • S1 пауза"
            ctx.m3State == "BEAR" -> "🔴 ВЕДМЕЖИЙ ТРЕНД (ER72=$erStr) → S1 SHORT ×1.25 • Q2 пауза"
            ctx.bull -> "⚖️ БОКОВИК вище EMA (ER72=$erStr) → S1 і Q2 пауза"
            else -> "⚖️ БОКОВИК (ER72=$erStr) → S1 SHORT ×1.00 • Q2 пауза"
        }
        return M3MarketState(
            state = ctx.m3State,
            er72 = ctx.er72,
            btcAboveEma50 = ctx.aboveEma50,
            btcAboveEma200 = ctx.aboveEma200,
            labelUk = lbl
        )
    }

    private fun detectBtcContext(closedBtc: List<Candle>): BtcContext {
        if (closedBtc.size < 73) {
            return BtcContext(
                bull = false, bear = false, aboveEma50 = false, aboveEma200 = false,
                r3 = 0.0, r24 = 0.0, er72 = 0.0, m3State = "SIDEWAYS", regime = "SIDEWAYS"
            )
        }
        val n = closedBtc.size
        val c = closedBtc.last().close.coerceAtLeast(1e-6)
        val ema50 = calcEma(closedBtc, 50)
        val ema200 = calcEma(closedBtc, min(200, n - 1))

        val above50 = c > ema50
        val above200 = c > ema200
        val bull = above200 && above50
        val bear = c < ema200 && c < ema50
        val r3 = ln(c / closedBtc[max(0, n - 4)].close.coerceAtLeast(1e-6))
        val r24 = ln(c / closedBtc[max(0, n - 25)].close.coerceAtLeast(1e-6))

        // Strictly causal 72-hour Kaufman Efficiency Ratio (M3 Regime Core)
        val start72 = n - 73
        val net72 = abs(c - closedBtc[start72].close)
        var path72 = 0.0
        for (k in (start72 + 1) until n) {
            path72 += abs(closedBtc[k].close - closedBtc[k - 1].close)
        }
        val er72 = (net72 / max(path72, 1e-9)).coerceIn(0.0, 1.0)

        val m3State = when {
            er72 >= 0.20 && bull -> "BULL"
            er72 >= 0.20 && bear -> "BEAR"
            else -> "SIDEWAYS"
        }
        return BtcContext(
            bull = bull, bear = bear, aboveEma50 = above50, aboveEma200 = above200,
            r3 = r3, r24 = r24, er72 = er72, m3State = m3State, regime = m3State
        )
    }

    /**
     * PRIMARY ENGINE (ON by default): S1_SHORT (G-Core, ×1.15 risk)
     * 4H BB-in-Keltner squeeze (>=4 bars) downward breakdown + VolZ >= 1.2 + !btcCtx.bull.
     * Market entry default (0.02% Taker, eliminates limit adverse selection) + Run-Up Guard.
     */
    private fun evaluateS1Short(
        closed4h: List<Candle>,
        close1h: Double,
        livePrice: Double,
        atrPct1h: Double,
        btcCtx: BtcContext,
        nowMs: Long,
        useMarketEntry: Boolean,
        onRawS1Breakdown: (() -> Unit)? = null
    ): EngineCandidate? {
        if (closed4h.size < 25) return null
        if (btcCtx.bull) return null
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
                if (idx == n4 - 2) sqzBeforeBreakout = sqzRun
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
        val donLo12 = prev12.minOfOrNull { it.low } ?: last4.low
        if (!(c4 < o4 && c4 < donLo12 && c4 < e50)) return null

        // Raw S1 breakdown confirmed -> notify 4h market breadth counter BEFORE Anti-Oversold filter!
        onRawS1Breakdown?.invoke()

        // Forensic Anti-Oversold 4H Guard (v28.8): block capitulation bottom shorts (RSI_4H < 30 or dist_EMA50_4H <= -10%)
        val rsi4h = calcRsiWilder(closed4h, 14)
        val distE50Pct = ((c4 / max(e50, 1e-9)) - 1.0) * 100.0
        if (rsi4h < 30.0 || distE50Pct <= -10.0) return null

        val slDist = (a14 * 1.45).coerceIn(close1h * 0.0130, close1h * 0.0360)
        // Run-Up Guard for market entry: skip if live price already dumped > 0.85 * slDist below 4H close or rallied above SL!
        if (useMarketEntry) {
            if (livePrice < c4 - slDist * 0.85) return null
            if (livePrice >= c4 + slDist) return null
        }

        val entryPx = if (useMarketEntry) livePrice else livePrice * 1.0008
        val slPrice = entryPx + slDist
        val tpPrice = max(entryPx * 0.05, entryPx - slDist * 4.5)
        // Variant #2 (B2): 4H lower-wick soft risk weighting (0 trades dropped!)
        val lowWick4 = ((min(o4, c4) - last4.low) / rng4).coerceIn(0.0, 1.0)
        val (b2Mult, b2Tag) = when {
            lowWick4 < 0.15 -> Pair(0.60, "Хвіст<15% ×0.60")
            lowWick4 < 0.30 -> Pair(1.20, "Хвіст15-30% ×1.20")
            else -> Pair(1.00, "")
        }

        val rank = 100.0 + h4VolZ + sqzBeforeBreakout * 0.20
        val prob = (0.65 + (h4VolZ - 1.2) * 0.05 + sqzBeforeBreakout * 0.012).coerceIn(0.62, 0.92)
        val evR = (0.25 + (h4VolZ - 1.2) * 0.06 + sqzBeforeBreakout * 0.015).coerceIn(0.18, 0.75)

        return EngineCandidate(
            strategy = "S1_SHORT",
            direction = "SHORT",
            entryPx = entryPx,
            isMarket = useMarketEntry,
            slPrice = slPrice,
            slDist = slDist,
            tpPrice = tpPrice,
            tpReason = "БЕЗ ФІКС. TP • Трейл 2.6 ATR + 2-крок Піраміда",
            slReason = "4H Squeeze SL (1.45 ATR4H • ${sqzBeforeBreakout}×4H)",
            maxHoldHours = 240,
            rankScore = rank,
            aiProb = prob,
            expectedEvR = evR,
            setupRiskMult = b2Mult,
            setupRiskTag = b2Tag
        )
    }

    /**
     * OPTIONAL BULL-MARKET ENGINE (OFF by default, cleanly ported from v28.1.41): Q2_LONG_BO (×0.85 risk)
     * 4H Donchian-42 (7-day) upward breakout on Dynamic Top-10 liquid crypto pairs (no survivorship bias!),
     * !btcCtx.bear, close > EMA50_4H, VolZ_4H >= 1.0, fresh 4H close (<= 90m), Run-Up Guard (<= 1.0 * slDist),
     * Market Entry (0.02% Taker), SL = 1.45 * ATR14_4H clamped [1.3%, 3.6%], Free Trail 2.6 ATR, NO pyramid.
     */
    private fun evaluateQ2LongBo(
        symbol: String,
        closed4h: List<Candle>,
        livePrice: Double,
        btcCtx: BtcContext,
        fundingBps: Double,
        dynamicTop10Ranks: Map<String, Int>,
        btcDailyBull: Boolean,
        regimeRouterEnabled: Boolean,
        nowMs: Long
    ): EngineCandidate? {
        val topRank = dynamicTop10Ranks[symbol] ?: return null
        if (btcCtx.bear || closed4h.size < 50) return null
        // M3 Regime Core Gate (v28.8): Q2_LONG_BO fires ONLY in confirmed BULL (ER72 >= 0.20, BTC > EMA50 & EMA200)
        if (regimeRouterEnabled && btcCtx.m3State != "BULL") return null
        // Forensic Guard #1: Block solo alt pumps when BTC 24h <= +0.5% (PF 0.53 / -0.283R in BOTH 2024-25 & 2026!)
        val btcRet24Pct = (kotlin.math.exp(btcCtx.r24) - 1.0) * 100.0
        if (btcRet24Pct <= 0.50) return null
        // Forensic Guard #2: Block overheated crowded longs (Funding > +0.8 bps -> PF 0.81 / -0.110R!)
        if (fundingBps.isFinite() && fundingBps > 0.80) return null

        val last4 = closed4h.last()
        val barCloseTs = last4.time + 14_400_000L
        // Freshness window: <= 1.5 hours (5,400,000 ms) after 4H bar close (MAX_AGE_H = 1.5)
        if (nowMs - barCloseTs > 5_400_000L || nowMs < barCloseTs - 5_000L) return null

        val n4 = closed4h.size
        val k50 = 2.0 / 51.0
        var e50 = closed4h[0].close
        var a14 = max(closed4h[0].high - closed4h[0].low, closed4h[0].close * 0.008)
        for (idx in 1 until n4) {
            val b = closed4h[idx]
            val prevC = closed4h[idx - 1].close
            e50 = b.close * k50 + e50 * (1.0 - k50)
            val tr4 = max(b.high - b.low, max(abs(b.high - prevC), abs(b.low - prevC)))
            a14 = (a14 * 13.0 + tr4) / 14.0
        }

        // 42-bar (7-day) Donchian High on strictly preceding 4H bars
        val donStart = max(0, n4 - 43)
        var hi42 = Double.NEGATIVE_INFINITY
        for (j in donStart until n4 - 1) {
            if (closed4h[j].high > hi42) hi42 = closed4h[j].high
        }

        // 20-bar 4H volume Z-score (turnover proxy = volume * close)
        val vStart = max(0, n4 - 21)
        val vCnt = (n4 - 1 - vStart).coerceAtLeast(1)
        var sumTv = 0.0
        for (j in vStart until n4 - 1) sumTv += closed4h[j].volume * closed4h[j].close
        val meanTv = sumTv / vCnt.toDouble()
        var varTv = 0.0
        for (j in vStart until n4 - 1) {
            val d = closed4h[j].volume * closed4h[j].close - meanTv
            varTv += d * d
        }
        val stdTv = max(sqrt(varTv / vCnt.toDouble()), 1e-9)
        val curTv = last4.volume * last4.close
        val vz4 = ((curTv - meanTv) / stdTv).coerceIn(-3.0, 6.0)

        val c4 = last4.close
        if (!(c4 > hi42 && c4 > e50 && vz4 >= 1.0)) return null
        // Forensic Guard #3: Block parabolic overextension >= +12% above EMA50_4H (median FULL_SL was 12.1%!)
        val distE50Pct = ((c4 / max(e50, 1e-9)) - 1.0) * 100.0
        if (distE50Pct >= 12.0) return null

        val distFrac = (1.45 * a14 / max(c4, 1e-9)).coerceIn(0.013, 0.036)
        val slDist = c4 * distFrac
        val refStop = c4 * (1.0 - distFrac) * 0.9992
        // Run-Up & Below-Stop Guards (RUN_UP_DIST_MULT = 1.0)
        if (livePrice > c4 + slDist) return null
        if (livePrice <= refStop) return null

        val slPrice = max(livePrice * 0.05, livePrice * (1.0 - distFrac) * 0.9992)
        val tpPrice = livePrice + slDist * 4.5

        // Variant #2 (Q5 Smart Rank): prioritize clean upper wick (<0.25) + high-beta Top-6..10 + momentum dist
        val rng4Q2 = max(last4.high - last4.low, 1e-9)
        val upperWick4 = ((last4.high - max(last4.open, last4.close)) / rng4Q2).coerceIn(0.0, 1.0)
        val q5Rank = 60.0 + (if (upperWick4 < 0.25) 15.0 else 0.0) + (if (topRank >= 6) 10.0 else 0.0) + distE50Pct
        // Variant #2 (Q4 Soft Risk): 1D Bear relief rallies get ×0.45 risk; Cluster >=2 upgraded to ×1.20 in MonitorService!
        val (q4Mult, q4Tag) = if (!btcDailyBull) Pair(0.45, "1D Bear ×0.45") else Pair(1.00, "")

        return EngineCandidate(
            strategy = "Q2_LONG_BO",
            direction = "LONG",
            entryPx = livePrice,
            isMarket = true,
            slPrice = slPrice,
            slDist = abs(livePrice - slPrice).coerceAtLeast(livePrice * 0.013),
            tpPrice = tpPrice,
            tpReason = "БЕЗ ФІКС. TP • Трейл 2.6 ATR + 2-крок Піраміда + TS 24h",
            slReason = "Q2: 1.45×ATR14(4H) = ${String.format(Locale.US, "%.2f", distFrac * 100.0)}%",
            maxHoldHours = 240,
            rankScore = q5Rank,
            aiProb = 0.66,
            expectedEvR = 0.45,
            setupRiskMult = q4Mult,
            setupRiskTag = q4Tag
        )
    }

    fun evaluateSymbol(
        symbol: String,
        mexcSymbol: String,
        candles1h: List<Candle>,
        candles4h: List<Candle>,
        btc1h: List<Candle>,
        ticker: TickerSnapshot?,
        settings: AppSettings,
        ddBrake: DdBrakeStatus,
        engineStates: Map<String, EngineRiskState>,
        macroRegime: MarketRegimeSnapshot? = null,
        btcLivePrice: Double = 0.0,
        dynamicTop10RanksQ2: Map<String, Int> = emptyMap(),
        btcDailyBull: Boolean = true,
        onRawS1Breakdown: (() -> Unit)? = null,
        nowMs: Long = System.currentTimeMillis()
    ): SignalRecord? {
        val normSym = symbol.trim().uppercase(Locale.US).replace("_", "")
        if (settings.excludeTradFi && AssetFilter.isExcluded(normSym)) return null

        val closed1h = extractCompletedBars(candles1h, 3_600_000L, nowMs)
        val closed4h = extractCompletedBars(candles4h, 14_400_000L, nowMs)
        val closedBtc = extractCompletedBars(btc1h, 3_600_000L, nowMs)
        if (closed1h.size < 60) return null

        val last = closed1h.last()
        val close = last.close
        if (!close.isFinite() || close <= 0.0) return null
        val livePrice = ticker?.lastPrice?.takeIf { it.isFinite() && it > 0.0 } ?: candles1h.last().close

        val atr1h = calcAtr(closed1h, 14).coerceAtLeast(close * 0.004)
        val altAtrPct = atr1h / max(close, 1e-6)
        val session = detectCurrentSession(nowMs)
        val btcCtx = detectBtcContext(closedBtc)

        val fundCycleH = (ticker?.fundingCycleHours ?: 8).coerceIn(1, 24)
        val normFundingBps8h = (ticker?.fundingRate ?: 0.0) * 10_000.0 * (8.0 / fundCycleH.toDouble())

        val picked = (if (settings.engineS1ShortEnabled) evaluateS1Short(closed4h, close, livePrice, altAtrPct, btcCtx, nowMs, settings.useMarketEntry, onRawS1Breakdown) else null)
            ?: (if (settings.engineQ2LongEnabled) evaluateQ2LongBo(normSym, closed4h, livePrice, btcCtx, normFundingBps8h, dynamicTop10RanksQ2, btcDailyBull, settings.regimeRouterEnabled, nowMs) else null)
            ?: return null

        val btcClose = closedBtc.lastOrNull()?.close ?: 1.0
        val btcFormingOpen = if (btc1h.size > closedBtc.size && btc1h.last().open > 0.0) btc1h.last().open else btcClose
        val btcLiveIntraRet = if (btcLivePrice > 0.0 && btcFormingOpen > 0.0) ln(btcLivePrice / btcFormingOpen) else 0.0
        val btcMetrics = computeBtcCorrelationMetrics(closed1h, closedBtc, altAtrPct, btcLiveIntraRet)

        val engState = engineStates[picked.strategy] ?: EngineRiskState(picked.strategy)
        val effSettingsForRisk = if (picked.strategy == "Q2_LONG_BO") settings.copy(useMarketEntry = true) else settings
        val riskPlan = RiskManager.calculate(
            direction = picked.direction,
            entryPrice = picked.entryPx,
            tpPrice = picked.tpPrice,
            slPrice = picked.slPrice,
            aiProb = picked.aiProb,
            expectedEvR = picked.expectedEvR,
            settings = effSettingsForRisk,
            ddBrake = ddBrake,
            engineState = engState,
            strategy = picked.strategy,
            marketRegime = btcCtx.m3State,
            setupRiskMult = picked.setupRiskMult,
            setupRiskTag = picked.setupRiskTag
        )

        val isLong = picked.direction == "LONG"
        val bePx = if (isLong) picked.entryPx * 1.0006 else picked.entryPx * 0.9994
        val activeRegime = btcCtx.m3State
        val noteTxt = when {
            picked.strategy == "Q2_LONG_BO" -> "🔭 Q2 PRO v28.8 • M3 BULL • трейл 2.6 ATR • Пір +0.5R • TS 24h"
            settings.pyramidEnabled -> "🔥 S1 G-Core v28.8 • Піраміда +0.5R на +1.8R (SL у БУ)"
            else -> "⚡ S1 G-Core v28.8 • Вільний трейл 2.6 ATR"
        }

        return SignalRecord(
            id = "${normSym}_${picked.strategy}_${nowMs}",
            symbol = normSym,
            mexcSymbol = mexcSymbol,
            exchange = ExchangeConfig.normalize(settings.exchange),
            strategy = picked.strategy,
            direction = picked.direction,
            session = session,
            marketRegime = activeRegime,
            aiProb = picked.aiProb,
            expectedEvR = picked.expectedEvR,
            entryPrice = livePrice,
            makerEntryPrice = picked.entryPx,
            tpPrice = picked.tpPrice,
            slPrice = picked.slPrice,
            tpReason = picked.tpReason,
            slReason = picked.slReason,
            breakevenPrice = bePx,
            activeSlPrice = picked.slPrice,
            structuralConfluence = picked.rankScore,
            fundingBps = normFundingBps8h,
            nextFundingTime = ticker?.nextFundingTime ?: 0L,
            btcCorr24 = btcMetrics.corr24,
            btcCorr72 = btcMetrics.corr72,
            btcBeta24 = btcMetrics.beta24,
            btcBetaDown = btcMetrics.betaDown,
            btcLag1h = btcMetrics.lag1h,
            rs24Pct = btcMetrics.rs24Pct,
            btcImpulse1h = btcMetrics.btcImpulse1h,
            depositUsdt = riskPlan.depositUsdt,
            riskGrade = riskPlan.riskGrade,
            aiLeverage = riskPlan.leverage,
            liqSafeMaxLev = riskPlan.liqSafeMaxLev,
            riskPct = riskPlan.riskPct,
            riskUsdt = riskPlan.riskUsdt,
            positionSizeUsdt = riskPlan.positionSizeUsdt,
            marginUsdt = riskPlan.marginUsdt,
            positionQty = riskPlan.positionQty,
            estProfitUsdt = riskPlan.estProfitUsdt,
            estLiqPrice = riskPlan.estLiqPrice,
            belowMinNotional = riskPlan.belowMinNotional,
            aiRiskMult = riskPlan.aiRiskMult,
            aiRiskReason = riskPlan.aiRiskReason,
            setupRiskMult = picked.setupRiskMult,
            setupRiskTag = picked.setupRiskTag,
            targetRr = 4.5,
            maxHoldHours = picked.maxHoldHours,
            marketEntry = picked.isMarket,
            makerFilled = picked.isMarket,
            makerFilledAt = if (picked.isMarket) nowMs else 0L,
            entryTimingStatus = if (picked.isMarket) "PLACE_NOW" else "WAIT_PULLBACK",
            entryTimingLabel = if (picked.isMarket) "⚡ РИНКОВИЙ ВХІД ЗАРАЗ (0.02% Taker)" else "⏳ Чекай підходу до Maker",
            entryTimingScore = if (picked.isMarket) 96 else 50,
            status = "TRACKING",
            note = noteTxt
        )
    }

    fun rankScore(signal: SignalRecord): Double = signal.structuralConfluence

    fun exportExperienceBundle(journal: SignalJournal, settings: AppSettings): String = synchronized(lock) {
        JSONObject().apply {
            put("bundleVersion", "v28.8_UNIFIED_PRO")
            put("exportedAt", System.currentTimeMillis())
            put("stats", journal.getSummaryStats(settings))
            put("journal", journal.toJsonArray())
        }.toString(2)
    }

    fun importExperienceBundle(rawJson: String, merge: Boolean, journal: SignalJournal): String = synchronized(lock) {
        val root = JSONObject(rawJson)
        val jArr = root.optJSONArray("journal") ?: JSONArray()
        val added = journal.importRecords(jArr, merge)
        val mode = if (merge) "об'єднано" else "замінено"
        "Імпорт успішний ($mode): додано ${added.size} записів журналу • 3-SL захист оновлено!"
    }

    private fun computeBtcCorrelationMetrics(
        closedAlt: List<Candle>,
        closedBtc: List<Candle>,
        altAtrPct: Double,
        btcLiveIntraRet: Double = 0.0
    ): BtcCorrelationMetrics {
        if (closedAlt.size < 26 || closedBtc.size < 26) {
            return BtcCorrelationMetrics(0.0, 0.0, 1.0, 1.0, 0.0, 0.0, 0.0)
        }
        val btcMap = HashMap<Long, Int>(closedBtc.size * 2)
        for (i in closedBtc.indices) btcMap[closedBtc[i].time] = i

        val altRet = ArrayList<Double>(72)
        val btcRet = ArrayList<Double>(72)
        val startIdx = max(1, closedAlt.size - 73)
        for (i in startIdx until closedAlt.size) {
            val t = closedAlt[i].time
            val bIdx = btcMap[t] ?: continue
            if (bIdx <= 0) continue
            val rA = ln(closedAlt[i].close.coerceAtLeast(1e-6) / closedAlt[i - 1].close.coerceAtLeast(1e-6))
            val rB = ln(closedBtc[bIdx].close.coerceAtLeast(1e-6) / closedBtc[bIdx - 1].close.coerceAtLeast(1e-6))
            altRet.add(rA)
            btcRet.add(rB)
        }
        if (altRet.size < 12) return BtcCorrelationMetrics(0.0, 0.0, 1.0, 1.0, 0.0, 0.0, 0.0)

        val (corr72, _) = pearsonAndBeta(btcRet, altRet)
        val w24 = min(24, altRet.size)
        val (corr24, beta24) = pearsonAndBeta(btcRet.takeLast(w24), altRet.takeLast(w24))

        val downB = ArrayList<Double>()
        val downA = ArrayList<Double>()
        for (i in btcRet.indices) {
            if (btcRet[i] < 0.0) { downB.add(btcRet[i]); downA.add(altRet[i]) }
        }
        val betaDown = if (downB.size >= 8) pearsonAndBeta(downB, downA).second.coerceIn(0.3, 3.2) else beta24

        val lastBtcIdx = closedBtc.lastIndex
        val btcClose = closedBtc[lastBtcIdx].close.coerceAtLeast(1e-6)
        val btcR1 = ln(btcClose / closedBtc[max(0, lastBtcIdx - 1)].close.coerceAtLeast(1e-6))
        val btcR3 = ln(btcClose / closedBtc[max(0, lastBtcIdx - 3)].close.coerceAtLeast(1e-6))
        val btcAtrPct = (calcAtr(closedBtc, 14) / btcClose).coerceAtLeast(0.003)
        val btcImp = ((0.65 * btcR1 + 0.35 * (btcR3 / 2.2) + 0.55 * btcLiveIntraRet) / btcAtrPct).coerceIn(-3.5, 3.5)

        val alt24 = ln(closedAlt.last().close.coerceAtLeast(1e-6) / closedAlt[max(0, closedAlt.size - 25)].close.coerceAtLeast(1e-6))
        val btc24 = ln(btcClose / closedBtc[max(0, lastBtcIdx - 24)].close.coerceAtLeast(1e-6))
        val rs24Pct = ((alt24 - beta24 * btc24) * 100.0).coerceIn(-40.0, 40.0)
        val safeAtr = altAtrPct.coerceAtLeast(0.005)
        val lag1h = (((btcR1 + btcLiveIntraRet) * beta24) / safeAtr).coerceIn(-3.0, 3.0)

        return BtcCorrelationMetrics(
            corr24 = corr24.coerceIn(-0.5, 0.99),
            corr72 = corr72.coerceIn(-0.5, 0.99),
            beta24 = beta24.coerceIn(0.25, 3.2),
            betaDown = betaDown,
            lag1h = lag1h,
            rs24Pct = rs24Pct,
            btcImpulse1h = btcImp
        )
    }

    private fun pearsonAndBeta(x: List<Double>, y: List<Double>): Pair<Double, Double> {
        val n = min(x.size, y.size)
        if (n < 4) return Pair(0.0, 1.0)
        val mx = x.take(n).average()
        val my = y.take(n).average()
        var sxy = 0.0; var sxx = 0.0; var syy = 0.0
        for (i in 0 until n) {
            val dx = x[i] - mx
            val dy = y[i] - my
            sxy += dx * dy; sxx += dx * dx; syy += dy * dy
        }
        val corr = if (sxx > 1e-12 && syy > 1e-12) (sxy / sqrt(sxx * syy)).coerceIn(-1.0, 1.0) else 0.0
        val beta = if (sxx > 1e-12) (sxy / sxx).coerceIn(0.25, 3.2) else 1.0
        return Pair(corr, beta)
    }

    private fun calcEma(candles: List<Candle>, period: Int): Double {
        if (candles.isEmpty()) return 0.0
        val k = 2.0 / (period + 1).toDouble()
        var ema = candles[0].close
        for (i in 1 until candles.size) {
            ema = candles[i].close * k + ema * (1.0 - k)
        }
        return ema
    }

    private fun calcAtr(candles: List<Candle>, period: Int): Double {
        if (candles.size < 2) return 0.0
        var atr = max(candles[0].high - candles[0].low, candles[0].close * 0.004)
        for (i in 1 until candles.size) {
            val c = candles[i]
            val prevC = candles[i - 1].close
            val tr = max(c.high - c.low, max(abs(c.high - prevC), abs(c.low - prevC)))
            atr = (atr * (period - 1) + tr) / period.toDouble()
        }
        return atr
    }

    private fun calcRsiWilder(candles: List<Candle>, period: Int = 14): Double {
        if (candles.size < 3) return 50.0
        var avgGain = 0.0
        var avgLoss = 0.0
        for (i in 1 until candles.size) {
            val d = candles[i].close - candles[i - 1].close
            val g = if (d > 0.0) d else 0.0
            val l = if (d < 0.0) -d else 0.0
            if (i == 1) {
                avgGain = g; avgLoss = l
            } else {
                avgGain = (avgGain * (period - 1.0) + g) / period.toDouble()
                avgLoss = (avgLoss * (period - 1.0) + l) / period.toDouble()
            }
        }
        if (avgLoss <= 1e-12) return 100.0
        val rs = avgGain / avgLoss
        return (100.0 - 100.0 / (1.0 + rs)).coerceIn(0.0, 100.0)
    }
}
