package com.mexcai.trader

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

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
    val belowMinNotional: Boolean = false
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
    }
}

/**
 * AI-Driven Risk Management & Position Sizing Engine:
 * - Reads the user's manual Deposit (USDT) and safety caps from AppSettings
 * - Evaluates trade quality from 4-Core AI Prob, Huber Ridge EV, Parkinson volatility, BTC correlation & session
 * - Automatically computes Liquidation-Safe Leverage (SL ALWAYS triggers well before liquidation!)
 * - Computes exact Position Size (Notional USDT), Isolated Margin (USDT), Coin Quantity, Risk $ and Est TP $
 * - Automatically halves risk & caps leverage when Drawdown Shield is active or open slots are crowded
 */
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
        btcBetaDown: Double = 1.2
    ): RiskPlan {
        val deposit = settings.depositUsdt.coerceIn(10.0, 10_000_000.0)
        val maxRiskPct = settings.maxRiskPct.coerceIn(0.25, 5.0)
        val maxLevCap = settings.maxLeverage.coerceIn(1, 50)
        val maxMarginFrac = (settings.maxMarginPctPerTrade / 100.0).coerceIn(0.05, 0.50)

        val safeEntry = if (entryPrice.isFinite() && entryPrice > 0.0) entryPrice else 1.0
        val slDistPct = (abs(safeEntry - slPrice) / safeEntry).coerceIn(0.004, 0.35)
        val tpDistPct = (abs(tpPrice - safeEntry) / safeEntry).coerceIn(0.002, 0.50)
        val rrRatio = (tpDistPct / slDistPct).coerceIn(0.1, 10.0)

        // 1) AI Trade Quality Score in [0.10, 1.00]
        val probFactor = ((aiProb - 0.50) / 0.35).coerceIn(0.0, 1.0)
        val evFactor = ((expectedEvR + 0.05) / 0.45).coerceIn(0.0, 1.0)
        val safePark = parkinsonVolRatio.coerceIn(0.4, 3.5)
        val volPenalty = if (safePark > 1.55) ((safePark - 1.55) * 0.26).coerceIn(0.0, 0.35) else 0.0
        val btcPenalty = if (btcCorr24 >= 0.50 && abs(btcImpulse1h) >= 0.80) 0.14 else 0.0
        val sessAdj = when (session) {
            "NY_PM" -> 0.06
            "ASIA" -> 0.05
            "NY_OPEN" -> -0.08
            else -> 0.0
        }
        val quality = (0.55 * probFactor + 0.45 * evFactor + sessAdj - volPenalty - btcPenalty).coerceIn(0.10, 1.0)

        val grade = when {
            (quality >= 0.72 || (aiProb >= 0.70 && expectedEvR >= 0.15)) && !ddShieldActive -> "A+ SNIPER"
            quality >= 0.54 && !ddShieldActive -> "A PRIME"
            quality >= 0.32 -> "B STANDARD"
            else -> "C DEFENSIVE"
        }

        // 2) Adaptive Risk % of Deposit (Fractional confidence scaling + DD Shield + Slot Heat protection)
        val minRiskPct = maxRiskPct * 0.35
        var targetRiskPct = minRiskPct + (maxRiskPct - minRiskPct) * quality
        if (ddShieldActive && settings.ddShieldEnabled) {
            targetRiskPct *= 0.50
        }
        if (rrRatio >= 2.0) {
            // Hybrid S2 Swing (1:3 / 1:4) carries wider variance; scale base risk by 0.85x for smooth compounding
            targetRiskPct *= 0.85
        }
        if (openSlots >= 4) {
            targetRiskPct *= 0.80
        }
        // Asymmetric Downside-Beta (β-) Risk Scaling: gently dampens risk on hyper-volatile β- > 1.35 alts
        val betaRiskMult = if (direction == "LONG") {
            val bd = btcBetaDown.coerceIn(0.3, 3.2)
            if (bd > 1.35) (1.35 / bd).coerceIn(0.55, 1.0) else 1.0
        } else {
            val bu = btcBeta24.coerceIn(0.3, 3.0)
            if (bu > 1.45) (1.45 / bu).coerceIn(0.60, 1.0) else 1.0
        }
        targetRiskPct *= regimeRiskMult.coerceIn(0.45, 1.10) * betaRiskMult
        targetRiskPct = targetRiskPct.coerceIn(0.15, maxRiskPct)

        var riskUsdt = deposit * (targetRiskPct / 100.0)

        // 3) Liquidation-Safe AI Leverage
        // Guarantee SL always executes with wide safety cushion before MEXC Isolated Liquidation (~1/lev - MMR):
        val liqSafeMaxLev = max(1, floor(0.60 / (slDistPct + 0.004)).toInt())
        val hardLevLimit = min(min(maxLevCap, regimeMaxLevCap.coerceIn(1, 50)), liqSafeMaxLev)
        val ddLevLimit = if (ddShieldActive && settings.ddShieldEnabled) {
            min(hardLevLimit, max(2, maxLevCap / 2))
        } else {
            hardLevLimit
        }

        val volDamp = (1.15 / safePark.coerceIn(0.75, 2.5)).coerceIn(0.45, 1.15)
        val rawLev = 1.0 + (ddLevLimit - 1.0) * (0.28 + 0.72 * quality) * volDamp
        var leverage = rawLev.roundToInt().coerceIn(1, ddLevLimit)

        // 4) Exact Risk-Based Position Size (Notional USDT) & Isolated Margin Cap
        var notionalUsdt = riskUsdt / slDistPct
        var marginUsdt = notionalUsdt / leverage.toDouble()
        val maxMarginAllowed = deposit * maxMarginFrac

        if (marginUsdt > maxMarginAllowed) {
            // Try raising leverage strictly within ddLevLimit (still liquidation-safe!) before shrinking notional
            val neededLev = kotlin.math.ceil(notionalUsdt / maxMarginAllowed).toInt()
            if (neededLev <= ddLevLimit) {
                leverage = neededLev.coerceIn(1, ddLevLimit)
                marginUsdt = notionalUsdt / leverage.toDouble()
            } else {
                leverage = ddLevLimit
                marginUsdt = maxMarginAllowed
                notionalUsdt = marginUsdt * leverage.toDouble()
                riskUsdt = notionalUsdt * slDistPct
                targetRiskPct = (riskUsdt / deposit) * 100.0
            }
        }

        val qty = if (safeEntry > 0.0) notionalUsdt / safeEntry else 0.0
        val estProfitUsdt = notionalUsdt * tpDistPct

        // Conservative MEXC Isolated Liquidation Price estimate (MMR ~ 0.6% buffer)
        val liqMoveFrac = max(slDistPct * 1.15, (0.94 / leverage.toDouble()) - 0.004)
        val estLiqPrice = if (direction == "LONG") {
            max(0.0, safeEntry * (1.0 - liqMoveFrac))
        } else {
            safeEntry * (1.0 + liqMoveFrac)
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
            belowMinNotional = notionalUsdt < 5.0
        )
    }

    fun calculateForSignal(
        sig: SignalRecord,
        settings: AppSettings,
        ddShieldActive: Boolean,
        openSlots: Int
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
            btcBetaDown = sig.btcBetaDown
        )
    }
}
