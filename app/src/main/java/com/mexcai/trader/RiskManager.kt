package com.mexcai.trader

import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class AiRiskProfile(
    val dataReady: Boolean = false,
    val closedTrades: Int = 0,
    val minTradesRequired: Int = 30,
    val livePf: Double = 0.0,
    val liveWr: Double = 0.0,
    val liveSumR: Double = 0.0,
    val readinessScore: Double = 0.0,
    val recoveryStreak: Int = 0,
    val recoveryActive: Boolean = false,
    val strategyEdgeMult: Double = 1.0,
    val sessionEdgeMult: Double = 1.0,
    val exchangeEdgeMult: Double = 1.0
) {
    fun toJson(settings: AppSettings): JSONObject = JSONObject().apply {
        put("enabled", settings.aiAutoRiskScaleEnabled)
        put("ready", dataReady)
        put("closedTrades", closedTrades)
        put("minTrades", minTradesRequired)
        put("livePf", livePf)
        put("liveWr", liveWr)
        put("liveSumR", liveSumR)
        put("readinessScore", readinessScore)
        put("maxCapPct", settings.aiAutoRiskMaxPct.coerceIn(1.0, 3.0))
        put("recoveryEnabled", settings.recovery2xEnabled)
        put("recoveryActive", recoveryActive)
        put("recoveryStreak", recoveryStreak)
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

    fun calculate(
        direction: String,
        entryPrice: Double,
        tpPrice: Double,
        slPrice: Double,
        aiProb: Double,
        expectedEvR: Double,
        btcCorr24: Double,
        btcImpulse1h: Double,
        parkinsonVolRatio: Double,
        session: String,
        settings: AppSettings,
        ddShieldActive: Boolean,
        openSlots: Int,
        regimeRiskMult: Double = 1.0,
        regimeMaxLevCap: Int = 50,
        btcBeta24: Double = 1.0,
        btcBetaDown: Double = 1.2,
        structuralConfluence: Double = 0.0,
        aiProfile: AiRiskProfile = AiRiskProfile(),
        strategy: String = ""
    ): RiskPlan {
        val deposit = settings.depositUsdt.coerceIn(10.0, 10_000_000.0)
        val baseMaxRiskPct = settings.maxRiskPct.coerceIn(0.25, 5.0)
        val autoCeilingPct = settings.aiAutoRiskMaxPct.coerceIn(1.0, 3.0)
        val maxLevCap = settings.maxLeverage.coerceIn(1, 50)
        val maxMarginFrac = (settings.maxMarginPctPerTrade / 100.0).coerceIn(0.05, 0.50)

        val safeEntry = if (entryPrice.isFinite() && entryPrice > 0.0) entryPrice else 1.0
        val slDistPct = (abs(safeEntry - slPrice) / safeEntry).coerceIn(0.004, 0.35)
        val tpDistPct = (abs(tpPrice - safeEntry) / safeEntry).coerceIn(0.002, 0.50)
        val rrRatio = (tpDistPct / slDistPct).coerceIn(0.1, 10.0)

        val probFactor = ((aiProb - 0.50) / 0.35).coerceIn(0.0, 1.0)
        val evFactor = ((expectedEvR + 0.05) / 0.45).coerceIn(0.0, 1.0)
        val confFactor = (structuralConfluence / 1.5).coerceIn(-0.15, 0.12)
        val safePark = parkinsonVolRatio.coerceIn(0.4, 3.5)
        val volPenalty = if (safePark > 1.55) ((safePark - 1.55) * 0.26).coerceIn(0.0, 0.35) else 0.0
        val btcPenalty = if (btcCorr24 >= 0.50 && abs(btcImpulse1h) >= 0.80) 0.14 else 0.0
        val sessAdj = when (session) {
            "NY_PM" -> 0.06
            "ASIA" -> 0.05
            "NY_OPEN" -> -0.08
            else -> 0.0
        }
        val quality = (0.52 * probFactor + 0.42 * evFactor + confFactor + sessAdj - volPenalty - btcPenalty).coerceIn(0.10, 1.0)

        val grade = when {
            (quality >= 0.72 || (aiProb >= 0.70 && expectedEvR >= 0.15)) && !ddShieldActive -> "A+ SNIPER"
            quality >= 0.54 && !ddShieldActive -> "A PRIME"
            quality >= 0.32 -> "B STANDARD"
            else -> "C DEFENSIVE"
        }

        // v26.9 Flat Disciplined Risk during calibration (< 100 live trades):
        // Avoids inflating A+/A PRIME to 2.5%-3.0% before live grade edge is statistically proven
        val isP4V280 = strategy == "S1_4H_SQUEEZE" || strategy == "T1_96H_NO_BEAR" || strategy == "T1_96H_CLEAN"
        if (isP4V280) {
            val ddActiveP4 = ddShieldActive && settings.ddShieldEnabled
            val flatRiskPct = (if (ddActiveP4) baseMaxRiskPct * 0.75 else baseMaxRiskPct).coerceIn(0.25, 3.5)
            val mkFeeP4 = ExchangeConfig.makerFeeFrac(settings.exchange)
            val tkFeeP4 = ExchangeConfig.takerFeeFrac(settings.exchange)
            val totalSlFracP4 = (slDistPct + mkFeeP4 + tkFeeP4).coerceAtLeast(0.008)
            var riskUsdtP4 = deposit * (flatRiskPct / 100.0)
            val liqSafeLevP4 = max(1, floor(0.60 / (slDistPct + 0.004)).toInt())
            val levCapP4 = min(maxLevCap, liqSafeLevP4).coerceIn(1, 50)
            var leverageP4 = min(levCapP4, max(4, min(10, levCapP4)))
            var notionalP4 = riskUsdtP4 / totalSlFracP4
            var marginP4 = notionalP4 / leverageP4.toDouble()
            val maxMarginP4 = deposit * maxMarginFrac
            if (marginP4 > maxMarginP4 && leverageP4 < levCapP4) {
                leverageP4 = kotlin.math.ceil(notionalP4 / maxMarginP4).toInt().coerceIn(leverageP4, levCapP4)
                marginP4 = notionalP4 / leverageP4.toDouble()
            }
            if (marginP4 > maxMarginP4) {
                marginP4 = maxMarginP4
                notionalP4 = marginP4 * leverageP4.toDouble()
                riskUsdtP4 = notionalP4 * totalSlFracP4
            }
            val posQtyP4 = notionalP4 / safeEntry
            val realRiskPctP4 = (riskUsdtP4 / deposit) * 100.0
            val estProfitP4 = riskUsdtP4 * 3.2
            val liqDistP4 = max(slDistPct * 1.15, (0.94 / leverageP4.toDouble()) - 0.004)
            val estLiqP4 = if (direction == "LONG") max(0.0, safeEntry * (1.0 - liqDistP4)) else safeEntry * (1.0 + liqDistP4)
            val gradeP4 = if (strategy == "T1_96H_NO_BEAR") "A+ P4 TREND" else "A P4 SQUEEZE"
            val rLblP4 = if (ddActiveP4) "P4 Місяч. ×0.75 DD" else "P4 Місяч. ${String.format(Locale.US, "%.2f", flatRiskPct)}%"
            return RiskPlan(
                depositUsdt = deposit,
                riskGrade = gradeP4,
                aiQualityScore = quality,
                leverage = leverageP4,
                liqSafeMaxLev = liqSafeLevP4,
                riskPct = realRiskPctP4,
                riskUsdt = riskUsdtP4,
                positionSizeUsdt = notionalP4,
                marginUsdt = marginP4,
                positionQty = posQtyP4,
                estProfitUsdt = estProfitP4,
                estLiqPrice = estLiqP4,
                slDistPct = slDistPct * 100.0,
                tpDistPct = tpDistPct * 100.0,
                rrRatio = rrRatio,
                belowMinNotional = notionalP4 < 5.0,
                aiRiskMult = 1.0,
                aiRiskReason = rLblP4
            )
        }

        val gradeCalibrated = aiProfile.closedTrades >= 100 && aiProfile.livePf >= 1.20
        val minRiskPct = if (gradeCalibrated) baseMaxRiskPct * 0.50 else baseMaxRiskPct * 0.78
        var targetRiskPct = if (gradeCalibrated) {
            minRiskPct + (baseMaxRiskPct - minRiskPct) * quality
        } else {
            baseMaxRiskPct * 0.90
        }

        val gradeMult = if (gradeCalibrated) {
            when (grade) {
                "A+ SNIPER" -> 1.10
                "A PRIME" -> 1.03
                "B STANDARD" -> 0.95
                else -> 0.50
            }
        } else {
            when (grade) {
                "C DEFENSIVE" -> 0.55
                else -> 1.00
            }
        }
        targetRiskPct *= gradeMult

        var aiRiskMult = gradeMult
        val reasonParts = ArrayList<String>(3)
        if (grade == "C DEFENSIVE") reasonParts.add("C-грейд 0.55x")

        val isStorm = regimeRiskMult <= 0.60
        val ddActiveNow = ddShieldActive && settings.ddShieldEnabled
        var effCapPct = baseMaxRiskPct

        if (settings.aiAutoRiskScaleEnabled && aiProfile.dataReady && !ddActiveNow && !isStorm && grade != "C DEFENSIVE") {
            val structBonus = (1.0 + structuralConfluence.coerceIn(-0.2, 1.2) * 0.10)
            val individualEdge = (
                aiProfile.strategyEdgeMult *
                    aiProfile.sessionEdgeMult *
                    aiProfile.exchangeEdgeMult *
                    structBonus
                ).coerceIn(0.65, 1.65)

            val gradeCeiling = when (grade) {
                "A+ SNIPER" -> min(autoCeilingPct, 2.75)
                "A PRIME" -> min(autoCeilingPct, 2.35)
                else -> min(autoCeilingPct, 2.00)
            }
            effCapPct = max(baseMaxRiskPct, gradeCeiling)

            val scaleBoost = 1.0 + aiProfile.readinessScore * ((individualEdge - 0.85) * 0.85 + quality * 0.38)
            val safeBoost = scaleBoost.coerceIn(0.75, 1.65)
            targetRiskPct *= safeBoost
            aiRiskMult *= safeBoost
            val pctTag = String.format(Locale.US, "%+.0f%%", (safeBoost - 1.0) * 100.0)
            reasonParts.add("🤖 ШІ $pctTag (PF ${String.format(Locale.US, "%.2f", aiProfile.livePf)})")
        }

        if (settings.recovery2xEnabled && gradeCalibrated && aiProfile.recoveryActive && grade.startsWith("A") && !ddActiveNow && !isStorm) {
            targetRiskPct *= 2.0
            aiRiskMult *= 2.0
            effCapPct = max(effCapPct, min(3.0, max(baseMaxRiskPct * 2.0, autoCeilingPct)))
            reasonParts.add("🔥 Rec 2x (${aiProfile.recoveryStreak}/3)")
        }

        if (ddActiveNow) {
            targetRiskPct *= 0.50
            effCapPct = min(effCapPct, max(0.75, baseMaxRiskPct * 0.50))
            reasonParts.add("🛡 DD 0.5x")
        }
        if (rrRatio >= 2.0) {
            targetRiskPct *= 0.85
        }
        if (openSlots >= 4) {
            targetRiskPct *= 0.80
        }
        val betaRiskMult = if (direction == "LONG") {
            val bd = btcBetaDown.coerceIn(0.3, 3.2)
            if (bd > 1.35) (1.35 / bd).coerceIn(0.55, 1.0) else 1.0
        } else {
            val bu = btcBeta24.coerceIn(0.3, 3.0)
            if (bu > 1.45) (1.45 / bu).coerceIn(0.60, 1.0) else 1.0
        }
        targetRiskPct *= regimeRiskMult.coerceIn(0.45, 1.10) * betaRiskMult

        val hardFinalCap = when {
            isStorm -> min(effCapPct, 1.0)
            grade == "C DEFENSIVE" -> min(effCapPct, 0.85)
            else -> min(effCapPct, if (gradeCalibrated) max(baseMaxRiskPct, min(autoCeilingPct, 2.75)) else baseMaxRiskPct)
        }
        val floorPct = if (ddActiveNow || isStorm || grade == "C DEFENSIVE") 0.50 else min(1.0, hardFinalCap)
        targetRiskPct = targetRiskPct.coerceIn(floorPct.coerceAtMost(hardFinalCap), hardFinalCap)

        val mkFee = ExchangeConfig.makerFeeFrac(settings.exchange)
        val tkFee = ExchangeConfig.takerFeeFrac(settings.exchange)
        val totalSlFrac = (slDistPct + mkFee + tkFee).coerceAtLeast(0.005)
        var riskUsdt = deposit * (targetRiskPct / 100.0)

        val liqSafeMaxLev = max(1, floor(0.60 / (slDistPct + 0.004)).toInt())
        val hardLevLimit = min(min(maxLevCap, regimeMaxLevCap.coerceIn(1, 50)), liqSafeMaxLev)
        val ddLevLimit = if (ddActiveNow) {
            min(hardLevLimit, max(2, maxLevCap / 2))
        } else {
            hardLevLimit
        }

        val volDamp = (1.15 / safePark.coerceIn(0.75, 2.5)).coerceIn(0.55, 1.15)
        val minPreferredLev = if (ddLevLimit >= 4) 4 else min(2, ddLevLimit)
        val rawLev = minPreferredLev.toDouble() + (ddLevLimit - minPreferredLev).coerceAtLeast(0).toDouble() * (0.30 + 0.70 * quality) * volDamp
        var leverage = rawLev.roundToInt().coerceIn(minPreferredLev, ddLevLimit)

        var notionalUsdt = riskUsdt / totalSlFrac
        var marginUsdt = notionalUsdt / leverage.toDouble()
        val maxMarginAllowed = deposit * maxMarginFrac
        // Soft target margin cap (12% of deposit) so margin stays compact when SL is tight/moderate
        val preferredMarginCap = min(maxMarginAllowed, deposit * 0.12)

        if (marginUsdt > preferredMarginCap && leverage < ddLevLimit) {
            val boostLev = kotlin.math.ceil(notionalUsdt / preferredMarginCap).toInt()
            leverage = boostLev.coerceIn(leverage, ddLevLimit)
            marginUsdt = notionalUsdt / leverage.toDouble()
        }

        if (marginUsdt > maxMarginAllowed) {
            val neededLev = kotlin.math.ceil(notionalUsdt / maxMarginAllowed).toInt()
            if (neededLev <= ddLevLimit) {
                leverage = neededLev.coerceIn(1, ddLevLimit)
                marginUsdt = notionalUsdt / leverage.toDouble()
            } else {
                leverage = ddLevLimit
                marginUsdt = maxMarginAllowed
                notionalUsdt = marginUsdt * leverage.toDouble()
                riskUsdt = notionalUsdt * totalSlFrac
                targetRiskPct = (riskUsdt / deposit) * 100.0
            }
        }

        val qty = if (safeEntry > 0.0) notionalUsdt / safeEntry else 0.0
        val estProfitUsdt = (notionalUsdt * (tpDistPct - 2.0 * mkFee)).coerceAtLeast(0.0)

        val liqMoveFrac = max(slDistPct * 1.15, (0.94 / leverage.toDouble()) - 0.004)
        val estLiqPrice = if (direction == "LONG") {
            max(0.0, safeEntry * (1.0 - liqMoveFrac))
        } else {
            safeEntry * (1.0 + liqMoveFrac)
        }

        val reasonStr = if (reasonParts.isNotEmpty()) {
            reasonParts.joinToString(" • ")
        } else if (settings.aiAutoRiskScaleEnabled && !aiProfile.dataReady) {
            "Набір даних ШІ (${aiProfile.closedTrades}/${aiProfile.minTradesRequired})"
        } else {
            "Базовий ризик"
        }

        return RiskPlan(
            depositUsdt = deposit,
            riskGrade = grade,
            aiQualityScore = quality,
            leverage = leverage,
            liqSafeMaxLev = liqSafeMaxLev,
            riskPct = targetRiskPct,
            riskUsdt = riskUsdt,
            positionSizeUsdt = notionalUsdt,
            marginUsdt = marginUsdt,
            positionQty = qty,
            estProfitUsdt = estProfitUsdt,
            estLiqPrice = estLiqPrice,
            slDistPct = slDistPct * 100.0,
            tpDistPct = tpDistPct * 100.0,
            rrRatio = rrRatio,
            belowMinNotional = notionalUsdt < 5.0,
            aiRiskMult = aiRiskMult.coerceIn(0.30, 3.0),
            aiRiskReason = reasonStr
        )
    }

    fun calculateForSignal(
        sig: SignalRecord,
        settings: AppSettings,
        ddShieldActive: Boolean,
        openSlots: Int,
        aiProfile: AiRiskProfile = AiRiskProfile()
    ): RiskPlan {
        val parkVol = (sig.features.getOrElse(6) { 0.0 } + 1.0).coerceIn(0.4, 3.5)
        val entry = if (sig.userEntryPrice > 0.0) sig.userEntryPrice else sig.makerEntryPrice
        val isStorm = settings.rrMode == "AUTO" && sig.marketRegime == "STORM_PANIC"
        val isCalm = settings.rrMode == "AUTO" && sig.marketRegime == "CALM_DRIFT"
        val rMult = if (isStorm) 0.50 else if (isCalm) 0.95 else 1.0
        val rLevCap = if (isStorm) 6 else 50
        return calculate(
            direction = sig.direction,
            entryPrice = entry,
            tpPrice = sig.tpPrice,
            slPrice = sig.slPrice,
            aiProb = sig.aiProb,
            expectedEvR = sig.expectedEvR,
            btcCorr24 = sig.effectiveBtcCorr(),
            btcImpulse1h = sig.btcImpulse1h,
            parkinsonVolRatio = parkVol,
            session = sig.session,
            settings = settings,
            ddShieldActive = ddShieldActive,
            openSlots = openSlots,
            regimeRiskMult = rMult,
            regimeMaxLevCap = rLevCap,
            btcBeta24 = sig.btcBeta24,
            btcBetaDown = sig.btcBetaDown,
            structuralConfluence = sig.structuralConfluence,
            aiProfile = aiProfile,
            strategy = sig.strategy
        )
    }
}
