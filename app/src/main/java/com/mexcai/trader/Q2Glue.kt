package com.mexcai.trader

import java.util.Locale

/*
 * Підключення Q2* до застосунку: джерело даних MEXC, відбір сигналів за тими самими обмеженнями, що й в інших двигунів
 * (cooldown, один сигнал на символ, спред), і створення SignalRecord. Без Android — тестується на JVM.
 */

/** 1H-свічки MEXC з оборотом через MarketApiClient; пауза між запитами, щоб не впертися в ліміти публічного API. */
class MexcQ2Source(private val api: MarketApiClient, private val pauseMs: Long = 120L) : Q2DataSource {
    override fun hourly(mexcSymbol: String, startSec: Long, endSec: Long): Q2Series? {
        val r = api.fetchMexcHourlyForQ2(mexcSymbol, startSec, endSec)
        if (pauseMs > 0L) {
            try { Thread.sleep(pauseMs) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
        }
        return r
    }
}

class Q2Collected(
    /** true — у цьому виклику відбулась спроба скану (або винесено вердикт про пропуск 4H-свічки). */
    val ran: Boolean,
    val signals: List<SignalRecord>,
    /** Короткий статус українською для рядка статусу сканера (порожній, якщо нічого не відбулося). */
    val statusUk: String
)

object Q2Glue {
    /** Живу ціну дозволяємо лише біля закриття останньої свічки: інакше вхід уже не «одразу після закриття 4H». */
    const val RUN_UP_DIST_MULT = 1.0

    fun collect(
        nowMs: Long,
        settings: AppSettings,
        scanner: Q2Scanner,
        tickers: Map<String, TickerSnapshot>,
        ddBrake: DdBrakeStatus,
        engineStates: Map<String, EngineRiskState>,
        marketRegime: String,
        session: String,
        hasRecentSignal: (String) -> Boolean,
        openSymbols: Set<String>,
        spreadPctOf: (String) -> Double?
    ): Q2Collected {
        if (!settings.engineQ2LongEnabled) return Q2Collected(false, emptyList(), "")
        if (ExchangeConfig.normalize(settings.exchange) != ExchangeConfig.MEXC) return Q2Collected(false, emptyList(), "")

        val q2t = tickers.values
            .filter { it.mexcSymbol.endsWith("_USDT") && it.volume24h > 0.0 }
            .map { Q2Ticker(it.mexcSymbol, it.volume24h, it.lastPrice) }
        val res = scanner.scanIfDue(nowMs / 1000L, q2t) { sym -> AssetFilter.isTradFi(sym) || AssetFilter.isDelisted(sym) }
            ?: return Q2Collected(false, emptyList(), "")

        if (res.status != Q2Status.OK) {
            return Q2Collected(true, emptyList(), "Q2*: ${res.note}")
        }
        val barLbl = barLabel(res.barOpenSec)
        if (res.btcBear == true) {
            return Q2Collected(true, emptyList(), "Q2* $barLbl: BTC ведмежий — лонги вимкнено")
        }

        val out = ArrayList<SignalRecord>()
        val skipped = ArrayList<String>()
        for (sig in res.signals) {
            val normSym = sig.mexcSymbol.replace("_", "")
            if (normSym in openSymbols || hasRecentSignal(normSym)) { skipped.add("${normSym.removeSuffix("USDT")}: уже є"); continue }
            val tk = tickers[normSym]
            val live = tk?.lastPrice?.takeIf { it.isFinite() && it > 0.0 } ?: sig.refPrice
            if (live > sig.refPrice * (1.0 + sig.dist * RUN_UP_DIST_MULT)) { skipped.add("${normSym.removeSuffix("USDT")}: ціна втекла"); continue }
            if (live <= sig.stopPrice) { skipped.add("${normSym.removeSuffix("USDT")}: нижче стопу"); continue }
            val spread = spreadPctOf(normSym)
            if (spread != null && spread > 0.0 && spread > settings.maxSpreadPct) { skipped.add("${normSym.removeSuffix("USDT")}: спред"); continue }
            out.add(Q2SignalFactory.build(sig, live, tk, spread ?: 0.0, settings, ddBrake, engineStates, marketRegime, session, nowMs))
        }
        val topTxt = res.top.joinToString(",") { it.removeSuffix("_USDT") }
        val skipTxt = if (skipped.isNotEmpty()) " (відсіяно: ${skipped.joinToString("; ")})" else ""
        val lateTxt = if (res.lateSkipped.isNotEmpty()) " • запізнілі: ${res.lateSkipped.joinToString(",") { it.removeSuffix("_USDT") }}" else ""
        return Q2Collected(true, out, "Q2* $barLbl: топ-10 [$topTxt] • сигналів ${out.size}$skipTxt$lateTxt")
    }

