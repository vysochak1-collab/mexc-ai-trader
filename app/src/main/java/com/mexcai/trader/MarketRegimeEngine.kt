package com.mexcai.trader

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class MarketRegimeSnapshot(
    val regime: String,           // TREND_CLEAN, RANGE_CHOP, CALM_DRIFT, STORM_PANIC
    val labelUk: String,          // 📈 ТРЕНД, 📦 БОКОВИК, 🍃 СПОКІЙНИЙ, ⛈️ ШТОРМ
    val autoProfileLabel: String, // ГІБРИД 1:3, P_S86, CALM 1:2.2, ЗАХИСТ P_S86
    val s2Mode: String,           // SWING_FULL, SWING_CALM, P_S86
    val efficiencyRatio24: Double,
    val volRatio: Double,
    val btcRet6hPct: Double,
    val altBreadth: Double,
    val thresholdBoost: Double,
    val riskMult: Double,
    val maxLevCap: Int,
    val maxSlotsCap: Int,
    val reason: String,
    val updatedAt: Long = System.currentTimeMillis()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("regime", regime)
        put("labelUk", labelUk)
        put("autoProfileLabel", autoProfileLabel)
        put("s2Mode", s2Mode)
        put("efficiencyRatio24", efficiencyRatio24)
        put("volRatio", volRatio)
        put("btcRet6hPct", btcRet6hPct)
        put("altBreadth", altBreadth)
        put("thresholdBoost", thresholdBoost)
        put("riskMult", riskMult)
        put("maxLevCap", maxLevCap)
        put("maxSlotsCap", maxSlotsCap)
        put("reason", reason)
        put("updatedAt", updatedAt)
    }

    companion object {
        fun defaultWaiting(): MarketRegimeSnapshot = MarketRegimeSnapshot(
            regime = "RANGE_CHOP",
            labelUk = "📦 БОКОВИК",
            autoProfileLabel = "P_S86",
            s2Mode = "P_S86",
            efficiencyRatio24 = 0.20,
            volRatio = 1.0,
            btcRet6hPct = 0.0,
            altBreadth = 0.50,
            thresholdBoost = 0.0,
            riskMult = 1.0,
            maxLevCap = 50,
            maxSlotsCap = 12,
            reason = "Очікування першого скану BTC"
        )

        fun shortBadge(regime: String): String = when (regime) {
            "S1_SHORT" -> "🐻 ВЕДМЕЖА ФАЗА"
            "TURTLE_C4" -> "🐂 РАННЯ БИЧКА"
            "BULL_TREND" -> "🐂 БИК-ТРЕНД"
            "BEAR_TREND" -> "🐻 ВЕДМІДЬ"
            "SQUEEZE_TRANSITION" -> "🧲 СТИСНЕННЯ"
            "TREND_CLEAN" -> "📈 ТРЕНД"
            "CALM_DRIFT" -> "🍃 СПОКІЙНИЙ"
            "STORM_PANIC" -> "⛈️ ШТОРМ"
            else -> "📦 БОКОВИК"
        }
    }
}

/**
 * Zero-Leak Causal AI Market Regime Detector:
 * Analyzes COMPLETED 1H BTC candles + Altcoin Breadth using Kaufman Efficiency Ratio (ER_24h),
 * Parkinson Volatility Expansion Ratio, EMA20/50 trend separation, and 6H shock magnitude.
 * Automatically selects optimal execution profile:
 *   - TREND_CLEAN  -> Full Hybrid (S2 = 1:3..1:4 Swing 120h, S1/S4 = P_S86 48h)
 *   - CALM_DRIFT   -> Gentle Hybrid (S2 = 1:2.2 Swing 72h, S1/S4 = P_S86 48h, risk 0.95x)
 *   - RANGE_CHOP   -> Classic P_S86 for all strategies (48h high-WR mean-reversion)
 *   - STORM_PANIC  -> Defensive P_S86 (threshold +0.04, risk 0.60x, max lev 8x, max slots 4)
 */
object MarketRegimeEngine {

