package com.mexcai.trader

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

data class EngineRiskState(
    val engine: String,
    val trades: Int = 0,
    val wins: Int = 0,
    val losses: Int = 0,
    val consecLosses: Int = 0,
    val sumR: Double = 0.0,
    val pf: Double = 0.0,
    val wr: Double = 0.0,
    val guard3SlActive: Boolean = false
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("engine", engine)
        put("trades", trades)
        put("wins", wins)
        put("losses", losses)
        put("consecLosses", consecLosses)
        put("sumR", sumR)
        put("pf", pf)
        put("wr", wr)
        put("guard3SlActive", guard3SlActive)
        put("asymMult", RiskManager.engineAsymmetryMult(engine))
    }
}

data class DdBrakeStatus(
    val ddPctFromHwm: Double = 0.0,
    val ddRFromPeak: Double = 0.0,
    val brakeMult: Double = 1.0,
    val brakeLabel: String = "OK (1.0×)",
    val alarm15RActive: Boolean = false
) {
    fun toJson(enabled: Boolean): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("ddPctFromHwm", ddPctFromHwm)
        put("ddRFromPeak", ddRFromPeak)
        put("brakeMult", if (enabled) brakeMult else 1.0)
        put("brakeLabel", if (enabled) brakeLabel else "ВИМКН")
        put("alarm15RActive", alarm15RActive)
    }
}

data class RiskPlan(
    val depositUsdt: Double,
    val riskGrade: String,
    val aiQualityScore: Double,
    val leverage: Int,
    val liqSafeMaxLev: Int,
    val riskPct: Double,
    val riskUsdt: Double,
    val positionSizeUsdt: Double,
    val marginUsdt: Double,
    val positionQty: Double,
    val estProfitUsdt: Double,
    val estLiqPrice: Double,
    val slDistPct: Double,
    val tpDistPct: Double,
    val rrRatio: Double,
    val belowMinNotional: Boolean = false,
    val aiRiskMult: Double = 1.0,
    val aiRiskReason: String = ""
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("depositUsdt", depositUsdt)
        put("riskGrade", riskGrade)
        put("aiQualityScore", aiQualityScore)
        put("leverage", leverage)
        put("liqSafeMaxLev", liqSafeMaxLev)
        put("riskPct", riskPct)
        put("riskUsdt", riskUsdt)
        put("positionSizeUsdt", positionSizeUsdt)
        put("marginUsdt", marginUsdt)
        put("positionQty", positionQty)
        put("estProfitUsdt", estProfitUsdt)
        put("estLiqPrice", estLiqPrice)
        put("slDistPct", slDistPct)
        put("tpDistPct", tpDistPct)
        put("rrRatio", rrRatio)
        put("belowMinNotional", belowMinNotional)
        put("aiRiskMult", aiRiskMult)
        put("aiRiskReason", aiRiskReason)
    }
}

object RiskManager {

    fun engineAsymmetryMult(strategy: String): Double = when (strategy) {
        "S1_SHORT", "S1_4H_SQUEEZE" -> 1.15
        "FLAG_CONT_4H" -> 0.85
        "B2_FLUSH_TOP60" -> 0.85
        "Q2_LONG_BO" -> 0.85
        else -> 1.00
    }

    fun engineShortTag(strategy: String): String = when (strategy) {
        "S1_SHORT", "S1_4H_SQUEEZE" -> "S1"
        "FLAG_CONT_4H" -> "FLAG"
        "B2_FLUSH_TOP60" -> "FLUSH"
        "Q2_LONG_BO" -> "Q2"
        else -> strategy
    }

