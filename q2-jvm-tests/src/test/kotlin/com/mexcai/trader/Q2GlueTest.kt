package com.mexcai.trader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Склейка Q2* із застосунком: відбір сигналів (cooldown, спред, «ціна втекла»), створення SignalRecord, ризик. */
class Q2GlueTest {
    private val enabled = AppSettings(engineQ2LongEnabled = true)

    // ------------------------------------------------------------------ моменти з реальних даних
    private inner class Moment(val cluster: String, val now: Long, val e: JSONObject) {
        val boundary: Long get() = Math.floorDiv(now, 14400L) * 14400L
        val off: Long get() = now - boundary
        val bear: Boolean get() = e.getBoolean("bear")

        /** Сигнали Python із віком до 1.5 год (лише їх бере Kotlin). */
        fun fresh(): List<JSONObject> {
            val a = e.getJSONArray("found")
            return (0 until a.length()).map { a.getJSONObject(it) }.filter { it.getDouble("age_h") <= Q2Engine.MAX_AGE_H }
        }
    }

    private fun btcComplete(cl: String, now: Long): Boolean {
        val b = Math.floorDiv(now, 14400L) * 14400L
        val agg = Q2Engine.agg4(Q2Fixture.dataAt(cl, now).getValue("BTC_USDT").closedOnly(now))
        return agg.t.isNotEmpty() && agg.t[agg.t.size - 1] == b - 14400L
    }

    private fun moments(pred: (Moment) -> Boolean): List<Moment> {
        val a = Q2Fixture.expected.getJSONArray("scan")
        val out = ArrayList<Moment>()
        for (i in 0 until a.length()) {
            val e = a.getJSONObject(i)
            val m = Moment(e.getString("cluster"), e.getLong("now"), e)
            if (m.off in 60L..3500L && btcComplete(m.cluster, m.now) && pred(m)) out.add(m)
        }
        return out
    }

    private fun signalMoment(): Moment = moments { !it.bear && it.fresh().size >= 3 && it.e.getJSONArray("found").length() == it.fresh().size }.first()

    // ------------------------------------------------------------------ джерело, тікери, виклик
    private class Src(val cluster: String) : Q2DataSource {
        val requested = ArrayList<String>()
        override fun hourly(mexcSymbol: String, startSec: Long, endSec: Long): Q2Series? {
            requested.add(mexcSymbol)
            val a = Q2Fixture.series.getValue(cluster)[mexcSymbol] ?: return Q2Series.EMPTY
            return a.window(startSec, endSec + 1L)
        }
    }

    private fun tickerMap(m: Moment, live: (String, Double) -> Double = { _, ref -> ref }, extra: List<TickerSnapshot> = emptyList()): Map<String, TickerSnapshot> {
        val hn = Math.floorDiv(m.now, 3600L) * 3600L
        val refs = m.fresh().associate { it.getString("sym") to it.getDouble("ref") }
        val out = LinkedHashMap<String, TickerSnapshot>()
        for ((sym, a) in Q2Fixture.series.getValue(m.cluster)) {
            val w = a.window(hn - 24 * 3600L, hn)
            if (w.size == 0) continue
            val norm = sym.replace("_", "")
            val price = refs[sym]?.let { live(sym, it) } ?: w.c[w.size - 1]
            out[norm] = TickerSnapshot(norm, sym, price, 0.0001, 0L, 0.0, w.amt.sum(), 0.0)
        }
        for (x in extra) out[x.symbol] = x
        return out
    }

    private fun collect(
        m: Moment,
        settings: AppSettings = enabled,
        src: Src = Src(m.cluster),
        scanner: Q2Scanner = Q2Scanner(src),
        tickers: Map<String, TickerSnapshot> = tickerMap(m),
        hasRecent: (String) -> Boolean = { false },
        open: Set<String> = emptySet(),
        spread: (String) -> Double? = { null },
        dd: DdBrakeStatus = DdBrakeStatus(),
        states: Map<String, EngineRiskState> = emptyMap()
    ): Q2Collected = Q2Glue.collect(m.now * 1000L, settings, scanner, tickers, dd, states, "SIDEWAYS_CHOP", "LONDON", hasRecent, open, spread)

    private fun norm(sym: String) = sym.replace("_", "")

