package com.mexcai.trader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max

/** v28.14: risk of Turtle-C4 by the calmness of BTC, stops that are not moved at night, the S1 stop named at the entry. */
class CoreV2814Test {
    private val ctx = TestPhone.ctx
    private val hour = 3_600_000L

    @Before fun reset() {
        AppRuntime.ensureInit(ctx)
        ctx.stored.map.clear()
        AppRuntime.journal.clearJournalPreserveSettings()
    }

    private fun utc(y: Int, m: Int, d: Int, h: Int, min: Int = 0): Long =
        Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { clear(); set(y, m - 1, d, h, min) }.timeInMillis

    private fun kyiv(y: Int, m: Int, d: Int, h: Int, min: Int = 0): Long =
        Calendar.getInstance(kyivTimeZone()).apply { clear(); set(y, m - 1, d, h, min) }.timeInMillis

    // ---------------------------------------------------------------- night

    @Test fun stopsAreFixedFromMidnightToEightInKyiv() {
        for (day in listOf(Triple(2026, 12, 24), Triple(2027, 7, 15))) {
            val (y, m, d) = day
            assertFalse(NightStops.isFrozen(kyiv(y, m, d, 0) - 1)); assertTrue(NightStops.isFrozen(kyiv(y, m, d, 0)))
            assertTrue(NightStops.isFrozen(kyiv(y, m, d, 7, 59))); assertFalse(NightStops.isFrozen(kyiv(y, m, d, 8)))
            for (h in listOf(9, 12, 18, 23)) assertFalse("$h", NightStops.isFrozen(kyiv(y, m, d, h)))
        }
        // 22:00-06:00 UTC in winter, 21:00-05:00 UTC in summer
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 22, 23), (0..23).filter { NightStops.isFrozen(utc(2027, 1, 15, it)) })
        assertEquals(listOf(0, 1, 2, 3, 4, 21, 22, 23), (0..23).filter { NightStops.isFrozen(utc(2027, 7, 15, it)) })
    }

    /** 1H candles of a short that fell deep at 03:00 and came back by 08:00. */
    private fun nightDip(): List<Candle> {
        val start = kyiv(2026, 12, 23, 0)
        return (0..32).map { i ->
            val closesAt = i + 1 // hours after midnight of 23 December
            val c = if (closesAt in 27..28) 90.0 else 100.0
            Candle(start + i * hour, c, c + 0.5, c - 0.5, c, 1.0)
        }
    }

    @Test fun nightCandlesDoNotTightenTheStopInTheMorning() {
        val bars = nightDip() // the last one closes at 09:00 on 24 December
        assertEquals(kyiv(2026, 12, 24, 9), bars.last().time + hour)
        val entry = kyiv(2026, 12, 23, 18)
        val withNight = TradeReplay.ratchetAtrTrail(bars, entry, isLong = false, mult = 2.6)
        val without = TradeReplay.ratchetAtrTrail(bars, entry, isLong = false, mult = 2.6, skipNight = true)
        assertTrue("the dip pulled the stop down: $withNight", withNight < 97.0)
        assertTrue("only candles of the day count: $without", without > 100.0)
        // break-even of C4: +2R that existed only at night does not count, a +2R that is still there in the morning does
        val up = bars.map { it.copy(open = 200 - it.open, high = 200 - it.low, low = 200 - it.high, close = 200 - it.close) }
        assertEquals(2.0, TradeReplay.bestClosedR(up, entry, isLong = true, entry = 100.0, slDist = 5.0), 1e-9)
        assertEquals(0.0, TradeReplay.bestClosedR(up, entry, isLong = true, entry = 100.0, slDist = 5.0, skipNight = true), 1e-9)
        val stillThere = up.dropLast(1) + up.last().copy(close = 110.0, high = 110.5)
        assertEquals(2.0, TradeReplay.bestClosedR(stillThere, entry, isLong = true, entry = 100.0, slDist = 5.0, skipNight = true), 1e-9)
    }

    @Test fun firstTrailingLevelIsUsedOnlyWhenItHelps() {
        val bars = nightDip().take(20) // flat at 100, true range 1.0 every hour
        assertEquals(102.6, TradeReplay.entryAtrTrail(bars, 100.0, 103.5, isLong = false, mult = 2.6), 1e-9)
        assertEquals(97.4, TradeReplay.entryAtrTrail(bars, 100.0, 96.0, isLong = true, mult = 2.6), 1e-9)
        assertEquals("the initial stop is tighter", 0.0, TradeReplay.entryAtrTrail(bars, 100.0, 102.0, isLong = false, mult = 2.6), 1e-9)
        assertEquals("too close to the price", 0.0, TradeReplay.entryAtrTrail(bars, 102.4, 104.0, isLong = false, mult = 2.6), 1e-9)
        assertEquals("not enough candles", 0.0, TradeReplay.entryAtrTrail(bars.take(14), 100.0, 103.5, isLong = false, mult = 2.6), 1e-9)
    }

    // ---------------------------------------------------------------- risk of C4

    @Test fun riskOfC4FollowsTheCalmnessOfBtc() {
        assertEquals(1.0, RiskManager.c4CalmMult(2.4), 1e-9); assertEquals(0.8, RiskManager.c4CalmMult(3.0), 1e-9)
        assertEquals(1.5, RiskManager.c4CalmMult(1.6), 1e-9); assertEquals(1.5, RiskManager.c4CalmMult(0.9), 1e-9); assertEquals(0.5, RiskManager.c4CalmMult(6.0), 1e-9)
        for (unknown in listOf(0.0, -1.0, Double.NaN)) assertEquals(1.0, RiskManager.c4CalmMult(unknown), 1e-9)
        fun risk(mult: Double, losses: Boolean = false, base: Double = 2.0) = RiskManager.calculate(
            direction = "LONG", entryPrice = 100.0, tpPrice = 125.0, slPrice = 95.0, aiProb = 0.6, expectedEvR = 0.3,
            settings = AppSettings(depositUsdt = 1_000.0, riskC4Pct = base), ddBrake = DdBrakeStatus(), engineState = EngineRiskState("TURTLE_C4", guard3SlActive = losses),
            strategy = "TURTLE_C4", setupRiskMult = mult, symbol = "ETHUSDT"
        ).riskUsdt
        assertEquals(30.0, risk(1.5), 1e-6); assertEquals(20.0, risk(1.0), 1e-6); assertEquals(10.0, risk(0.5), 1e-6)
        assertEquals("three losses in a row", 15.0, risk(1.5, losses = true), 1e-6)
        assertEquals("restless BTC, careful profile and three losses", 2.5, risk(0.25, losses = true), 1e-6)
        assertEquals("never above 4.5%", 45.0, risk(1.5, base = 5.0), 1e-6)
    }

    /** Slow rise; [range] = (high - low) / close of every day, so ATR14 of closed days is about [range]. */
    private fun btcDays(now: Long, range: Double, last: Double = 1.0): List<Candle> {
        val day = 86_400_000L; val today = now / day * day
        return (0..300).map { i ->
            val c = 50_000.0 * Math.pow(1.0012, i.toDouble()) * (if (i >= 299) last else 1.0)
            Candle(today - (300 - i) * day, c, c * (1 + range / 2), c * (1 - range / 2), c, 1.0)
        }
    }

    @Test fun routerPausesC4WhileBtcSwings() {
        val now = System.currentTimeMillis(); val b = AppRuntime.brain
        val calm = b.computePro3AutopilotState(btcDays(now, 0.02), 0.0, c4CalmRisk = true)
        assertEquals("TURTLE_C4", calm.activeBaton); assertEquals(2.0, calm.btcAtr1dPct, 0.05); assertEquals(2.4 / calm.btcAtr1dPct, calm.c4RiskMult, 1e-9)
        assertTrue(calm.activeBatonUk, calm.activeBatonUk.contains("ризик ×1.22, ATR BTC 2.0%"))
        val wild = b.computePro3AutopilotState(btcDays(now, 0.05), 0.0, c4CalmRisk = true)
        assertEquals("USDT_SHIELD", wild.activeBaton); assertTrue(wild.activeBatonUk, wild.activeBatonUk.contains("денний хід BTC ${"%.1f".format(java.util.Locale.US, wild.btcAtr1dPct)}% > 4.5%"))
        // the rule is off: as before
        val off = b.computePro3AutopilotState(btcDays(now, 0.05), 0.0, c4CalmRisk = false)
        assertEquals("TURTLE_C4", off.activeBaton); assertEquals(1.0, off.c4RiskMult, 1e-9); assertFalse(off.activeBatonUk.contains("ризик"))
        // shorts are not affected by the swing of BTC
        assertEquals("S1_SHORT", b.computePro3AutopilotState(btcDays(now, 0.05, 0.93), 0.0, c4CalmRisk = true).activeBaton)
        val j = calm.toJson(); assertEquals(calm.btcAtr1dPct, j.getDouble("btcAtr1dPct"), 1e-9); assertEquals(calm.c4RiskMult, j.getDouble("c4RiskMult"), 1e-9)
    }

    // ---------------------------------------------------------------- whole path: candles -> signal

    private fun group(h1: List<Candle>): List<Candle> = h1.groupBy { it.time / (4 * hour) }.toSortedMap().map { (k, v) ->
        Candle(k * 4 * hour, v.first().open, v.maxOf { it.high }, v.minOf { it.low }, v.last().close, v.sumOf { it.volume })
    }

    /** [path]: hour index -> close. The last candle is the one that is still forming. */
    private fun hours(endMs: Long, n: Int, range: Double, vol: (Int) -> Double, path: (Int) -> Double): List<Candle> = (0..n).map { i ->
        val o = path(max(0, i - 1)); val c = path(i)
        Candle(endMs - (n - i) * hour, o, max(o, c) * (1 + range / 2), minOf(o, c) * (1 - range / 2), c, vol(i))
    }

    private fun eval(baton: String, h1: List<Candle>, btc: List<Candle>, now: Long, s: AppSettings, atr: Double = 0.0) = AppRuntime.brain.evaluateSymbol(
        symbol = "ETHUSDT", mexcSymbol = "ETH_USDT", candles1h = h1.takeLast(210), candles4h = group(h1).takeLast(120), btc1h = btc,
        ticker = TickerSnapshot("ETHUSDT", "ETH_USDT", h1.last().close, 0.0, 0L, 0.0, 9e8, 0.0, 8, now), settings = s, ddBrake = DdBrakeStatus(),
        engineStates = emptyMap(), activeBaton = baton, dynamicTop10Ranks = mapOf("ETHUSDT" to 2), nowMs = now, btcAtr1dPct = atr
    )

    @Test fun c4SignalCarriesItsRisk() {
        val close = utc(2026, 12, 23, 12); val now = close + 60_000L; val n = 500
        // flat market, a 4H breakout on volume and a higher 4H close after it
        val h1 = hours(close, n, 0.006, { if (it in n - 8 until n - 4) 9_000.0 else 1_000.0 }) { i ->
            when { i < n - 8 -> 100.0 + 0.3 * (i % 5 - 2); i < n - 4 -> 101.0 + (i - n + 8) * 0.6; else -> 103.0 + minOf(3, i - n + 4) * 0.2 }
        }
        val s = AppSettings(depositUsdt = 1_000.0)
        val calm = eval("TURTLE_C4", h1, h1, now, s, 1.6); assertNotNull(calm); calm!!
        assertEquals("TURTLE_C4", calm.strategy); assertEquals(3.0, calm.riskPct, 1e-6); assertEquals(30.0, calm.riskUsdt, 1e-6); assertEquals(1.5, calm.setupRiskMult, 1e-9)
        assertTrue(calm.aiRiskReason, calm.aiRiskReason.contains("ATR BTC 1.6% ×1.50"))
        assertEquals(calm.slPrice, calm.activeSlPrice, 1e-9); assertFalse(calm.trailingSlActive)
        assertEquals(1.2, eval("TURTLE_C4", h1, h1, now, s, 4.0)!!.riskPct, 1e-6)
        assertEquals("ATR of BTC is not known", 2.0, eval("TURTLE_C4", h1, h1, now, s)!!.riskPct, 1e-6)
        assertEquals("rule off", 2.0, eval("TURTLE_C4", h1, h1, now, s.copy(c4CalmRiskEnabled = false), 1.6)!!.riskPct, 1e-6)
        val careful = eval("TURTLE_C4", h1, h1, now, s.copy(safeProfileEnabled = true), 1.6)!!
        assertEquals(1.5, careful.riskPct, 1e-6); assertTrue(careful.aiRiskReason, careful.aiRiskReason.contains("Обережний ×0.50 • ATR BTC 1.6% ×1.50"))
        // the size is computed again for the price at which the user really entered, with the same multiplier
        assertEquals(3.0, RiskManager.calculateForSignal(calm, s, DdBrakeStatus(), EngineRiskState("TURTLE_C4")).riskPct, 1e-6)
    }

    @Test fun s1SignalNamesTheStopThatIsReallyActive() {
        val close = utc(2026, 12, 24, 4); val now = close + 60_000L; val n = 500 // 06:00 in Kyiv: stops stay as they are until 08:00
        val fall = hours(close, n, 0.003, { if (it >= n - 4 && it < n) 9_000.0 else 1_000.0 }) { i -> if (i < n - 4) 99.3 + 0.35 * (if (i % 8 < 4) i % 8 else 8 - i % 8) else 99.0 - minOf(3, i - n + 4) * 0.6 }
        val btc = hours(close, n, 0.004, { 1.0 }) { i -> 50_000.0 - i * 5 }
        val sig = eval("S1_SHORT", fall, btc, now, AppSettings(depositUsdt = 1_000.0), 9.0); assertNotNull(sig); sig!!
        val closed = fall.dropLast(1); val last14 = closed.takeLast(15).zipWithNext { a, b -> maxOf(b.high - b.low, abs(b.high - a.close), abs(b.low - a.close)) }.average()
        assertEquals(closed.last().close + 2.6 * last14, sig.activeSlPrice, 1e-9)
        assertTrue("${sig.activeSlPrice} < ${sig.slPrice}", sig.activeSlPrice < sig.slPrice); assertTrue(sig.trailingSlActive); assertEquals(now, sig.trailingSlUpdatedAt); assertFalse(sig.isInBreakeven())
        assertEquals("the size still comes from the 4H stop", 3.0, sig.riskPct, 1e-6)
        assertEquals("S1 does not depend on the calmness of BTC", 1.0, sig.setupRiskMult, 1e-9)
        val text = NightAlarm.textFor(listOf(sig)).second
        assertTrue(text, text.contains("SL ${PriceFmt.fmt(sig.activeSlPrice)}"))
        // the first look at open trades finds nothing to change
        assertEquals(null, AppRuntime.journal.also { it.addOrUpdateSignal(sig) }.updateTrailingSl(sig.id, TradeReplay.ratchetAtrTrail(closed, now, false, 2.6), "x"))
        // trailing switched off: the 4H stop
        val plain = eval("S1_SHORT", fall, btc, now, AppSettings(depositUsdt = 1_000.0, trailingStopEnabled = false))!!
        assertEquals(plain.slPrice, plain.activeSlPrice, 1e-9); assertFalse(plain.trailingSlActive)
    }

    // ---------------------------------------------------------------- settings and journal

    @Test fun bothRulesAreOnAfterTheUpdateAndCanBeSwitchedOff() {
        ctx.stored.edit().putBoolean("migratedV289Pro3Autonomous", true).putBoolean("migratedV289SpotFix22_60_70", true).putFloat("riskC4Pct", 1.8f).apply() // from v28.13
        var s = AppRuntime.prefs.load()
        assertTrue(s.c4CalmRiskEnabled); assertTrue(s.nightStopsFrozen); assertEquals("S1 3.0% / C4 0.9–2.7%", s.riskLabel())
        AppRuntime.saveSettingsFromJson("""{"c4CalmRiskEnabled":false,"nightStopsFrozen":false}""")
        s = AppRuntime.prefs.load(); assertFalse(s.c4CalmRiskEnabled); assertFalse(s.nightStopsFrozen); assertEquals("S1 3.0% / C4 1.8%", s.riskLabel())
        val j = s.toJson(); assertFalse(j.getBoolean("c4CalmRiskEnabled")); assertFalse(j.getBoolean("nightStopsFrozen"))
        // a backup keeps the choice; a backup of an older version has no such fields and the current choice stays
        ctx.stored.map.clear(); assertFalse(AppRuntime.prefs.restoreState(JSONObject().put("settings", j)).nightStopsFrozen)
        ctx.stored.map.clear(); assertTrue(AppRuntime.prefs.restoreState(JSONObject().put("settings", JSONObject().put("depositUsdt", 500.0))).nightStopsFrozen)
    }

    @Test fun drawdownInPercentKnowsTheRiskOfTheTrade() {
        val t0 = System.currentTimeMillis() + 1_000L
        fun closed(id: String, mult: Double, r: Double, at: Long) = SignalRecord(
            id = id, symbol = "ETHUSDT", mexcSymbol = "ETH_USDT", strategy = "TURTLE_C4", direction = "LONG", session = "", aiProb = 0.6, expectedEvR = 0.3,
            entryPrice = 100.0, makerEntryPrice = 100.0, tpPrice = 0.0, slPrice = 95.0, makerFilled = true, status = "LOSS", createdAt = t0, exitAt = at, pnlR = r, setupRiskMult = mult
        )
        AppRuntime.journal.addOrUpdateSignal(closed("a", 1.5, -1.0, t0 + 1)); AppRuntime.journal.addOrUpdateSignal(closed("b", 0.5, -1.0, t0 + 2))
        val dd = AppRuntime.journal.getDdBrakeStatus(AppRuntime.prefs.load())
        assertEquals(-2.0, dd.ddRFromPeak, 1e-9); assertEquals((3.0 + 1.0) * 0.85, dd.ddPctFromHwm, 1e-6)
    }

    @Test fun screenShowsWhatC4WouldRiskToday() {
        AppRuntime.spotBarbell = SpotBarbellStatus(btcAtr1dPct = 1.92, c4RiskMult = 1.25)
        val rs = AppRuntime.buildFullStateJson().getJSONObject("riskSummary")
        assertEquals(2.5, rs.getDouble("riskC4NowPct"), 1e-9); assertEquals(NightStops.isFrozen(System.currentTimeMillis()), rs.getBoolean("stopsFrozenNow"))
        AppRuntime.spotBarbell = SpotBarbellStatus()
    }
}
