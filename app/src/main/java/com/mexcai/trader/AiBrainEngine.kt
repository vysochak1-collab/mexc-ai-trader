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
    val state: String = "SIDEWAYS",
    val er72: Double = 0.0,
    val btcAboveEma50: Boolean = false,
    val btcAboveEma200: Boolean = false,
    val labelUk: String = "⚖️ Очікування 1H даних BTC..."
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("state", state)
        put("er72", er72)
        put("btcAboveEma50", btcAboveEma50)
        put("btcAboveEma200", btcAboveEma200)
        put("labelUk", labelUk)
    }
}

data class SpotCoinCandidate(
    val symbol: String,
    val score: Double,
    val vol20Ann: Double,
    val lastClose: Double,
    val limitPrice: Double,
    val ema25_1d: Double,
    val closedBelowEma25: Boolean,
    val passesVolCap: Boolean
)

data class SpotBarbellStatus(
    val btcDailyBull: Boolean = false,
    val btcPrice: Double = 0.0,
    val btcEma50_1d: Double = 0.0,
    val btcEma200_1d: Double = 0.0,
    val ema50AboveEma200: Boolean = false,
    val distPct: Double = 0.0,
    val dd14d: Double = 0.0,
    val btcVol20dPct: Double = 0.0,
    // v28.14: average daily swing of BTC (ATR14 of closed days) in % of its price, 0 = not known yet
    val btcAtr1dPct: Double = 0.0,
    // Multiplier of the Turtle-C4 risk that follows from it (1.0 when the rule is off)
    val c4RiskMult: Double = 1.0,
    val volRegime: String = "NORM",
    val phaseId: Int = 3,
    val phaseNameUk: String = "Очікування даних...",
    val nQualSpot: Int = 0,
    val spotTriggerOn: Boolean = false,
    val activeBaton: String = "USDT_SHIELD",
    val activeBatonUk: String = "⏳ Ініціалізація автопілота PRO-3...",
    val spotAllocPct: Double = 0.0,
    val volRsTop3: String = "",
    val spotPlanUk: String = "100% USDT Earn",
    val spotExitAlertsUk: String = "",
    // v28.12: > 0 = this Spot cycle is skipped, the value is how many Turtle-C4 trades were open when it started
    val spotSkippedC4: Int = 0,
    // v28.16: EMA200 of BTC against its value 20 days ago
    val ema200Rising: Boolean = false,
    // How many closed 4H candles the stop of Turtle-C4 looks back
    val c4TrailBars: Int = AiBrainEngine.C4_TRAIL_BARS,
    // S1 may short weak coins although BTC is above EMA50
    val s1OnWeakCoins: Boolean = false,
    val labelUk: String = "📊 Автопілот PRO-3: очікування 1D даних BTC..."
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("btcDailyBull", btcDailyBull)
        put("btcPrice", btcPrice)
        put("btcEma50_1d", btcEma50_1d)
        put("btcEma200_1d", btcEma200_1d)
        put("ema50AboveEma200", ema50AboveEma200)
        put("distPct", distPct)
        put("dd14d", dd14d)
        put("btcVol20dPct", btcVol20dPct)
        put("btcVol30dPct", btcVol20dPct)
        put("btcAtr1dPct", btcAtr1dPct)
        put("c4RiskMult", c4RiskMult)
        put("volRegime", volRegime)
        put("phaseId", phaseId)
        put("phaseNameUk", phaseNameUk)
        put("nQualSpot", nQualSpot)
        put("spotTriggerOn", spotTriggerOn)
        put("activeBaton", activeBaton)
        put("activeBatonUk", activeBatonUk)
        put("spotAllocPct", spotAllocPct)
        put("volRsTop3", volRsTop3)
        put("spotPlanUk", spotPlanUk)
        put("spotExitAlertsUk", spotExitAlertsUk)
        put("spotSkippedC4", spotSkippedC4)
        put("ema200Rising", ema200Rising)
        put("c4TrailBars", c4TrailBars)
        put("s1OnWeakCoins", s1OnWeakCoins)
        put("labelUk", labelUk)
    }
}

class AiBrainEngine(@Suppress("UNUSED_PARAMETER") private val context: Context) {
    companion object {
        const val C4_MAX_ALT_BREADTH_PCT = 60.0

        // v28.15: S1 needs 3 calm 4H candles before the breakdown (it was 4) and breakdowns on 2 coins (it was 3)
        const val S1_MIN_SQUEEZE_BARS = 3
        const val S1_MIN_BREADTH = 2

        // v28.16, rules for a long decline (one switch in the settings). Numbers after "was" are used when it is off.
        const val C4_TRAIL_BARS = 60          // 10 days of 4H candles
        const val C4_TRAIL_BARS_BEAR = 40     // while EMA50 of BTC is not above EMA200 (was 60)
        const val C4_HOLD_HOURS = 1440
        const val C4_HOLD_HOURS_DECLINE = 720 // was 1440
        const val BTC_CLOSED_DAYS = 499       // history behind EMA50 / EMA200 of BTC
        const val SPOT_EMA200_SLOPE_DAYS = 20 // Spot is not bought while EMA200 of BTC is not above its value 20 days ago
        const val BTC_DAYS_TO_LOAD = BTC_CLOSED_DAYS + SPOT_EMA200_SLOPE_DAYS + 1 // + today's candle
        const val S1_WEAK_DAYS = 30           // S1 also shorts coins that did worse than BTC over 30 days and closed below their EMA50

        // Only a guard against division by zero: it has to stay far below the price of any coin (SATS costs 6e-9)
        private const val MIN_PRICE = 1e-15

        fun c4TrailText(bars: Int): String = if (bars == C4_TRAIL_BARS) "Donchian-10D Low (60×4H)" else "за мінімумом $bars свічок 4H"
    }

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