    // ------------------------------------------------------------------ вимкнено / інша біржа
    @Test
    fun disabledByDefaultDoesNothingAndMakesNoRequests() {
        val m = signalMoment()
        val src = Src(m.cluster)
        val r = collect(m, settings = AppSettings(), src = src)
        assertFalse(r.ran)
        assertTrue(r.signals.isEmpty())
        assertEquals("", r.statusUk)
        assertEquals(0, src.requested.size)
    }

    @Test
    fun otherExchangesDoNothing() {
        val m = signalMoment()
        for (ex in listOf("BYBIT", "BINANCE")) {
            val src = Src(m.cluster)
            val r = collect(m, settings = AppSettings(engineQ2LongEnabled = true, exchange = ex), src = src)
            assertFalse(ex, r.ran)
            assertEquals(ex, 0, src.requested.size)
        }
    }

    // ------------------------------------------------------------------ створення сигналів
    @Test
    fun everyPythonSignalBecomesAMarketEntryRecord() {
        val m = signalMoment()
        val r = collect(m)
        assertTrue(r.ran)
        val want = m.fresh()
        assertEquals(want.map { norm(it.getString("sym")) }, r.signals.map { it.symbol })
        for ((i, s) in r.signals.withIndex()) {
            val f = want[i]
            val w = s.symbol
            assertEquals(w, "Q2_LONG_BO", s.strategy)
            assertEquals(w, "LONG", s.direction)
            assertEquals(w, ExchangeConfig.MEXC, s.exchange)
            assertEquals(w, f.getString("sym"), s.mexcSymbol)
            assertEquals("$w: вхід = жива ціна", f.getDouble("ref"), s.entryPrice, 0.0)
            assertEquals(w, s.entryPrice, s.makerEntryPrice, 0.0)
            assertTrue("$w: стоп ${f.getDouble("stop")} vs ${s.slPrice}", Q2Fixture.close(f.getDouble("stop"), s.slPrice))
            assertTrue("$w: стоп нижче входу", s.slPrice < s.entryPrice)
            assertEquals("$w: розрахункова ціль лише для показу, 4.5 R", 4.5, (s.tpPrice - s.entryPrice) / (s.entryPrice - s.slPrice), 1e-9)
            assertEquals(w, "TRACKING", s.status)
            assertTrue(w, s.makerFilled)
            assertEquals(w, m.now * 1000L, s.makerFilledAt)
            assertEquals(w, "MARKET_ENTRY", s.entryTimingStatus)
            assertTrue(w, s.entryAlertSent)
            assertEquals(w, 240, s.maxHoldHours)
            assertEquals(w, Q2Engine.HIST_WIN_RATE, s.aiProb, 0.0)
            assertEquals(w, Q2Engine.HIST_AVG_R, s.expectedEvR, 0.0)
            assertEquals(w, s.slPrice, s.activeSlPrice, 0.0)
            assertEquals(w, "SIDEWAYS_CHOP", s.marketRegime)
            assertEquals(w, "LONDON", s.session)
            assertEquals(w, "${s.symbol}_Q2_LONG_BO_${m.now * 1000L}", s.id)
            assertTrue(w, s.isOpenTrailStrategy() && s.isMarketEntryStrategy() && !s.pyramidAllowed())
            assertEquals(w, "Q2_LONG_BO", s.canonicalEngine())
            assertEquals("$w: ризик ×0.85", 0.85, s.aiRiskMult, 1e-12)
            assertEquals(w, "B Q2 LONG", s.riskGrade)
            assertTrue("$w: ризик у межах, riskPct=${s.riskPct}", s.riskPct > 0.0 && s.riskPct <= 2.5 * 0.85 + 1e-9)
            assertEquals("$w: очікуваний прибуток = ризик × 0.22", s.riskUsdt * Q2Engine.HIST_AVG_R, s.estProfitUsdt, 1e-9)
        }
        assertTrue(r.statusUk, r.statusUk.startsWith("Q2* 4H ") && r.statusUk.contains("UTC") && r.statusUk.contains("сигналів ${want.size}"))
        val barHour = ((m.boundary - 14400L) / 3600L % 24L).toInt()
        assertTrue(r.statusUk, r.statusUk.contains(String.format("4H %02d:00 UTC", barHour)))
    }

