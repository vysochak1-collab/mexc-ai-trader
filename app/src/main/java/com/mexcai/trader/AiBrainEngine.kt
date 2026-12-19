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

    private fun evaluateS1Short(
        closed4h: List<Candle>,
        close1h: Double,
        livePrice: Double,
        atrPct1h: Double,
        btcCtx: BtcContext,
        nowMs: Long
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
        val makerEntry = livePrice * 1.0008
        val slPrice = makerEntry + slDist
        val tpPrice = max(makerEntry * 0.05, makerEntry - slDist * 4.5)
        val rank = 100.0 + h4VolZ + sqzBeforeBreakout * 0.20
        val prob = (0.65 + (h4VolZ - 1.2) * 0.05 + sqzBeforeBreakout * 0.012).coerceIn(0.62, 0.92)
        val evR = (0.28 + (h4VolZ - 1.2) * 0.08 + sqzBeforeBreakout * 0.02).coerceIn(0.22, 0.85)

        return EngineCandidate(
            strategy = "S1_SHORT",
            direction = "SHORT",
            makerEntry = makerEntry,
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

    private fun evaluateFlagCont4h(
        symbol: String,
        closed1h: List<Candle>,
        livePrice: Double,
        atr1h: Double,
        atrPct1h: Double,
        ema50: Double,
        volZ20: Double,
        btcCtx: BtcContext
    ): EngineCandidate? {
        if (!AssetFilter.TOP30_FLAG_COINS.contains(symbol)) return null
        if (btcCtx.bear || closed1h.size < 80) return null
        if (atrPct1h > 0.035 || atrPct1h < 0.004) return null

        val last = closed1h.last()
        val c = last.close
        val o = last.open
        val rng = max(last.high - last.low, 1e-9)
        if (!(c > o && volZ20 >= 1.0 && c > ema50 && ((c - o) / rng) >= 0.45)) return null

        val n = closed1h.size
        val flagSlice = closed1h.subList(n - 17, n - 1)
        val impSlice = closed1h.subList(n - 41, n - 17)
        val flagHi = flagSlice.maxOf { it.high }
        val flagLo = flagSlice.minOf { it.low }
        val impLo = impSlice.minOf { it.low }.coerceAtLeast(1e-9)
        val impMove = (flagHi - impLo) / impLo
        val pullbackFrac = (flagHi - flagLo) / max(flagHi - impLo, 1e-9)

        if (!(c > flagHi && impMove >= 0.09 && pullbackFrac in 0.08..0.42)) return null

        val slDist = ((c - flagLo) + atr1h * 0.35).coerceIn(c * 0.0130, c * 0.0360)
        val makerEntry = livePrice * 0.9994
        val slPrice = max(makerEntry * 0.05, makerEntry - slDist)
        val tpPrice = makerEntry + slDist * 4.5
        val rank = 50.0 + impMove * 30.0 + volZ20
        val prob = (0.63 + impMove * 0.60 + (volZ20 - 1.0) * 0.04).coerceIn(0.60, 0.90)
        val evR = (0.25 + impMove * 0.90).coerceIn(0.20, 0.85)

        return EngineCandidate(
            strategy = "FLAG_CONT_4H",
            direction = "LONG",
            makerEntry = makerEntry,
            slPrice = slPrice,
            slDist = slDist,
            tpPrice = tpPrice,
            tpReason = "Вільний трейл 2.8 ATR (до 240h)",
            slReason = "Дно прапора + 0.35 ATR (+${String.format(Locale.US, "%.0f", impMove * 100)}% імп.)",
            maxHoldHours = 240,
            rankScore = rank,
            aiProb = prob,
            expectedEvR = evR
        )
    }

    private fun evaluateB2FlushTop60(
        symbol: String,
        closed1h: List<Candle>,
        livePrice: Double,
        atr1h: Double,
        volZ20: Double,
        volume24hUsd: Double
    ): EngineCandidate? {
        if (!AssetFilter.TOP60_FLUSH_COINS.contains(symbol)) return null
        if (closed1h.size < 75) return null
        if (volume24hUsd > 0.0 && volume24hUsd < 5_000_000.0) return null

        val n = closed1h.size
        val last = closed1h.last()
        val c = last.close
        val o = last.open
        val h = last.high
        val l = last.low
        val c72 = closed1h[n - 73].close.coerceAtLeast(1e-9)
        val c24 = closed1h[n - 25].close.coerceAtLeast(1e-9)
        val drop72 = (c - c72) / c72
        val drop24 = (c - c24) / c24
        if (!(drop72 <= -0.16 || drop24 <= -0.10)) return null

        val rng = max(h - l, 1e-9)
        val wickLow = (min(o, c) - l) / rng
        val closePos = (c - l) / rng
        val barDropAtr = (h - l) / max(atr1h, 1e-9)
        if (!(volZ20 >= 1.8 && barDropAtr >= 2.0 && (wickLow >= 0.25 || closePos >= 0.35))) return null

        val slDist = (atr1h * 2.6).coerceIn(c * 0.045, c * 0.085)
        val makerEntry = livePrice * 0.9994
        val slPrice = max(makerEntry * 0.05, makerEntry - slDist)
        val tpPrice = makerEntry + slDist * 2.2
        val rank = 75.0 + abs(drop24) * 50.0 + volZ20
        val prob = (0.64 + abs(drop24) * 0.8 + (volZ20 - 1.8) * 0.04).coerceIn(0.60, 0.90)
        val evR = (0.24 + abs(drop24) * 0.7).coerceIn(0.18, 0.75)

        return EngineCandidate(
            strategy = "B2_FLUSH_TOP60",
            direction = "LONG",
            makerEntry = makerEntry,
            slPrice = slPrice,
            slDist = slDist,
            tpPrice = tpPrice,
            tpReason = "Вихід через 24h (або трейл 1.6 ATR від +1.8R)",
            slReason = "Капітуляція SL (2.6 ATR • ${String.format(Locale.US, "%.0f", min(drop24, drop72) * 100)}%)",
            maxHoldHours = 24,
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
        settings: AppSettings,
        ddBrake: DdBrakeStatus,
        engineStates: Map<String, EngineRiskState>,
        macroRegime: MarketRegimeSnapshot? = null,
        btcLivePrice: Double = 0.0,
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
        val livePrice = ticker?.lastPrice?.takeIf { it > 0.0 } ?: candles1h.last().close

        val atr1h = calcAtr(closed1h, 14).coerceAtLeast(close * 0.004)
        val altAtrPct = atr1h / max(close, 1e-6)
        val ema50 = calcEma(closed1h, 50)

        val vols = closed1h.takeLast(21).dropLast(1).map { it.volume }
        val volMean = if (vols.isNotEmpty()) vols.average().coerceAtLeast(1e-6) else 1.0
        val volStd = if (vols.isNotEmpty()) {
            sqrt(vols.map { (it - volMean) * (it - volMean) }.average()).coerceAtLeast(volMean * 0.1)
        } else 1.0
        val volZ20 = ((last.volume - volMean) / volStd).coerceIn(-3.0, 5.0)

        val session = detectCurrentSession(nowMs)
        val btcCtx = detectBtcContext(closedBtc)
        val vol24Usd = ticker?.volume24h ?: 0.0

        val picked = (if (settings.engineS1ShortEnabled) evaluateS1Short(closed4h, close, livePrice, altAtrPct, btcCtx, nowMs) else null)
            ?: (if (settings.engineB2FlushEnabled) evaluateB2FlushTop60(normSym, closed1h, livePrice, atr1h, volZ20, vol24Usd) else null)
            ?: (if (settings.engineFlagLongEnabled) evaluateFlagCont4h(normSym, closed1h, livePrice, atr1h, altAtrPct, ema50, volZ20, btcCtx) else null)
            ?: return null

        val btcClose = closedBtc.lastOrNull()?.close ?: 1.0
        val btcFormingOpen = if (btc1h.size > closedBtc.size && btc1h.last().open > 0.0) btc1h.last().open else btcClose
        val btcLiveIntraRet = if (btcLivePrice > 0.0 && btcFormingOpen > 0.0) ln(btcLivePrice / btcFormingOpen) else 0.0
        val btcMetrics = computeBtcCorrelationMetrics(closed1h, closedBtc, altAtrPct, btcLiveIntraRet)

        val engState = engineStates[picked.strategy] ?: EngineRiskState(picked.strategy)
        val riskPlan = RiskManager.calculate(
            direction = picked.direction,
            entryPrice = picked.makerEntry,
            tpPrice = picked.tpPrice,
            slPrice = picked.slPrice,
            aiProb = picked.aiProb,
            expectedEvR = picked.expectedEvR,
            settings = settings,
            ddBrake = ddBrake,
            engineState = engState,
            strategy = picked.strategy
        )

        val isLong = picked.direction == "LONG"
        val bePx = if (isLong) picked.makerEntry * 1.0006 else picked.makerEntry * 0.9994
        val activeRegime = macroRegime?.regime ?: btcCtx.regime
        val noteTxt = when {
            picked.strategy == "B2_FLUSH_TOP60" -> "🌊 FLUSH 24H v28.1 • Вихід 24h / трейл 1.6 ATR"
            settings.pyramidEnabled -> "🔥 3-Engine v28.1 • Піраміда +0.5R на +1.8R (SL у БУ)"
            else -> "⚡ 3-Engine v28.1 • Вільний трейл"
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
            makerEntryPrice = picked.makerEntry,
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
            targetRr = if (picked.strategy == "B2_FLUSH_TOP60") 2.2 else 4.5,
            maxHoldHours = picked.maxHoldHours,
            status = "TRACKING",
            note = noteTxt
        )
    }

    fun rankScore(signal: SignalRecord): Double = signal.structuralConfluence

    fun exportExperienceBundle(journal: SignalJournal, settings: AppSettings): String = synchronized(lock) {
        JSONObject().apply {
            put("bundleVersion", "v28.1_3ENGINE_PRO")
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