    fun computePro3AutopilotState(
        btc1d: List<Candle>,
        liveBtcPrice: Double = 0.0,
        prevSpotTriggerOn: Boolean = false,
        spotCandidates: List<SpotCoinCandidate> = emptyList(),
        nQualSpot: Int = 0,
        brokenEma25Symbols: List<String> = emptyList(),
        nowMs: Long = System.currentTimeMillis(),
        heldSpotSymbols: List<String> = emptyList(),
        alertedSpotSymbols: Set<String> = emptySet(),
        spotEntryPlan: String = "",
        safeProfile: Boolean = false,
        openC4Count: Int = 0,
        spotSkipC4Count: Int = 0,
        prevSpotSkippedC4: Int = 0,
        nQualKnown: Boolean = true,
        c4CalmRisk: Boolean = false,
        declineRules: Boolean = false
    ): SpotBarbellStatus {
        val closedAll = extractCompletedBars(btc1d, 86_400_000L, nowMs)
        val closed = closedAll.takeLast(BTC_CLOSED_DAYS)
        if (closed.size < 55) {
            return SpotBarbellStatus(
                activeBaton = "USDT_SHIELD",
                activeBatonUk = "⏳ Завантаження 1D історії BTC (потрібно ≥55 діб)...",
                labelUk = "📊 Автопілот PRO-3: завантаження 1D свічок BTC..."
            )
        }

        val n = closed.size
        val ema50Series = calcEmaSeries(closed, 50)
        val ema200Series = calcEmaSeries(closed, min(200, n))
        val lastClosedClose = closed.last().close.coerceAtLeast(1e-6)
        val ema50 = ema50Series.last().coerceAtLeast(1e-6)
        val ema200 = ema200Series.last().coerceAtLeast(1e-6)
        val curPx = if (liveBtcPrice > 0.0) liveBtcPrice else lastClosedClose

        val distPct = ((lastClosedClose - ema50) / ema50) * 100.0
        val idx14Ago = max(0, n - 15)
        val dist14Ago = ((closed[idx14Ago].close - ema50Series[idx14Ago]) / ema50Series[idx14Ago].coerceAtLeast(1e-6)) * 100.0
        val dd14d = distPct - dist14Ago
        val ema50Above200 = ema50 > ema200
        // The value 20 days ago exactly as the app computed it on that day: from the 499 days before it
        val daysBefore = closedAll.dropLast(SPOT_EMA200_SLOPE_DAYS).takeLast(BTC_CLOSED_DAYS)
        val ema200Rising = daysBefore.size >= 35 && ema200 > calcEma(daysBefore, min(200, n))
        // v28.16: in a long decline a short rally can lift EMA50 above a falling EMA200; Spot bought there mostly lost
        val spotTrendOk = ema50Above200 && (!declineRules || ema200Rising)
        val c4TrailBars = if (declineRules && !ema50Above200) C4_TRAIL_BARS_BEAR else C4_TRAIL_BARS
        val btcDailyBull = distPct > 0.0

        val vWin = min(20, n - 1)
        val rets = DoubleArray(vWin)
        for (i in 0 until vWin) {
            val c1 = closed[n - vWin + i].close
            val c0 = closed[n - vWin - 1 + i].close.coerceAtLeast(1e-6)
            rets[i] = (c1 / c0) - 1.0
        }
        val meanR = rets.average()
        var varSum = 0.0
        for (r in rets) {
            val d = r - meanR
            varSum += d * d
        }
        val btcVol20dPct = sqrt(varSum / max(1, vWin - 1).toDouble()) * sqrt(365.0) * 100.0
        val btcAtr1dPct = calcAtr(closed, 14) / lastClosedClose * 100.0
        val c4RiskMult = if (c4CalmRisk) RiskManager.c4CalmMult(btcAtr1dPct) else 1.0
        val c4AtrStop = c4CalmRisk && btcAtr1dPct > RiskManager.C4_MAX_BTC_ATR_PCT
        val volRegime = when {
            btcVol20dPct < 40.0 -> "CALM"
            btcVol20dPct < 65.0 -> "NORM"
            else -> "STORM"
        }

        val (phaseId, phaseNameUk) = when {
            distPct <= -10.0 -> Pair(1, "1. Глибока ведмежка")
            distPct <= 0.0 && dd14d < 0.0 -> Pair(2, "2. Стійке падіння")
            distPct <= 0.0 -> Pair(3, "3. Відскок із дна")
            distPct < 6.0 -> Pair(4, "4. Рання бичка")
            distPct < 15.0 -> Pair(5, "5. Сильна бичка")
            else -> Pair(6, "6. Ейфорія")
        }

        // PRO-3 Spot Fix (6y + 2027 verified): enter only in healthy bull corridor [+6%..+15%),
        // exit cleanly on BTC <= EMA50_1D OR golden-cross loss (EMA50 <= EMA200).
        val nextSpotOn = if (!prevSpotTriggerOn) {
            distPct >= 6.0 && distPct < 15.0 && spotTrendOk && nQualSpot >= 6
        } else {
            distPct > 0.0 && ema50Above200
        }

        // v28.12: with this many Turtle-C4 longs open, Spot would only double the same bet. The whole cycle is
        // skipped (cash stays in USDT, futures stay paused as in any Spot phase); the decision is made once, at the start.
        val skippedC4 = when {
            !nextSpotOn -> 0
            prevSpotTriggerOn -> prevSpotSkippedC4
            spotSkipC4Count > 0 && openC4Count >= spotSkipC4Count -> openC4Count
            else -> 0
        }
        // The list of alts has not been loaded since the start: Spot may be due, so do not open Turtle-C4 on a guess.
        val waitingForAlts = !nQualKnown && !prevSpotTriggerOn && distPct >= 6.0 && distPct < 15.0 && spotTrendOk

        val activeBaton = when {
            waitingForAlts -> "USDT_SHIELD"
            nextSpotOn -> "SPOT_CC"
            distPct <= 0.0 -> if (btcVol20dPct < 65.0) "S1_SHORT" else "USDT_SHIELD"
            else -> if (btcVol20dPct < 65.0 && !c4AtrStop) "TURTLE_C4" else "USDT_SHIELD"
        }

        val eligibleTop3 = spotCandidates.filter { it.passesVolCap }.sortedByDescending { it.score }.take(3)
        val top3Str = eligibleTop3.joinToString(" / ") { it.symbol.removeSuffix("USDT") }
        // Independent EMA25_1D check across Top-30 alts (even if coin already dropped out of scoreCleanCPro1d)
        // v28.10: watch the coins that were actually bought. The old take(6) of all Top-30 coins dropped the held
        // coin out of the alert more often than not (a market dip breaks far more than 6 coins at once).
        val activeHeld = heldSpotSymbols.filter { it !in alertedSpotSymbols }
        val rotatedToBtc = heldSpotSymbols.filter { it in alertedSpotSymbols }
        val brokenAll = (brokenEma25Symbols + spotCandidates.filter { it.closedBelowEma25 }.map { it.symbol }).distinct()
        // Alert only on still-active held coins (already rotated coins are cleared from the warning banner)
        val ema25Alerts = (if (heldSpotSymbols.isNotEmpty()) activeHeld.filter { it in brokenAll } else brokenAll)
            .joinToString(", ") { it.removeSuffix("USDT") }
        val spotShare = if (safeProfile) 37.5 else 75.0
        val spotSharePct = String.format(Locale.US, "%.1f", spotShare).removeSuffix(".0")
        val spotReservePct = String.format(Locale.US, "%.1f", 100.0 - spotShare).removeSuffix(".0")

        val spotPlanUk = if (skippedC4 > 0) {
            "Цикл пропущено: на старті було відкритих угод Turtle-C4: $skippedC4. Спот не купуємо, капітал у USDT до наступного циклу"
        } else if (nextSpotOn && prevSpotTriggerOn && spotEntryPlan.isNotBlank()) {
            val rotNote = if (rotatedToBtc.isNotEmpty()) {
                val rStr = rotatedToBtc.joinToString(", ") { it.removeSuffix("USDT") }
                if (activeHeld.isEmpty()) " • Усі альти ($rStr) перелито в BTC (<EMA25)"
                else " • Перелито в BTC (<EMA25): $rStr"
            } else ""
            "Склад зафіксовано при вході: $spotEntryPlan$rotNote"
        } else if (nextSpotOn) {
            if (nQualSpot >= 6 && eligibleTop3.isNotEmpty()) {
                val invVols = eligibleTop3.map { 1.0 / it.vol20Ann.coerceAtLeast(0.25) }
                val sumInv = invVols.sum().coerceAtLeast(1e-9)
                val altParts = eligibleTop3.mapIndexed { idx, c ->
                    val wPct = (invVols[idx] / sumInv) * spotShare * 0.60
                    val limFmt = fmtShortPrice(c.limitPrice)
                    val e25Fmt = fmtShortPrice(c.ema25_1d)
                    "${c.symbol.removeSuffix("USDT")} ${String.format(Locale.US, "%.0f", wPct)}% (ліміт $limFmt • E25 $e25Fmt)"
                }.joinToString(" • ")
                "$spotSharePct% у Спот ($spotReservePct% USDT резерв): BTC ${String.format(Locale.US, "%.0f", spotShare * 0.40)}% (ліміт ${fmtShortPrice(lastClosedClose * 0.985)}) + $altParts | Maker -1.5% (24h → Ринок)"
            } else {
                "$spotSharePct% у BTC Спот (ліміт ${fmtShortPrice(lastClosedClose * 0.985)}; альтів під умови немає) + $spotReservePct% USDT резерв"
            }
        } else {
            "100% USDT Earn (очікування входу: BTC +6%..+15%, EMA50>EMA200${if (declineRules) ", EMA200 росте" else ""}, n_qual ≥ 6)"
        }

        val distFmt = String.format(Locale.US, "%+.1f%%", distPct)
        val volFmt = String.format(Locale.US, "%.0f%%", btcVol20dPct)
        val atrFmt = String.format(Locale.US, "%.1f%%", btcAtr1dPct)
        val c4RiskTag = if (c4CalmRisk) " • ризик ×${String.format(Locale.US, "%.2f", c4RiskMult)}, ATR BTC $atrFmt" else ""
        val e50200Tag = if (ema50Above200) "EMA50>200" else "EMA50≤200"

        val activeBatonUk = when {
            waitingForAlts -> "⏳ Завантажую Топ-30 альтів для споту • Нові входи на паузі"
            skippedC4 > 0 -> "⏸ СПОТ-ФАЗА, вхід пропущено (відкритих угод C4: $skippedC4) • Капітал у USDT • Нові ф'ючерсні входи на паузі"
            activeBaton == "SPOT_CC" -> "🟢 СПОТ CLEAN C+ PRO v2 ($spotSharePct% капіталу • Ф'ючерси на паузі SOFT)"
            activeBaton == "S1_SHORT" -> "🔴 S1_SHORT Ф'ючерс (Ведмежа фаза • $distFmt • Vol20=$volFmt)"
            activeBaton == "TURTLE_C4" -> "🐢 4H TURTLE-C4 LONG (Рання/вузька бичка • $distFmt • Vol20=$volFmt$c4RiskTag)" + (if (declineRules) " + S1 на слабких монетах" else "")
            distPct > 0.0 && btcVol20dPct < 65.0 && c4AtrStop -> "🛡️ USDT CASH SHIELD (денний хід BTC $atrFmt > ${RiskManager.C4_MAX_BTC_ATR_PCT}% • Нові Turtle-C4 на паузі)"
            else -> "🛡️ USDT CASH SHIELD (ШТОРМ Vol20=$volFmt ≥ 65% • Нові входи на паузі)"
        }

        val lbl = "$phaseNameUk • BTC $distFmt ($e50200Tag) • Vol20 $volFmt [$volRegime] • Альти $nQualSpot/6 → $spotPlanUk"

        return SpotBarbellStatus(
            btcDailyBull = btcDailyBull,
            btcPrice = curPx,
            btcEma50_1d = ema50,
            btcEma200_1d = ema200,
            ema50AboveEma200 = ema50Above200,
            distPct = distPct,
            dd14d = dd14d,
            btcVol20dPct = btcVol20dPct,
            btcAtr1dPct = btcAtr1dPct,
            c4RiskMult = c4RiskMult,
            volRegime = volRegime,
            phaseId = phaseId,
            phaseNameUk = phaseNameUk,
            nQualSpot = nQualSpot,
            spotTriggerOn = nextSpotOn,
            activeBaton = activeBaton,
            activeBatonUk = activeBatonUk,
            spotAllocPct = if (nextSpotOn && skippedC4 == 0) spotShare else 0.0,
            spotSkippedC4 = skippedC4,
            ema200Rising = ema200Rising,
            c4TrailBars = c4TrailBars,
            s1OnWeakCoins = declineRules && activeBaton == "TURTLE_C4",
            volRsTop3 = when {
                !nextSpotOn -> top3Str
                heldSpotSymbols.isEmpty() -> top3Str
                activeHeld.isNotEmpty() -> activeHeld.joinToString(" / ") { it.removeSuffix("USDT") }
                else -> "BTC (100%)"
            },
            spotPlanUk = spotPlanUk,
            // Outside a Spot cycle there is nothing to sell: the list of all weak coins only looked like an instruction
            spotExitAlertsUk = if (nextSpotOn && ema25Alerts.isNotBlank() && skippedC4 == 0) "⚠️ Закрились < EMA25_1D: $ema25Alerts → перелий у BTC" else "",
            labelUk = lbl
        )
    }