    @Test
    fun scansOnlyOncePerClosedBarThroughGlue() {
        val m = signalMoment()
        val src = Src(m.cluster)
        val sch = Q2Scanner(src)
        assertTrue(collect(m, src = src, scanner = sch).ran)
        val n = src.requested.size
        val second = collect(m, src = src, scanner = sch)
        assertFalse(second.ran)
        assertEquals("", second.statusUk)
        assertEquals(n, src.requested.size)
    }

    @Test
    fun excludedAssetsNeverReachTheExchangeRequests() {
        val m = signalMoment()
        val src = Src(m.cluster)
        val extra = listOf(
            TickerSnapshot("SPXUSDT", "SPX_USDT", 1.0, 0.0, 0L, 0.0, 9e12, 0.0),
            TickerSnapshot("USTCUSDT", "USTC_USDT", 1.0, 0.0, 0L, 0.0, 9e12, 0.0),
            TickerSnapshot("XAUTUSDT", "XAUT_USDT", 1.0, 0.0, 0L, 0.0, 9e12, 0.0)
        )
        val r = collect(m, src = src, tickers = tickerMap(m, extra = extra))
        assertTrue(r.ran)
        assertTrue("SPX_USDT" !in src.requested && "USTC_USDT" !in src.requested && "XAUT_USDT" !in src.requested)
        assertTrue("BTC_USDT" in src.requested)
        assertEquals("відсіяні активи не змінили сигналів", m.fresh().map { norm(it.getString("sym")) }, r.signals.map { it.symbol })
    }

    // ------------------------------------------------------------------ відсів після сигналу
    @Test
    fun priceThatRanAwayBeyondOneStopDistanceIsSkipped() {
        val m = signalMoment()
        val want = m.fresh()
        val first = want[0].getString("sym")
        val dist = want[0].getDouble("dist")
        val r = collect(m, tickers = tickerMap(m, live = { s, ref -> if (s == first) ref * (1.0 + dist) * 1.0005 else ref }))
        assertEquals(want.drop(1).map { norm(it.getString("sym")) }, r.signals.map { it.symbol })
        assertTrue(r.statusUk, r.statusUk.contains("${norm(first).removeSuffix("USDT")}: ціна втекла"))
        // трохи нижче межі — ще беремо; вхід за живою ціною, стоп від неї ж
        val ok = collect(m, tickers = tickerMap(m, live = { s, ref -> if (s == first) ref * (1.0 + dist * 0.999) else ref }))
        assertEquals(want.map { norm(it.getString("sym")) }, ok.signals.map { it.symbol })
        val s0 = ok.signals[0]
        assertEquals(want[0].getDouble("ref") * (1.0 + dist * 0.999), s0.entryPrice, 1e-9 * s0.entryPrice)
        assertEquals(s0.entryPrice * Q2Engine.STOP_SLIP * (1.0 - dist), s0.slPrice, 1e-9 * s0.entryPrice)
    }

    @Test
    fun priceBelowStopIsSkipped() {
        val m = signalMoment()
        val want = m.fresh()
        val first = want[0].getString("sym")
        val stop = want[0].getDouble("stop")
        val r = collect(m, tickers = tickerMap(m, live = { s, ref -> if (s == first) stop * 0.999 else ref }))
        assertEquals(want.drop(1).map { norm(it.getString("sym")) }, r.signals.map { it.symbol })
        assertTrue(r.statusUk, r.statusUk.contains("${norm(first).removeSuffix("USDT")}: нижче стопу"))
    }

    @Test
    fun priceExactlyAtTheInitialStopIsAlreadyTooLow() {
        val m = signalMoment()
        val want = m.fresh()
        val first = want[0].getString("sym")
        // при живій ціні = ref стоп запису збігається (побітово) зі стопом сигналу, тож це точна межа
        val stop0 = collect(m).signals[0].slPrice
        val r = collect(m, tickers = tickerMap(m, live = { s, ref -> if (s == first) stop0 else ref }))
        assertEquals(want.drop(1).map { norm(it.getString("sym")) }, r.signals.map { it.symbol })
        assertTrue(r.statusUk, r.statusUk.contains("${norm(first).removeSuffix("USDT")}: нижче стопу"))
    }