    private fun barLabel(barOpenSec: Long): String {
        if (barOpenSec <= 0L) return "4H"
        val h = (Math.floorDiv(barOpenSec, 3600L) % 24L).toInt()
        return String.format(Locale.US, "4H %02d:00 UTC", h)
    }
}

object Q2SignalFactory {
    fun build(
        sig: Q2Signal,
        live: Double,
        ticker: TickerSnapshot?,
        spreadPct: Double,
        settings: AppSettings,
        ddBrake: DdBrakeStatus,
        engineStates: Map<String, EngineRiskState>,
        marketRegime: String,
        session: String,
        nowMs: Long
    ): SignalRecord {
        val normSym = sig.mexcSymbol.replace("_", "")
        val entry = live
        val stop = entry * Q2Engine.STOP_SLIP * (1.0 - sig.dist)
        val slDist = entry - stop
        val tp = entry + slDist * 4.5
        val eng = engineStates[Q2Engine.ENGINE_ID] ?: EngineRiskState(Q2Engine.ENGINE_ID)
        val plan = RiskManager.calculate(
            direction = "LONG",
            entryPrice = entry,
            tpPrice = tp,
            slPrice = stop,
            aiProb = Q2Engine.HIST_WIN_RATE,
            expectedEvR = Q2Engine.HIST_AVG_R,
            settings = settings,
            ddBrake = ddBrake,
            engineState = eng,
            strategy = Q2Engine.ENGINE_ID
        )
        val distPct = String.format(Locale.US, "%.2f", sig.dist * 100.0)
        return SignalRecord(
            id = "${normSym}_${Q2Engine.ENGINE_ID}_$nowMs",
            symbol = normSym,
            mexcSymbol = sig.mexcSymbol,
            exchange = ExchangeConfig.MEXC,
            strategy = Q2Engine.ENGINE_ID,
            direction = "LONG",
            session = session,
            marketRegime = marketRegime,
            aiProb = Q2Engine.HIST_WIN_RATE,
            expectedEvR = Q2Engine.HIST_AVG_R,
            entryPrice = entry,
            makerEntryPrice = entry,
            tpPrice = tp,
            slPrice = stop,
            tpReason = "Вільний трейл 2.6 ATR (до 240h), ціль не фіксована",
            slReason = "Q2*: 1.45×ATR14(4H) = $distPct%",
            breakevenPrice = entry * 1.0006,
            activeSlPrice = stop,
            structuralConfluence = 60.0 + sig.vz.coerceIn(0.0, 10.0),
            spreadPct = spreadPct,
            fundingBps = (ticker?.fundingRate ?: 0.0) * 10_000.0,
            nextFundingTime = ticker?.nextFundingTime ?: 0L,
            depositUsdt = plan.depositUsdt,
            riskGrade = plan.riskGrade,
            aiLeverage = plan.leverage,
            liqSafeMaxLev = plan.liqSafeMaxLev,
            riskPct = plan.riskPct,
            riskUsdt = plan.riskUsdt,
            positionSizeUsdt = plan.positionSizeUsdt,
            marginUsdt = plan.marginUsdt,
            positionQty = plan.positionQty,
            estProfitUsdt = plan.estProfitUsdt,
            estLiqPrice = plan.estLiqPrice,
            belowMinNotional = plan.belowMinNotional,
            aiRiskMult = plan.aiRiskMult,
            aiRiskReason = plan.aiRiskReason,
            targetRr = 4.5,
            maxHoldHours = 240,
            createdAt = nowMs,
            ttlExpiresAt = nowMs + 60_000L,
            makerFilled = true,
            makerFilledAt = nowMs,
            entryTimingStatus = "MARKET_ENTRY",
            entryTimingLabel = "⚡ Ринковий вхід зараз (Q2*: пробій 4H)",
            entryTimingScore = 95,
            entryAlertSent = true,
            status = "TRACKING",
            note = "📈 Q2* • пробій 4H, топ-10 за оборотом • ринковий вхід • трейл 2.6 ATR • без піраміди"
        )
    }
}