    fun scoreCleanCPro1d(
        symbol: String,
        candles1d: List<Candle>,
        fundingBps8h: Double = 0.0,
        nowMs: Long = System.currentTimeMillis()
    ): SpotCoinCandidate? {
        val closed = extractCompletedBars(candles1d, 86_400_000L, nowMs)
        if (closed.size < 35) return null
        val n = closed.size
        val c = closed.last().close
        if (!c.isFinite() || c <= 0.0) return null
        val ema50 = calcEma(closed, min(50, n))
        val ema25 = calcEma(closed, min(25, n))
        if (c <= ema50) return null

        val c14 = closed[n - 15].close
        val c30 = closed[n - 31].close
        if (c14 <= 0.0 || c30 <= 0.0) return null
        val ret14 = (c / c14) - 1.0
        val ret30 = (c / c30) - 1.0
        if (ret14 <= 0.0 || ret30 <= 0.0) return null

        var hi30 = Double.NEGATIVE_INFINITY
        for (i in max(0, n - 30) until n) {
            if (closed[i].high > hi30) hi30 = closed[i].high
        }
        if (!hi30.isFinite() || hi30 <= 0.0 || ((c / hi30) - 1.0) <= -0.15) return null
        if (fundingBps8h.isFinite() && abs(fundingBps8h) > 15.0) return null

        val vol20 = calcReturnStd(closed, 20).coerceAtLeast(0.015)
        val vol30 = calcReturnStd(closed, 30).coerceAtLeast(0.015)
        val vol20Ann = vol20 * sqrt(365.0)
        val score = 0.5 * (ret14 / vol20) + 0.5 * (ret30 / vol30)
        if (!score.isFinite()) return null

        return SpotCoinCandidate(
            symbol = symbol,
            score = score,
            vol20Ann = vol20Ann,
            lastClose = c,
            limitPrice = c * 0.985,
            ema25_1d = ema25,
            closedBelowEma25 = c < ema25,
            passesVolCap = vol20Ann < 1.60
        )
    }