    @Test
    fun wideSpreadIsSkippedAndUnknownSpreadIsAllowed() {
        val m = signalMoment()
        val want = m.fresh()
        val first = norm(want[0].getString("sym"))
        val wide = collect(m, spread = { if (it == first) 0.5 else 0.05 })
        assertEquals(want.drop(1).map { norm(it.getString("sym")) }, wide.signals.map { it.symbol })
        assertTrue(wide.statusUk, wide.statusUk.contains("${first.removeSuffix("USDT")}: спред"))
        assertTrue(wide.signals.all { it.spreadPct == 0.05 })
        val none = collect(m, spread = { null })
        assertEquals(want.size, none.signals.size)
        assertTrue(none.signals.all { it.spreadPct == 0.0 })
        val edge = collect(m, spread = { 0.12 })     // рівно на межі maxSpreadPct — ще можна
        assertEquals(want.size, edge.signals.size)
    }

    @Test
    fun openOrRecentSymbolsAreSkipped() {
        val m = signalMoment()
        val want = m.fresh().map { norm(it.getString("sym")) }
        val r = collect(m, hasRecent = { it == want[0] }, open = setOf(want[1]))
        assertEquals(want.drop(2), r.signals.map { it.symbol })
        assertTrue(r.statusUk, r.statusUk.contains("${want[0].removeSuffix("USDT")}: уже є") && r.statusUk.contains("${want[1].removeSuffix("USDT")}: уже є"))
    }

    @Test
    fun bearishBtcGivesNoSignalsAndSaysSo() {
        val m = moments { it.bear }.first()
        val r = collect(m)
        assertTrue(r.ran)
        assertTrue(r.signals.isEmpty())
        assertTrue(r.statusUk, r.statusUk.contains("BTC ведмежий"))
    }

    @Test
    fun lateStartReportsSkippedBar() {
        val a = Q2Fixture.expected.getJSONArray("scan")
        var late: Moment? = null
        for (i in 0 until a.length()) {
            val e = a.getJSONObject(i)
            val m = Moment(e.getString("cluster"), e.getLong("now"), e)
            if (m.off > 5400L) { late = m; break }
        }
        val m = late!!
        val src = Src(m.cluster)
        val r = collect(m, src = src)
        assertTrue(r.ran)
        assertTrue(r.signals.isEmpty())
        assertTrue(r.statusUk, r.statusUk.startsWith("Q2*:") && r.statusUk.contains("пропущено"))
        assertEquals(0, src.requested.size)
    }

    @Test
    fun incompleteScanReportsRetryWithoutSignals() {
        val m = signalMoment()
        val failing = object : Q2DataSource {
            override fun hourly(mexcSymbol: String, startSec: Long, endSec: Long): Q2Series? = if (mexcSymbol == "ETH_USDT") null else Q2Fixture.series.getValue(m.cluster)[mexcSymbol]?.window(startSec, endSec + 1L)
        }
        val r = collect(m, scanner = Q2Scanner(failing))
        assertTrue(r.ran)
        assertTrue(r.signals.isEmpty())
        assertTrue(r.statusUk, r.statusUk.contains("повтор"))
    }

    // ------------------------------------------------------------------ фабрика сигналу та ризик
    private val sig = Q2Signal("SOL_USDT", 1_700_000_000L, 0.1, 100.0, 0.02, 97.9216, 3.5, 5e6, 2.0, 1e9, 3)

    private fun build(settings: AppSettings = AppSettings(depositUsdt = 1000.0, maxRiskPct = 1.0), dd: DdBrakeStatus = DdBrakeStatus(), states: Map<String, EngineRiskState> = emptyMap(), live: Double = 100.0) =
        Q2SignalFactory.build(sig, live, null, 0.03, settings, dd, states, "BULL_TREND", "NY_OPEN", 1_700_000_100_000L)

