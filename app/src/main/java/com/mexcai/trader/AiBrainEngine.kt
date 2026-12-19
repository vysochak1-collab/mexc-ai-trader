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

data class SpotBarbellStatus(
    val btcDailyBull: Boolean = false,
    val btcPrice: Double = 0.0,
    val btcEma50_1d: Double = 0.0,
    val distPct: Double = 0.0,
    val labelUk: String = "📊 Спот-штанга: очікування 1D даних BTC..."
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("btcDailyBull", btcDailyBull)
        put("btcPrice", btcPrice)
        put("btcEma50_1d", btcEma50_1d)
        put("distPct", distPct)
        put("labelUk", labelUk)
    }
}

class AiBrainEngine(@Suppress("UNUSED_PARAMETER") private val context: Context) {
    private val lock = Any()

    private data class BtcContext(
        val bull: Boolean,
        val bear: Boolean,
        val r3: Double,
        val r24: Double,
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
        val expectedEvR: Double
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

    fun computeSpotBarbellStatus(btc1d: List<Candle>, liveBtcPrice: Double = 0.0, nowMs: Long = System.currentTimeMillis()): SpotBarbellStatus {
        val closed = extractCompletedBars(btc1d, 86_400_000L, nowMs)
        if (closed.size < 35) {
            return SpotBarbellStatus(labelUk = "📊 Спот-штанга: завантаження 1D свічок BTC...")
        }
        val ema20 = calcEma(closed, 20)
        val ema50 = calcEma(closed, 50)
        val curPx = if (liveBtcPrice > 0.0) liveBtcPrice else closed.last().close
        val isBull = closed.last().close > ema50 && ema20 > ema50 && curPx > ema50
        val distPct = if (ema50 > 0.0) ((curPx - ema50) / ema50) * 100.0 else 0.0
        val lbl = if (isBull) {
            "🟢 БИЧИЙ РЕЖИМ (BTC +${String.format(Locale.US, "%.1f", distPct)}% вище EMA50 1D) → Вільні 40–50% у Спот BTC/ETH/SOL"
        } else {
            "🛡️ КОРЕКЦІЯ (BTC ${String.format(Locale.US, "%+.1f", distPct)}% до EMA50 1D) → Вільні 40–50% у USDT Earn"
        }
        return SpotBarbellStatus(
            btcDailyBull = isBull,
            btcPrice = curPx,
            btcEma50_1d = ema50,
            distPct = distPct,
            labelUk = lbl
        )
    }

    private fun detectBtcContext(closedBtc: List<Candle>): BtcContext {
        if (closedBtc.size < 55) {
            return BtcContext(bull = false, bear = false, r3 = 0.0, r24 = 0.0, regime = "SIDEWAYS_CHOP")
        }
        val n = closedBtc.size
        val c = closedBtc.last().close.coerceAtLeast(1e-6)
        val ema50 = calcEma(closedBtc, 50)
        val ema200 = calcEma(closedBtc, min(200, n - 1))
        val atr14 = calcAtr(closedBtc, 14).coerceAtLeast(c * 0.003)

        val bull = c > ema200 && c > ema50
        val bear = c < ema200 && c < ema50
        val r3 = ln(c / closedBtc[max(0, n - 4)].close.coerceAtLeast(1e-6))
        val r6 = ln(c / closedBtc[max(0, n - 7)].close.coerceAtLeast(1e-6))
        val r24 = ln(c / closedBtc[max(0, n - 25)].close.coerceAtLeast(1e-6))

        val prev24 = closedBtc.dropLast(1).takeLast(24)
        val rng24Pct = ((prev24.maxOfOrNull { it.high } ?: c) - (prev24.minOfOrNull { it.low } ?: c)) / c
        val distEma50Atr = abs(c - ema50) / atr14
        val isChop = distEma50Atr < 0.85 && rng24Pct < 0.022
        val stormNow = abs(r3) >= 0.024 || abs(r6) >= 0.036
        val reg = when {
            stormNow -> "STORM_PANIC"
            bull && !isChop -> "BULL_TREND"
            bear && !isChop -> "BEAR_TREND"
            else -> "SIDEWAYS_CHOP"
        }
        return BtcContext(bull = bull, bear = bear, r3 = r3, r24 = r24, regime = reg)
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
        useMarketEntry: Boolean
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

        val slDist = (a14 * 1.45).coerceIn(close1h * 0.0130, close1h * 0.0360)
        // Run-Up Guard for market entry: skip if live price already dumped > 0.85 * slDist below 4H close or rallied above SL!
        if (useMarketEntry) {
            if (livePrice < c4 - slDist * 0.85) return null
            if (livePrice >= c4 + slDist) return null
        }

        val entryPx = if (useMarketEntry) livePrice else livePrice * 1.0008
        val slPrice = entryPx + slDist
        val tpPrice = max(entryPx * 0.05, entryPx - slDist * 4.5)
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
            tpReason = "Вільний трейл 2.6 ATR (до 240h)",
            slReason = "4H Squeeze SL (1.45 ATR4H • ${sqzBeforeBreakout}×4H)",
            maxHoldHours = 240,
            rankScore = rank,
            aiProb = prob,
            expectedEvR = evR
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
        dynamicTop10: Set<String>,
        nowMs: Long
    ): EngineCandidate? {
        if (!dynamicTop10.contains(symbol)) return null
        if (btcCtx.bear || closed4h.size < 50) return null

        val last4 = closed4h.last()
        val barCloseTs = last4.time + 14_400_000L
        // Freshness window: <= 1.5 hours (5,400,000 ms) after 4H bar close, matching Q2Engine MAX_AGE_H = 1.5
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

        val distFrac = (1.45 * a14 / max(c4, 1e-9)).coerceIn(0.013, 0.036)
        val slDist = c4 * distFrac
        val refStop = c4 * (1.0 - distFrac) * 0.9992
        // Run-Up & Below-Stop Guards (matching Q2Glue RUN_UP_DIST_MULT = 1.0)
        if (livePrice > c4 + slDist) return null
        if (livePrice <= refStop) return null

        val slPrice = max(livePrice * 0.05, livePrice * (1.0 - distFrac) * 0.9992)
        val tpPrice = livePrice + slDist * 4.5
        val rank = 60.0 + vz4 + distFrac * 100.0

        return EngineCandidate(
            strategy = "Q2_LONG_BO",
            direction = "LONG",
            entryPx = livePrice,
            isMarket = true,
            slPrice = slPrice,
            slDist = abs(livePrice - slPrice).coerceAtLeast(livePrice * 0.013),
            tpPrice = tpPrice,
            tpReason = "Вільний трейл 2.6 ATR • без піраміди (до 240h)",
            slReason = "Q2: 1.45×ATR14(4H) = ${String.format(Locale.US, "%.2f", distFrac * 100.0)}%",
            maxHoldHours = 240,
            rankScore = rank,
            aiProb = 0.62,
            expectedEvR = 0.22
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
        dynamicTop10Q2: Set<String> = emptySet(),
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

        val picked = (if (settings.engineS1ShortEnabled) evaluateS1Short(closed4h, close, livePrice, altAtrPct, btcCtx, nowMs, settings.useMarketEntry) else null)
            ?: (if (settings.engineQ2LongEnabled) evaluateQ2LongBo(normSym, closed4h, livePrice, btcCtx, dynamicTop10Q2, nowMs) else null)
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
            strategy = picked.strategy
        )

        val isLong = picked.direction == "LONG"
        val bePx = if (isLong) picked.entryPx * 1.0006 else picked.entryPx * 0.9994
        val activeRegime = macroRegime?.regime ?: btcCtx.regime
        val noteTxt = when {
            picked.strategy == "Q2_LONG_BO" -> "🔭 Q2 v28.3 • 4H пробій ТОП-10 • ринок • трейл 2.6 ATR • без піраміди"
            settings.pyramidEnabled -> "🔥 S1 G-Core v28.3 • Піраміда +0.5R на +1.8R (SL у БУ)"
            else -> "⚡ S1 G-Core v28.3 • Вільний трейл 2.6 ATR"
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
            fundingBps = (ticker?.fundingRate ?: 0.0) * 10_000.0,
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
            put("bundleVersion", "v28.3_UNIFIED_PRO")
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
}