    fun isClosedBelowEma25_1d(candles1d: List<Candle>, nowMs: Long = System.currentTimeMillis()): Boolean {
        val closed = extractCompletedBars(candles1d, 86_400_000L, nowMs)
        if (closed.size < 26) return false
        val c = closed.last().close
        if (!c.isFinite() || c <= 0.0) return false
        val ema25 = calcEma(closed, 25)
        return c < ema25
    }

    /** Close above EMA50_1D; null when the coin has fewer than 35 closed daily candles. */
    fun isClosedAboveEma50_1d(candles1d: List<Candle>, nowMs: Long = System.currentTimeMillis()): Boolean? {
        val closed = extractCompletedBars(candles1d, 86_400_000L, nowMs)
        if (closed.size < 35) return null
        val c = closed.last().close
        if (!c.isFinite() || c <= 0.0) return null
        return c > calcEma(closed, 50)
    }

    /**
     * v28.16: a coin that S1 may short although BTC is above EMA50: its last closed day is not above its own EMA50
     * and over 30 days it did not do better than BTC. null = too few daily candles, or the last day is missing.
     */
    fun isWeakAgainstBtc(candles1d: List<Candle>, btc1d: List<Candle>, nowMs: Long = System.currentTimeMillis()): Boolean? {
        val coin = extractCompletedBars(candles1d, 86_400_000L, nowMs)
        val btc = extractCompletedBars(btc1d, 86_400_000L, nowMs)
        if (coin.size < 51 || btc.size <= S1_WEAK_DAYS || abs(coin.last().time - btc.last().time) >= 86_400_000L) return null
        val c = coin.last().close; val c30 = coin[coin.size - 1 - S1_WEAK_DAYS].close
        val b = btc.last().close; val b30 = btc[btc.size - 1 - S1_WEAK_DAYS].close
        if (listOf(c, c30, b, b30).any { !it.isFinite() || it <= 0.0 }) return null
        return c <= calcEma(coin.takeLast(150), 50) && c / c30 <= b / b30
    }