    @Test
    fun factoryComputesStopTargetAndBreakevenFromLivePrice() {
        val r = build()
        assertEquals("SOLUSDT_Q2_LONG_BO_1700000100000", r.id)
        assertEquals("SOLUSDT", r.symbol)
        assertEquals("SOL_USDT", r.mexcSymbol)
        assertEquals(97.9216, r.slPrice, 1e-9)
        assertEquals(100.0 + (100.0 - 97.9216) * 4.5, r.tpPrice, 1e-9)
        assertEquals(100.06, r.breakevenPrice, 1e-9)
        assertEquals(60.0 + 3.5, r.structuralConfluence, 1e-12)
        assertEquals("BULL_TREND", r.marketRegime)
        assertEquals("NY_OPEN", r.session)
        assertEquals(0.03, r.spreadPct, 0.0)
        assertTrue(r.slReason, r.slReason.contains("2.00%"))
        assertEquals(1_700_000_100_000L, r.createdAt)
        assertEquals("TTL запису 60 с (він і так позначений як виконаний)", 1_700_000_100_000L + 60_000L, r.ttlExpiresAt)
        assertEquals(4.5, r.targetRr, 0.0)
        val moved = build(live = 101.0)
        assertEquals(101.0 * 0.9992 * 0.98, moved.slPrice, 1e-9)
    }

    @Test
    fun factoryRiskUsesBaseRiskTimesEngineMultiplier() {
        val r = build(AppSettings(depositUsdt = 1000.0, maxRiskPct = 1.0))
        assertEquals(0.85, r.aiRiskMult, 1e-12)
        assertEquals("B Q2 LONG", r.riskGrade)
        assertEquals("ризик = 1 % × 0.85 від депозиту", 0.85, r.riskPct, 1e-9)
        assertEquals(8.5, r.riskUsdt, 1e-9)
        assertEquals(r.riskUsdt * 0.22, r.estProfitUsdt, 1e-9)
        assertEquals(r.positionQty * 100.0, r.positionSizeUsdt, 1e-9)
        assertTrue(r.aiRiskReason, r.aiRiskReason.contains("Q2 ×0.85"))
        // той самий розрахунок, що й у RiskManager, без жодних додаткових множників
        val plan = RiskManager.calculate("LONG", 100.0, r.tpPrice, r.slPrice, 0.38, 0.22, AppSettings(depositUsdt = 1000.0, maxRiskPct = 1.0), DdBrakeStatus(), EngineRiskState("Q2_LONG_BO"), "Q2_LONG_BO")
        assertEquals(plan.positionSizeUsdt, r.positionSizeUsdt, 0.0)
        assertEquals(plan.leverage, r.aiLeverage)
        assertEquals(plan.marginUsdt, r.marginUsdt, 0.0)
        assertEquals(plan.estLiqPrice, r.estLiqPrice, 0.0)
    }

    @Test
    fun defaultAppRiskIsTwoAndHalfPercentTimesMultiplier() {
        val r = build(AppSettings(depositUsdt = 1000.0))      // maxRiskPct за замовчуванням 2.5
        assertEquals(2.5 * 0.85, r.riskPct, 1e-9)
    }

    @Test
    fun drawdownBrakeAndThreeStopGuardReduceQ2Risk() {
        val brake = build(dd = DdBrakeStatus(brakeMult = 0.6, brakeLabel = "x"))
        assertEquals(0.85 * 0.6, brake.aiRiskMult, 1e-12)
        assertEquals(0.85 * 0.6, brake.riskPct, 1e-9)
        val guard = build(states = mapOf("Q2_LONG_BO" to EngineRiskState("Q2_LONG_BO", guard3SlActive = true)))
        assertEquals(0.85 * 0.5, guard.aiRiskMult, 1e-12)
        assertTrue(guard.riskGrade, guard.riskGrade.contains("3-SL"))
        // стан іншого двигуна на Q2 не впливає
        val other = build(states = mapOf("S1_SHORT" to EngineRiskState("S1_SHORT", guard3SlActive = true)))
        assertEquals(0.85, other.aiRiskMult, 1e-12)
    }

    @Test
    fun fundingFieldsComeFromTickerWhenKnown() {
        val tk = TickerSnapshot("SOLUSDT", "SOL_USDT", 100.0, 0.0003, 1_700_003_600_000L, 0.0, 1e9, 0.0)
        val r = Q2SignalFactory.build(sig, 100.0, tk, 0.03, AppSettings(), DdBrakeStatus(), emptyMap(), "SIDEWAYS_CHOP", "ASIA", 1_700_000_100_000L)
        assertEquals(3.0, r.fundingBps, 1e-9)
        assertEquals(1_700_003_600_000L, r.nextFundingTime)
        assertNotNull(r)
    }
}
