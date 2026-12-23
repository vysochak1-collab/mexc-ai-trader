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

    private fun safeFinite(v: Double, fallback: Double): Double =
        if (v.isFinite()) v else fallback

    private fun safePositive(v: Double, fallback: Double): Double =
        if (v.isFinite() && v > 0.0) v else fallback

    // Intentional v28.10 design (6y OOS verified): flat 1.00x sizing; unfavorable regimes are fully gated (0% entries)
    // by the autonomous PRO-3 baton router in AiBrainEngine/MonitorService instead of overfitted M3 multipliers.
    fun engineAsymmetryMult(@Suppress("UNUSED_PARAMETER") strategy: String): Double = 1.00

    fun regimeRiskMultiplier(
        @Suppress("UNUSED_PARAMETER") strategy: String,
        @Suppress("UNUSED_PARAMETER") marketRegime: String,
        @Suppress("UNUSED_PARAMETER") enabled: Boolean
    ): Double = 1.00

    /** Planned risk of one trade in % of the working deposit: S1 shorts and Turtle-C4 longs have their own setting. */
    fun baseRiskPct(strategy: String, settings: AppSettings): Double =
        if (engineShortTag(strategy) == "S1") safePositive(settings.riskS1Pct, AppSettings.DEFAULT_RISK_S1).coerceIn(0.25, 5.0)
        else safePositive(settings.riskC4Pct, AppSettings.DEFAULT_RISK_C4).coerceIn(0.25, 5.0)

    /** v28.14: risk of Turtle-C4 at this ATR14(1D) of BTC is exactly the number from the settings. */
    const val C4_CALM_ATR_PCT = 2.4

    /** Above this ATR14(1D) of BTC no new Turtle-C4 trades are opened. */
    const val C4_MAX_BTC_ATR_PCT = 4.5

    /**
     * v28.14: Turtle-C4 earned almost everything while BTC was calm, so it risks more then and less while BTC swings:
     * base x 2.4 / ATR14(1D) of BTC in %, between x0.5 and x1.5. Works the same with an ATR of 5 to 20 days.
     */
    fun c4CalmMult(btcAtr1dPct: Double): Double =
        if (btcAtr1dPct.isFinite() && btcAtr1dPct > 0.0) (C4_CALM_ATR_PCT / btcAtr1dPct).coerceIn(0.5, 1.5) else 1.0

    fun engineShortTag(strategy: String): String = when (strategy) {
        "S1_SHORT", "S1_4H_SQUEEZE" -> "S1"
        "TURTLE_C4", "TURTLE_C4_LONG", "4H_TURTLE_C4" -> "C4"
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
        strategy: String,
        marketRegime: String = "SIDEWAYS",
        setupRiskMult: Double = 1.0,
        setupRiskTag: String = "",
        symbol: String = ""
    ): RiskPlan {
        val deposit = safePositive(settings.depositUsdt, 1000.0).coerceIn(10.0, 10_000_000.0)
        val baseRiskPct = baseRiskPct(strategy, settings)
        val maxLevCap = settings.maxLeverage.coerceIn(1, 50)
        val maxMarginFrac = (safePositive(settings.maxMarginPctPerTrade, 30.0) / 100.0).coerceIn(0.05, 0.50)

        val safeEntry = safePositive(entryPrice, 1.0)
        val rawSl = if (slPrice.isFinite() && slPrice > 0.0) slPrice else (if (direction == "LONG") safeEntry * 0.975 else safeEntry * 1.025)
        val rawTp = if (tpPrice.isFinite() && tpPrice > 0.0) tpPrice else (if (direction == "LONG") safeEntry * 1.08 else safeEntry * 0.92)
        val slDistPct = safeFinite(abs(safeEntry - rawSl) / safeEntry, 0.025).coerceIn(0.005, 0.35)
        val tpDistPct = safeFinite(abs(rawTp - safeEntry) / safeEntry, 0.08).coerceIn(0.005, 0.50)
        val rrRatio = safeFinite(tpDistPct / slDistPct, 3.0).coerceIn(0.5, 10.0)

        val asymMult = engineAsymmetryMult(strategy)
        val regMult = regimeRiskMultiplier(strategy, marketRegime, settings.regimeRouterEnabled)
        // x0.5 .. x1.5 by the calmness of BTC, halved once more by the careful profile
        val softMult = safeFinite(setupRiskMult, 1.0).coerceIn(0.25, 1.5)
        val brakeMult = if (settings.ddBrakeEnabled) safeFinite(ddBrake.brakeMult, 1.0).coerceIn(0.50, 1.0) else 1.0
        val guardMult = if (settings.engine3SlGuardEnabled && engineState.guard3SlActive) 0.50 else 1.0
        val totalMult = (asymMult * regMult * softMult * brakeMult * guardMult).coerceIn(0.10, 2.0)

        val targetRiskPct = (baseRiskPct * totalMult).coerceIn(0.25, 4.50)
        val mkFee = ExchangeConfig.makerFeeFrac(settings.exchange, symbol)
        val tkFee = ExchangeConfig.takerFeeFrac(settings.exchange, symbol)
        val inFee = if (settings.useMarketEntry) tkFee else mkFee
        val totalSlFrac = (slDistPct + inFee + tkFee).coerceAtLeast(0.008)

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

        val posQty = safeFinite(notionalUsdt / safeEntry, 0.0).coerceAtLeast(0.0)
        val realRiskPct = safeFinite((riskUsdt / deposit) * 100.0, targetRiskPct).coerceIn(0.0, 10.0)
        val estProfitUsdt = when (strategy) {
            "S1_SHORT", "S1_4H_SQUEEZE" -> riskUsdt * 6.0
            "TURTLE_C4", "TURTLE_C4_LONG", "4H_TURTLE_C4" -> riskUsdt * 4.5
            else -> riskUsdt * 3.0
        }
        val liqDist = max(slDistPct * 1.15, (0.94 / leverage.toDouble()) - 0.004)
        val estLiqPrice = if (direction == "LONG") max(0.0, safeEntry * (1.0 - liqDist)) else safeEntry * (1.0 + liqDist)

        val grade = when {
            settings.engine3SlGuardEnabled && engineState.guard3SlActive -> "🛡 3-SL ×0.5"
            strategy == "S1_SHORT" || strategy == "S1_4H_SQUEEZE" -> "A+ S1 SHORT"
            strategy == "TURTLE_C4" || strategy == "TURTLE_C4_LONG" -> "A+ C4 LONG"
            else -> "A PRO-3"
        }

        val reasonParts = ArrayList<String>(4)
        reasonParts.add("${engineShortTag(strategy)} PRO-3")
        reasonParts.add("Ринок")
        if (settings.regimeRouterEnabled && regMult > 1.01) {
            reasonParts.add("M3 ×${String.format(Locale.US, "%.2f", regMult)}")
        }
        if (setupRiskTag.isNotBlank()) {
            reasonParts.add(setupRiskTag)
        }
        if (settings.ddBrakeEnabled && brakeMult < 0.99) {
            reasonParts.add("DD-Brake ×${String.format(Locale.US, "%.2f", brakeMult)}")
        }
        if (settings.engine3SlGuardEnabled && engineState.guard3SlActive) {
            reasonParts.add("3-SL ×0.50")
        }

        val safeProb = safeFinite(aiProb, 0.65).coerceIn(0.0, 1.0)
        val safeEv = safeFinite(expectedEvR, 0.25).coerceIn(-2.0, 5.0)
        val quality = ((safeProb - 0.50) / 0.35 + (safeEv / 0.80) * 0.25).coerceIn(0.20, 1.0)
        return RiskPlan(
            depositUsdt = deposit,
            riskGrade = grade,
            aiQualityScore = quality,
            leverage = leverage,
            liqSafeMaxLev = liqSafeLev,
            riskPct = realRiskPct,
            riskUsdt = safeFinite(riskUsdt, 0.0),
            positionSizeUsdt = safeFinite(notionalUsdt, 0.0),
            marginUsdt = safeFinite(marginUsdt, 0.0),
            positionQty = posQty,
            estProfitUsdt = safeFinite(estProfitUsdt, 0.0),
            estLiqPrice = safeFinite(estLiqPrice, 0.0),
            slDistPct = slDistPct * 100.0,
            tpDistPct = tpDistPct * 100.0,
            rrRatio = rrRatio,
            belowMinNotional = notionalUsdt < 5.0,
            aiRiskMult = totalMult,
            aiRiskReason = reasonParts.joinToString(" • ")
        )
    }

    fun calculateForSignal(
        sig: SignalRecord,
        settings: AppSettings,
        ddBrake: DdBrakeStatus,
        engineState: EngineRiskState
    ): RiskPlan {
        val entry = if (sig.userEntryPrice.isFinite() && sig.userEntryPrice > 0.0) sig.userEntryPrice
        else if (sig.makerEntryPrice.isFinite() && sig.makerEntryPrice > 0.0) sig.makerEntryPrice
        else sig.entryPrice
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
            strategy = sig.strategy,
            marketRegime = sig.marketRegime,
            setupRiskMult = sig.setupRiskMult,
            setupRiskTag = sig.setupRiskTag,
            symbol = sig.symbol
        )
    }
}