    fun detectMacroRegime(
        closedBtc1h: List<Candle>,
        altBreadth: Double,
        s2TargetRr: Double = 3.0
    ): MarketRegimeSnapshot {
        if (closedBtc1h.size < 48) return MarketRegimeSnapshot.defaultWaiting()

        val n = closedBtc1h.size
        val lastClose = closedBtc1h.last().close
        if (!lastClose.isFinite() || lastClose <= 0.0) return MarketRegimeSnapshot.defaultWaiting()

        // 1) Kaufman Efficiency Ratio over last 24 completed 1H bars: |Net Move| / Path Length
        val er24 = calcEfficiencyRatio(closedBtc1h, 24)
        val er48 = calcEfficiencyRatio(closedBtc1h, min(48, n - 1))
        val erBlend = 0.65 * er24 + 0.35 * er48

        // 2) Parkinson Volatility Ratio: last 12h avg vs last 120h baseline
        val park12 = calcAvgParkinson(closedBtc1h.takeLast(12))
        val parkBase = calcAvgParkinson(closedBtc1h.takeLast(min(120, n))).coerceAtLeast(1e-5)
        val volRatio = (park12 / parkBase).coerceIn(0.3, 4.0)

        // 3) 6H absolute BTC impulse
        val c6Ago = closedBtc1h[max(0, n - 7)].close
        val btcRet6hPct = if (c6Ago > 0.0) ((lastClose - c6Ago) / c6Ago) * 100.0 else 0.0

        // 4) EMA20 vs EMA50 directional separation in ATR units
        val ema20 = calcEma(closedBtc1h, 20)
        val ema50 = calcEma(closedBtc1h, 50)
        val atr14 = calcAtr(closedBtc1h, 14).coerceAtLeast(lastClose * 0.003)
        val emaSepAtr = abs(ema20 - ema50) / atr14

        // 5) Altcoin directional coherence (distance of breadth from neutral 0.50)
        val breadthSkew = abs(altBreadth - 0.50) * 2.0 // 0.0 = 50/50 split, 1.0 = all green/red

        val rrLbl = String.format(Locale.US, "%.1f", s2TargetRr.coerceIn(2.5, 4.5)).replace(".0", "")
        val reason = "ER ${String.format(Locale.US, "%.2f", erBlend)} • Vol ${String.format(Locale.US, "%.2f", volRatio)}x • Ширина ${(altBreadth * 100).toInt()}%"

        // Regime Decision Tree (strictly causal, hysteresis-friendly thresholds)
        return when {
            // 1) STORM / PANIC: extreme volatility spike or sudden 6h shock >= 3.2%
            volRatio >= 1.75 || abs(btcRet6hPct) >= 3.2 -> MarketRegimeSnapshot(
                regime = "STORM_PANIC",
                labelUk = "⛈️ ШТОРМ",
                autoProfileLabel = "ЗАХИСТ P_S86",
                s2Mode = "P_S86",
                efficiencyRatio24 = erBlend,
                volRatio = volRatio,
                btcRet6hPct = btcRet6hPct,
                altBreadth = altBreadth,
                thresholdBoost = 0.085,
                riskMult = 0.50,
                maxLevCap = 6,
                maxSlotsCap = 2,
                reason = "$reason • 6h ${String.format(Locale.US, "%+.1f", btcRet6hPct)}%"
            )

            // 2) CLEAN TREND: directional efficiency high + EMA separation or coherent altcoin breadth
            erBlend >= 0.31 && volRatio in 0.65..1.72 && (emaSepAtr >= 0.70 || breadthSkew >= 0.28) -> MarketRegimeSnapshot(
                regime = "TREND_CLEAN",
                labelUk = "📈 ТРЕНД",
                autoProfileLabel = "ГІБРИД 1:$rrLbl",
                s2Mode = "SWING_FULL",
                efficiencyRatio24 = erBlend,
                volRatio = volRatio,
                btcRet6hPct = btcRet6hPct,
                altBreadth = altBreadth,
                thresholdBoost = 0.0,
                riskMult = 1.00,
                maxLevCap = 50,
                maxSlotsCap = 12,
                reason = "$reason • EMAsep ${String.format(Locale.US, "%.1f", emaSepAtr)}"
            )

            // 3) CALM DRIFT: quiet low-volatility market with mild directional drift
            volRatio <= 0.88 && erBlend >= 0.22 -> MarketRegimeSnapshot(
                regime = "CALM_DRIFT",
                labelUk = "🍃 СПОКІЙНИЙ",
                autoProfileLabel = "CALM 1:2.2",
                s2Mode = "SWING_CALM",
                efficiencyRatio24 = erBlend,
                volRatio = volRatio,
                btcRet6hPct = btcRet6hPct,
                altBreadth = altBreadth,
                thresholdBoost = 0.0,
                riskMult = 0.95,
                maxLevCap = 50,
                maxSlotsCap = 12,
                reason = reason
            )

            // 4) RANGE / CHOP (БОКОВИК): low efficiency / choppy overlap -> P_S86 high-WR mean-reversion
            else -> MarketRegimeSnapshot(
                regime = "RANGE_CHOP",
                labelUk = "📦 БОКОВИК",
                autoProfileLabel = "P_S86",
                s2Mode = "P_S86",
                efficiencyRatio24 = erBlend,
                volRatio = volRatio,
                btcRet6hPct = btcRet6hPct,
                altBreadth = altBreadth,
                thresholdBoost = 0.0,
                riskMult = 1.00,
                maxLevCap = 50,
                maxSlotsCap = 12,
                reason = reason
            )
        }
    }