    /**
     * v28.11 (careful profile only): no new Turtle-C4 longs while more than 60% of the Top-30 alts already trade
     * above their EMA50_1D. Inside the C4 phase those entries were weaker, not losing: 2021-2026 average there was
     * +0.38R against +1.70R otherwise, and C4 drawdown fell from 31R to 15R without them. pct < 0 means "unknown" and never blocks.
     */
    fun isC4BreadthOverheated(altsAboveEma50Pct: Double): Boolean = altsAboveEma50Pct > C4_MAX_ALT_BREADTH_PCT

    fun scoreVolRs1d(candles1d: List<Candle>, nowMs: Long = System.currentTimeMillis()): Double? =
        scoreCleanCPro1d("COIN", candles1d, 0.0, nowMs)?.takeIf { it.passesVolCap }?.score

    fun computeM3MarketState(btc1h: List<Candle>, nowMs: Long = System.currentTimeMillis()): M3MarketState {
        val closed = extractCompletedBars(btc1h, 3_600_000L, nowMs)
        val ctx = detectBtcContext(closed)
        val erStr = String.format(Locale.US, "%.2f", ctx.er72)
        val lbl = when {
            ctx.m3State == "BULL" -> "🟢 1H Імпульс BTC ВГОРУ (ER72=$erStr)"
            ctx.m3State == "BEAR" -> "🔴 1H Імпульс BTC ВНИЗ (ER72=$erStr)"
            ctx.bull -> "⚖️ 1H Боковик вище EMA50/200 (ER72=$erStr)"
            else -> "⚖️ 1H Боковик / Консолідація (ER72=$erStr)"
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

    private fun evaluateS1Short(
        symbol: String,
        closed4h: List<Candle>,
        close1h: Double,
        livePrice: Double,
        atrPct1h: Double,
        btcCtx: BtcContext,
        nowMs: Long,
        onRawS1Breakdown: (() -> Unit)? = null
    ): EngineCandidate? {
        if (symbol == "BTCUSDT") return null
        if (closed4h.size < 25) return null
        if (btcCtx.bull) return null
        if (atrPct1h > 0.032 || atrPct1h < 0.0035) return null

        val last4 = closed4h.last()
        val barCloseTs = last4.time + 14_400_000L
        // Freshness window: <= 90 minutes (5,400,000 ms) after 4H breakout bar close
        if (nowMs - barCloseTs > 5_400_000L || nowMs < barCloseTs - 5_000L) return null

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
        if (sqzBeforeBreakout < S1_MIN_SQUEEZE_BARS) return null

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
        val rng4 = max(last4.high - last4.low, MIN_PRICE)
        val br4 = abs(c4 - o4) / rng4
        if (br4 < 0.50) return null

        val prev12 = closed4h.dropLast(1).takeLast(12)
        val donLo12 = prev12.minOfOrNull { it.low } ?: last4.low
        if (!(c4 < o4 && c4 < donLo12 && c4 < e50)) return null

        onRawS1Breakdown?.invoke()

        val rsi4h = calcRsiWilder(closed4h, 14)
        val distE50Pct = ((c4 / max(e50, MIN_PRICE)) - 1.0) * 100.0
        if (rsi4h < 30.0 || distE50Pct <= -10.0) return null

        val slDist = (a14 * 1.45).coerceIn(close1h * 0.0130, close1h * 0.0360)
        if (livePrice < c4 - slDist * 0.85) return null
        if (livePrice >= c4 + slDist) return null

        val entryPx = livePrice
        // Anchor structural SL strictly to 4H breakout close (c4 + 1.45*ATR4H), never drifting below breakout level
        val slPrice = c4 + slDist
        val effSlDist = abs(slPrice - entryPx).coerceAtLeast(entryPx * 0.008)
        val tpPrice = max(entryPx * 0.05, entryPx - effSlDist * 6.0)

        val rank = 100.0 + h4VolZ + sqzBeforeBreakout * 0.20
        val prob = (0.65 + (h4VolZ - 1.2) * 0.05 + sqzBeforeBreakout * 0.012).coerceIn(0.62, 0.92)
        val evR = (0.28 + (h4VolZ - 1.2) * 0.05 + sqzBeforeBreakout * 0.012).coerceIn(0.20, 0.75)

        return EngineCandidate(
            strategy = "S1_SHORT",
            direction = "SHORT",
            entryPx = entryPx,
            isMarket = true,
            slPrice = slPrice,
            slDist = effSlDist,
            tpPrice = tpPrice,
            tpReason = "🎯 TP 6.0R (Maker 0%) + Трейл 2.6 ATR1H",
            slReason = "4H Squeeze SL (1.45 ATR4H • ${sqzBeforeBreakout}×4H)",
            maxHoldHours = 240,
            rankScore = rank,
            aiProb = prob,
            expectedEvR = evR,
            setupRiskMult = 1.0,
            setupRiskTag = ""
        )
    }

    private fun evaluateTurtleC4Long(
        symbol: String,
        closed4h: List<Candle>,
        livePrice: Double,
        dynamicTop10Ranks: Map<String, Int>,
        nowMs: Long,
        holdHours: Int,
        trailBars: Int
    ): EngineCandidate? {
        val topRank = dynamicTop10Ranks[symbol] ?: return null
        val n4 = closed4h.size
        if (n4 < 65) return null

        val confirmBar = closed4h[n4 - 1]
        val breakoutBar = closed4h[n4 - 2]
        val confCloseTs = confirmBar.time + 14_400_000L
        if (nowMs - confCloseTs > 5_400_000L || nowMs < confCloseTs - 5_000L) return null
        if (confirmBar.time - breakoutBar.time > 21_600_000L) return null
        if (confirmBar.close <= breakoutBar.close) return null

        val boIdx = n4 - 2
        val k50 = 2.0 / 51.0
        var e50Bo = closed4h[0].close
        var a14Bo = max(closed4h[0].high - closed4h[0].low, closed4h[0].close * 0.008)
        for (idx in 1..boIdx) {
            val b = closed4h[idx]
            val prevC = closed4h[idx - 1].close
            e50Bo = b.close * k50 + e50Bo * (1.0 - k50)
            val tr4 = max(b.high - b.low, max(abs(b.high - prevC), abs(b.low - prevC)))
            a14Bo = (a14Bo * 13.0 + tr4) / 14.0
        }

        val donStart = max(0, boIdx - 42)
        var hi42 = Double.NEGATIVE_INFINITY
        for (j in donStart until boIdx) {
            if (closed4h[j].high > hi42) hi42 = closed4h[j].high
        }

        val vStart = max(0, boIdx - 20)
        val vCnt = (boIdx - vStart).coerceAtLeast(1)
        var sumTv = 0.0
        for (j in vStart until boIdx) sumTv += closed4h[j].volume * closed4h[j].close
        val meanTv = sumTv / vCnt.toDouble()
        var varTv = 0.0
        for (j in vStart until boIdx) {
            val d = closed4h[j].volume * closed4h[j].close - meanTv
            varTv += d * d
        }
        val stdTv = max(sqrt(varTv / vCnt.toDouble()), 1e-9)
        val boTv = breakoutBar.volume * breakoutBar.close
        val vzBo = ((boTv - meanTv) / stdTv).coerceIn(-3.0, 6.0)

        val cBo = breakoutBar.close
        if (!(cBo > hi42 && cBo > e50Bo && vzBo >= 0.80)) return null

        val refPx = if (confirmBar.open > 0.0) confirmBar.open else cBo
        val slFrac = (2.0 * a14Bo / max(cBo, MIN_PRICE)).coerceIn(0.018, 0.070)
        val slPrice = max(refPx * 0.05, refPx * (1.0 - slFrac))
        if (livePrice <= slPrice) return null
        if (livePrice > refPx * (1.0 + slFrac * 0.85)) return null

        val slDist = abs(livePrice - slPrice).coerceAtLeast(livePrice * 0.008)
        val rank = 100.0 - (topRank * 2.0) + vzBo

        return EngineCandidate(
            strategy = "TURTLE_C4",
            direction = "LONG",
            entryPx = livePrice,
            isMarket = true,
            slPrice = slPrice,
            slDist = slDist,
            tpPrice = 0.0,
            tpReason = "🐢 БЕЗ ФІКС. TP • BE @ +2.0R • Трейл ${c4TrailText(trailBars)}",
            slReason = "C4: 2.0×ATR14(4H) = ${String.format(Locale.US, "%.2f", slFrac * 100.0)}% (CONFIRM_4H)",
            maxHoldHours = holdHours,
            rankScore = rank,
            aiProb = 0.68,
            expectedEvR = 0.95,
            setupRiskMult = 1.0,
            setupRiskTag = ""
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
        activeBaton: String = "USDT_SHIELD",
        macroRegime: MarketRegimeSnapshot? = null,
        btcLivePrice: Double = 0.0,
        dynamicTop10Ranks: Map<String, Int> = emptyMap(),
        onRawS1Breakdown: (() -> Unit)? = null,
        nowMs: Long = System.currentTimeMillis(),
        btcAtr1dPct: Double = 0.0,
        c4TrailBars: Int = C4_TRAIL_BARS,
        /** v28.16: given in the C4 phase when S1 may short weak coins; asked only if the coin has an S1 signal. */
        weakCoin: (() -> Boolean)? = null
    ): SignalRecord? {
        if (activeBaton != "S1_SHORT" && activeBaton != "TURTLE_C4") return null
        val normSym = symbol.trim().uppercase(Locale.US).replace("_", "")
        if (AssetFilter.isExcludedForTrading(normSym, allowBtc = (activeBaton == "TURTLE_C4"))) return null

        val closed1h = extractCompletedBars(candles1h, 3_600_000L, nowMs)
        val closed4h = extractCompletedBars(candles4h, 14_400_000L, nowMs)
        val closedBtc = extractCompletedBars(btc1h, 3_600_000L, nowMs)
        if (closed1h.size < 60) return null

        val last = closed1h.last()
        val close = last.close
        if (!close.isFinite() || close <= 0.0) return null
        val livePrice = ticker?.lastPrice?.takeIf { it.isFinite() && it > 0.0 } ?: candles1h.last().close

        val atr1h = calcAtr(closed1h, 14).coerceAtLeast(close * 0.004)
        // v28.15: the floor used to be 1e-6, so a coin below 0.000001 USDT looked too calm for S1 and was never traded
        val altAtrPct = atr1h / max(close, MIN_PRICE)
        val session = detectCurrentSession(nowMs)
        val btcCtx = detectBtcContext(closedBtc)

        val fundCycleH = (ticker?.fundingCycleHours ?: 8).coerceIn(1, 24)
        val normFundingBps8h = (ticker?.fundingRate ?: 0.0) * 10_000.0 * (8.0 / fundCycleH.toDouble())

        val s1Weak = activeBaton == "TURTLE_C4" && weakCoin != null && normSym != "BTCUSDT"
        val c4HoldHours = if (settings.declineRulesEnabled) C4_HOLD_HOURS_DECLINE else C4_HOLD_HOURS
        val picked = when (activeBaton) {
            "S1_SHORT" -> evaluateS1Short(normSym, closed4h, close, livePrice, altAtrPct, btcCtx, nowMs, onRawS1Breakdown)
            "TURTLE_C4" -> evaluateTurtleC4Long(normSym, closed4h, livePrice, dynamicTop10Ranks, nowMs, c4HoldHours, c4TrailBars)
                ?: if (s1Weak) evaluateS1Short(normSym, closed4h, close, livePrice, altAtrPct, btcCtx, nowMs, onRawS1Breakdown)?.takeIf { weakCoin?.invoke() == true } else null
            else -> null
        } ?: return null

        val btcClose = closedBtc.lastOrNull()?.close ?: 1.0
        val btcFormingOpen = if (btc1h.size > closedBtc.size && btc1h.last().open > 0.0) btc1h.last().open else btcClose
        val btcLiveIntraRet = if (btcLivePrice > 0.0 && btcFormingOpen > 0.0) ln(btcLivePrice / btcFormingOpen) else 0.0
        val btcMetrics = computeBtcCorrelationMetrics(closed1h, closedBtc, altAtrPct, btcLiveIntraRet)

        val engState = engineStates[picked.strategy] ?: EngineRiskState(picked.strategy)
        // Intentional v28.10 design (6y verified): DD-Brake stays OFF (avoids double-cutting with 3-SL Guard; -15R alarm stays ON),
        // flat risk per strategy (default S1 3.0%, C4 2.0%) + Engine 3-SL Guard (x0.50) + Storm Shield (Vol20 >= 65%) provide capital protection.
        val isC4 = picked.strategy == "TURTLE_C4"
        val calmMult = if (isC4 && settings.c4CalmRiskEnabled) RiskManager.c4CalmMult(btcAtr1dPct) else 1.0
        val profileMult = (if (settings.safeProfileEnabled && isC4) 0.5 else 1.0) * calmMult
        val profileTag = listOfNotNull(
            if (settings.safeProfileEnabled && isC4) "Обережний ×0.50" else null,
            if (calmMult != 1.0) "ATR BTC ${String.format(Locale.US, "%.1f%% ×%.2f", btcAtr1dPct, calmMult)}" else null
        ).joinToString(" • ")
        // v28.14: the first trailing level of S1 is known at the entry. It used to replace the stop a minute after the message,
        // and with stops that are not moved at night the exchange would have kept the old one until the morning.
        val entryTrail = if (picked.strategy == "S1_SHORT" && settings.trailingStopEnabled) {
            TradeReplay.entryAtrTrail(closed1h, picked.entryPx, picked.slPrice, isLong = false, mult = 2.6)
        } else 0.0
        val effSettingsForRisk = settings.copy(useMarketEntry = true, ddBrakeEnabled = false, engine3SlGuardEnabled = true)
        val riskPlan = RiskManager.calculate(
            direction = picked.direction,
            entryPrice = picked.entryPx,
            tpPrice = if (picked.tpPrice > 0.0) picked.tpPrice else (picked.entryPx + picked.slDist * 4.5),
            slPrice = picked.slPrice,
            aiProb = picked.aiProb,
            expectedEvR = picked.expectedEvR,
            settings = effSettingsForRisk,
            ddBrake = ddBrake,
            engineState = engState,
            strategy = picked.strategy,
            marketRegime = activeBaton,
            setupRiskMult = profileMult,
            setupRiskTag = profileTag,
            symbol = normSym
        )

        val isLong = picked.direction == "LONG"
        val bePx = if (isLong) picked.entryPx * 1.0010 else picked.entryPx * 0.9990
        val noteTxt = if (picked.strategy == "TURTLE_C4") {
            "🐢 Turtle-Bull C4 PRO-3 • CONFIRM_4H • BE @ +2.0R • Трейл ${c4TrailText(c4TrailBars)} (до ${picked.maxHoldHours / 24}д)"
        } else {
            "📉 S1 SHORT PRO-3 • ${if (s1Weak) "слабка монета при BTC > EMA50 • " else ""}TP 6.0R (Maker 0%) + Трейл 2.6 ATR1H"
        }

        return SignalRecord(
            id = "${normSym}_${picked.strategy}_${nowMs}",
            symbol = normSym,
            mexcSymbol = mexcSymbol,
            exchange = ExchangeConfig.normalize(settings.exchange),
            strategy = picked.strategy,
            direction = picked.direction,
            session = session,
            marketRegime = activeBaton,
            aiProb = picked.aiProb,
            expectedEvR = picked.expectedEvR,
            entryPrice = livePrice,
            makerEntryPrice = picked.entryPx,
            tpPrice = picked.tpPrice,
            slPrice = picked.slPrice,
            tpReason = picked.tpReason,
            slReason = picked.slReason,
            breakevenPrice = bePx,
            activeSlPrice = if (entryTrail > 0.0) entryTrail else picked.slPrice,
            trailingSlActive = entryTrail > 0.0,
            trailingSlReason = if (entryTrail > 0.0) "S1 2.6 ATR" else "",
            trailingSlUpdatedAt = if (entryTrail > 0.0) nowMs else 0L,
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
            setupRiskMult = profileMult,
            setupRiskTag = profileTag,
            targetRr = if (picked.strategy == "S1_SHORT") 6.0 else 4.5,
            maxHoldHours = picked.maxHoldHours,
            marketEntry = true,
            makerFilled = true,
            makerFilledAt = nowMs,
            entryTimingStatus = "PLACE_NOW",
            entryTimingLabel = "⚡ РИНКОВИЙ ВХІД ЗАРАЗ (${ExchangeConfig.takerFeeLabel(settings.exchange, normSym)} Taker)",
            entryTimingScore = 96,
            status = "TRACKING",
            note = noteTxt
        )
    }

    fun rankScore(signal: SignalRecord): Double = signal.structuralConfluence

    fun exportExperienceBundle(journal: SignalJournal, settings: AppSettings, state: JSONObject? = null): String = synchronized(lock) {
        JSONObject().apply {
            put("bundleVersion", "v${BuildConfig.VERSION_NAME}_PRO3")
            put("exportedAt", System.currentTimeMillis())
            if (state != null) put("state", state)
            put("stats", journal.getSummaryStats(settings))
            put("journal", journal.toJsonArray())
        }.toString(2)
    }

    fun importExperienceBundle(rawJson: String, merge: Boolean, journal: SignalJournal): String = synchronized(lock) {
        val root = JSONObject(rawJson)
        val jArr = root.optJSONArray("journal")
        // "Replace" with a foreign or empty file used to wipe the whole journal
        if (jArr == null || jArr.length() == 0) return@synchronized "У файлі немає записів журналу. Поточний журнал не змінено."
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
            val rA = ln(closedAlt[i].close.coerceAtLeast(MIN_PRICE) / closedAlt[i - 1].close.coerceAtLeast(MIN_PRICE))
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

        val alt24 = ln(closedAlt.last().close.coerceAtLeast(MIN_PRICE) / closedAlt[max(0, closedAlt.size - 25)].close.coerceAtLeast(MIN_PRICE))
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

    private fun calcEmaSeries(candles: List<Candle>, period: Int): DoubleArray {
        val n = candles.size
        val out = DoubleArray(n)
        if (n == 0) return out
        val k = 2.0 / (period + 1).toDouble()
        var ema = candles[0].close
        out[0] = ema
        for (i in 1 until n) {
            ema = candles[i].close * k + ema * (1.0 - k)
            out[i] = ema
        }
        return out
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

    private fun calcReturnStd(candles: List<Candle>, window: Int): Double {
        val n = candles.size
        val w = min(window, n - 1)
        if (w < 2) return 0.02
        val rets = DoubleArray(w)
        for (i in 0 until w) {
            val p1 = candles[n - w + i].close
            val p0 = candles[n - w - 1 + i].close.coerceAtLeast(MIN_PRICE)
            rets[i] = (p1 / p0) - 1.0
        }
        val mean = rets.average()
        var varSum = 0.0
        for (x in rets) {
            val d = x - mean
            varSum += d * d
        }
        return sqrt(varSum / max(1, w - 1).toDouble())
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

    private fun fmtShortPrice(p: Double): String = when {
        p >= 1000.0 -> String.format(Locale.US, "%.1f", p)
        p >= 1.0 -> String.format(Locale.US, "%.3f", p)
        else -> PriceFmt.fmt(p)
    }
}