    fun calculate(
        direction: String,
        entryPrice: Double,
        tpPrice: Double,
        slPrice: Double,
        aiProb: Double,
        expectedEvR: Double,
        settings: AppSettings,
        ddBrake: DdBrakeStatus,
        engineState: EngineRiskState,
        strategy: String
    ): RiskPlan {
        val deposit = settings.depositUsdt.coerceIn(10.0, 10_000_000.0)
        val baseRiskPct = settings.maxRiskPct.coerceIn(0.25, 5.0)
        val maxLevCap = settings.maxLeverage.coerceIn(1, 50)
        val maxMarginFrac = (settings.maxMarginPctPerTrade / 100.0).coerceIn(0.05, 0.50)

        val safeEntry = if (entryPrice.isFinite() && entryPrice > 0.0) entryPrice else 1.0
        val slDistPct = (abs(safeEntry - slPrice) / safeEntry).coerceIn(0.005, 0.35)
        val tpDistPct = (abs(tpPrice - safeEntry) / safeEntry).coerceIn(0.005, 0.50)
        val rrRatio = (tpDistPct / slDistPct).coerceIn(0.5, 10.0)

        val asymMult = engineAsymmetryMult(strategy)
        val brakeMult = if (settings.ddBrakeEnabled) ddBrake.brakeMult.coerceIn(0.50, 1.0) else 1.0
        val guardMult = if (settings.engine3SlGuardEnabled && engineState.guard3SlActive) 0.50 else 1.0
        val totalMult = asymMult * brakeMult * guardMult

        val targetRiskPct = (baseRiskPct * totalMult).coerceIn(0.25, 4.50)
        val mkFee = ExchangeConfig.makerFeeFrac(settings.exchange)
        val tkFee = ExchangeConfig.takerFeeFrac(settings.exchange)
        val totalSlFrac = (slDistPct + mkFee + tkFee).coerceAtLeast(0.008)

        var riskUsdt = deposit * (targetRiskPct / 100.0)
        val liqSafeLev = max(1, floor(0.62 / (slDistPct + 0.004)).toInt())
        val levCap = min(maxLevCap, liqSafeLev).coerceIn(1, 50)
        var leverage = min(levCap, max(4, min(10, levCap)))
        var notionalUsdt = riskUsdt / totalSlFrac
        var marginUsdt = notionalUsdt / leverage.toDouble()
        val maxMarginUsdt = deposit * maxMarginFrac

        if (marginUsdt > maxMarginUsdt && leverage < levCap) {
            leverage = ceil(notionalUsdt / maxMarginUsdt).toInt().coerceIn(leverage, levCap)
            marginUsdt = notionalUsdt / leverage.toDouble()
        }
        if (marginUsdt > maxMarginUsdt) {
            marginUsdt = maxMarginUsdt
            notionalUsdt = marginUsdt * leverage.toDouble()
            riskUsdt = notionalUsdt * totalSlFrac
        }

        val posQty = notionalUsdt / safeEntry
        val realRiskPct = (riskUsdt / deposit) * 100.0
        // Q2*: цілі немає (вільний трейл), тому показуємо історичне СЕРЕДНЄ очікування на угоду, а не бажану ціль
        val estProfitUsdt = when (strategy) {
            "B2_FLUSH_TOP60" -> riskUsdt * 1.8
            "Q2_LONG_BO" -> riskUsdt * expectedEvR.coerceAtLeast(0.0)
            else -> riskUsdt * 3.2
        }
        val liqDist = max(slDistPct * 1.15, (0.94 / leverage.toDouble()) - 0.004)
        val estLiqPrice = if (direction == "LONG") max(0.0, safeEntry * (1.0 - liqDist)) else safeEntry * (1.0 + liqDist)

        val grade = when {
            engineState.guard3SlActive && settings.engine3SlGuardEnabled -> "🛡 3-SL ×0.5"
            strategy == "S1_SHORT" || strategy == "S1_4H_SQUEEZE" -> "A+ S1 SHORT"
            strategy == "FLAG_CONT_4H" -> "A FLAG LONG"
            strategy == "B2_FLUSH_TOP60" -> "A FLUSH 24H"
            strategy == "Q2_LONG_BO" -> "B Q2 LONG"
            else -> "A PRO"
        }

        val reasonParts = ArrayList<String>(3)
        reasonParts.add("${engineShortTag(strategy)} ×${String.format(Locale.US, "%.2f", asymMult)}")
        if (settings.ddBrakeEnabled && brakeMult < 0.99) {
            reasonParts.add("DD-Brake ×${String.format(Locale.US, "%.2f", brakeMult)}")
        }
        if (settings.engine3SlGuardEnabled && engineState.guard3SlActive) {
            reasonParts.add("3-SL Guard ×0.50")
        }

        val quality = ((aiProb - 0.50) / 0.35 + (expectedEvR / 0.80) * 0.25).coerceIn(0.20, 1.0)
        return RiskPlan(
            depositUsdt = deposit,
            riskGrade = grade,
            aiQualityScore = quality,
            leverage = leverage,
            liqSafeMaxLev = liqSafeLev,
            riskPct = realRiskPct,
            riskUsdt = riskUsdt,
            positionSizeUsdt = notionalUsdt,
            marginUsdt = marginUsdt,
            positionQty = posQty,
            estProfitUsdt = estProfitUsdt,
            estLiqPrice = estLiqPrice,
            slDistPct = slDistPct * 100.0,
            tpDistPct = tpDistPct * 100.0,
            rrRatio = rrRatio,
            belowMinNotional = notionalUsdt < 5.0,
            aiRiskMult = totalMult.coerceIn(0.20, 2.0),
            aiRiskReason = reasonParts.joinToString(" • ")
        )
    }

    fun calculateForSignal(
        sig: SignalRecord,
        settings: AppSettings,
        ddBrake: DdBrakeStatus,
        engineState: EngineRiskState
    ): RiskPlan {
        val entry = if (sig.userEntryPrice > 0.0) sig.userEntryPrice else sig.makerEntryPrice
        return calculate(
            direction = sig.direction,
            entryPrice = entry,
            tpPrice = sig.tpPrice,
            slPrice = sig.slPrice,
            aiProb = sig.aiProb,
            expectedEvR = sig.expectedEvR,
            settings = settings,
            ddBrake = ddBrake,
            engineState = engineState,
            strategy = sig.strategy
        )
    }
}