    /**
     * Coin-level refinement on top of Macro Regime:
     * - If Macro is STORM_PANIC -> ALWAYS keep defensive STORM_PANIC.
     * - If coin itself is experiencing an extreme local volatility spike (>= 2.15x) -> downgrade locally to STORM_PANIC.
     * - If Macro is TREND_CLEAN, but this specific coin is dead sideways (coinER <= 0.19) -> downgrade coin to RANGE_CHOP (P_S86).
     * - If Macro is RANGE_CHOP, but this specific coin has a clean breakout trend (coinER >= 0.42 & calm vol) -> allow CALM 1:2.2!
     */
    fun refineForCoin(
        closedCoin1h: List<Candle>,
        macro: MarketRegimeSnapshot,
        coinParkVolRatio: Double,
        s2TargetRr: Double = 3.0
    ): MarketRegimeSnapshot {
        if (macro.regime == "STORM_PANIC") return macro
        if (closedCoin1h.size < 30) return macro

        val coinEr = calcEfficiencyRatio(closedCoin1h, 24)
        val rrLbl = String.format(Locale.US, "%.1f", s2TargetRr.coerceIn(2.5, 4.5)).replace(".0", "")

        if (coinParkVolRatio >= 2.15) {
            return macro.copy(
                regime = "STORM_PANIC",
                labelUk = "⛈️ ШТОРМ",
                autoProfileLabel = "ЗАХИСТ P_S86",
                s2Mode = "P_S86",
                thresholdBoost = 0.075,
                riskMult = 0.55,
                maxLevCap = 6,
                reason = "Локальний сплеск волатильності (${String.format(Locale.US, "%.2f", coinParkVolRatio)}x)"
            )
        }

        if (macro.regime == "TREND_CLEAN" && coinEr <= 0.19) {
            return macro.copy(
                regime = "RANGE_CHOP",
                labelUk = "📦 БОКОВИК",
                autoProfileLabel = "P_S86",
                s2Mode = "P_S86",
                efficiencyRatio24 = coinEr,
                reason = "Монета в боковику (ER ${String.format(Locale.US, "%.2f", coinEr)})"
            )
        }

        if (macro.regime == "RANGE_CHOP" && coinEr >= 0.42 && coinParkVolRatio in 0.70..1.65) {
            return macro.copy(
                regime = "CALM_DRIFT",
                labelUk = "🍃 СПОКІЙНИЙ",
                autoProfileLabel = "CALM 1:2.2",
                s2Mode = "SWING_CALM",
                efficiencyRatio24 = coinEr,
                reason = "Локальний тренд монети (ER ${String.format(Locale.US, "%.2f", coinEr)})"
            )
        }

        if (macro.regime == "CALM_DRIFT" && coinEr >= 0.44 && coinParkVolRatio in 0.75..1.55) {
            return macro.copy(
                regime = "TREND_CLEAN",
                labelUk = "📈 ТРЕНД",
                autoProfileLabel = "ГІБРИД 1:$rrLbl",
                s2Mode = "SWING_FULL",
                efficiencyRatio24 = coinEr,
                reason = "Чистий тренд монети (ER ${String.format(Locale.US, "%.2f", coinEr)})"
            )
        }

        return macro
    }

    fun calcEfficiencyRatio(candles: List<Candle>, lookback: Int): Double {
        val n = candles.size
        if (n <= lookback || lookback < 2) return 0.25
        val start = n - 1 - lookback
        val netMove = abs(candles.last().close - candles[start].close)
        var pathSum = 0.0
        for (i in (start + 1) until n) {
            pathSum += abs(candles[i].close - candles[i - 1].close)
        }
        return if (pathSum > 1e-12) (netMove / pathSum).coerceIn(0.0, 1.0) else 0.0
    }

    private fun calcAvgParkinson(bars: List<Candle>): Double {
        if (bars.isEmpty()) return 0.005
        var sum = 0.0
        for (c in bars) {
            val r = max(c.high / max(c.low, 1e-9), 1.0001)
            sum += sqrt((ln(r) * ln(r)) / (4.0 * ln(2.0)))
        }
        return sum / bars.size
    }

    private fun calcEma(candles: List<Candle>, period: Int): Double {
        if (candles.isEmpty()) return 0.0
        val k = 2.0 / (period + 1.0)
        var ema = candles.first().close
        for (i in 1 until candles.size) ema = candles[i].close * k + ema * (1.0 - k)
        return ema
    }

    private fun calcAtr(candles: List<Candle>, period: Int): Double {
        if (candles.size < 2) return 0.0
        val start = max(1, candles.size - period)
        var sum = 0.0
        var cnt = 0
        for (i in start until candles.size) {
            val c = candles[i]; val p = candles[i - 1]
            sum += max(c.high - c.low, max(abs(c.high - p.close), abs(c.low - p.close)))
            cnt++
        }
        return if (cnt > 0) sum / cnt else 0.0
    }
}
