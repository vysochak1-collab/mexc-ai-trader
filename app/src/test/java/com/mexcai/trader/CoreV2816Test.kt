package com.mexcai.trader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** v28.16, rules for a long decline: S1 on weak coins above EMA50 of BTC, the 40-candle stop and 30 days of C4, Spot only while EMA200 rises. */
class CoreV2816Test {
    private val ctx = TestPhone.ctx
    private val hour = 3_600_000L
    private val day = 86_400_000L
    private val close = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { clear(); set(2026, 11, 24, 12, 0) }.timeInMillis
    private val now = close + 60_000L
    private val rules = AppSettings(depositUsdt = 1_000.0)
    private val oldRules = rules.copy(declineRulesEnabled = false)

    @Before fun reset() {
        AppRuntime.ensureInit(ctx)
        ctx.stored.map.clear()
        AppRuntime.journal.clearJournalPreserveSettings()
    }

    /** [n] closed days and today's candle, which is still forming and must not matter. */
    private fun days(n: Int, today: Double = 1.0, price: (Int) -> Double): List<Candle> = (0..n).map { i ->
        val c = if (i < n) price(i) else price(n - 1) * today
        Candle(now / day * day - (n - i) * day, c, c * 1.01, c * 0.99, c, 1.0)
    }

    // ---------------------------------------------------------------- which coins S1 may short above EMA50 of BTC

    @Test fun weakCoinIsBelowItsEma50AndBehindBtc() {
        val b = AppRuntime.brain; val flat = days(520) { 50_000.0 }
        val falling = days(150) { 100.0 * 0.995.pow(it) }; val rising = days(150) { 100.0 * 1.005.pow(it) }
        assertEquals(true, b.isWeakAgainstBtc(falling, flat, now)); assertEquals(false, b.isWeakAgainstBtc(rising, flat, now))
        assertEquals("BTC fell even more", false, b.isWeakAgainstBtc(falling, days(520) { 50_000.0 * 0.99.pow(it) }, now))
        assertEquals("behind BTC, but above its own EMA50", false, b.isWeakAgainstBtc(rising, days(520) { 50_000.0 * 1.01.pow(it) }, now))
        assertEquals("today's candle is not finished", true, b.isWeakAgainstBtc(days(150, today = 3.0) { 100.0 * 0.995.pow(it) }, flat, now))
        assertEquals("a coin that costs less than a millionth", true, b.isWeakAgainstBtc(days(150) { 1e-7 * 0.995.pow(it) }, flat, now))
        assertEquals(true, b.isWeakAgainstBtc(days(51) { 100.0 * 0.995.pow(it) }, flat, now))
        assertNull("a new coin", b.isWeakAgainstBtc(days(50) { 100.0 * 0.995.pow(it) }, flat, now))
        assertNull("no trades yesterday", b.isWeakAgainstBtc(falling.dropLast(2), flat, now)); assertNull(b.isWeakAgainstBtc(emptyList(), flat, now))
    }

    // ---------------------------------------------------------------- router

    private fun route(d: List<Candle>, on: Boolean, prevSpot: Boolean = false, known: Boolean = true) =
        AppRuntime.brain.computePro3AutopilotState(d, 0.0, prevSpotTriggerOn = prevSpot, nQualSpot = 8, nQualKnown = known, nowMs = now, declineRules = on)

    /** A long decline, a rally of 60 days that lifts EMA50 above EMA200, a dip of 20 days and a quick rebound. */
    private fun rallyInDecline() = days(519) { i ->
        60_000.0 * 0.9975.pow(min(i + 1, 431)) * 1.008.pow((i - 430).coerceIn(0, 60)) * 0.985.pow((i - 490).coerceIn(0, 20)) * 1.03.pow((i - 510).coerceIn(0, 8))
    }

    @Test fun spotWaitsUntilEma200Rises() {
        val case = rallyInDecline(); val seen = route(case, false)
        assertTrue("${seen.distPct}", seen.ema50AboveEma200 && !seen.ema200Rising && seen.distPct in 6.0..14.9 && seen.btcVol20dPct < 65.0)
        val before = route(case, false); assertEquals("SPOT_CC", before.activeBaton); assertEquals(false, before.s1OnWeakCoins)
        val after = route(case, true); assertFalse(after.spotTriggerOn); assertEquals("TURTLE_C4", after.activeBaton); assertTrue(after.s1OnWeakCoins)
        assertTrue(after.spotPlanUk, after.spotPlanUk.contains("EMA200 росте")); assertTrue(after.activeBatonUk, after.activeBatonUk.contains("S1 на слабких монетах"))
        assertEquals("nothing to wait for: Spot is not due", "TURTLE_C4", route(case, true, known = false).activeBaton); assertEquals("USDT_SHIELD", route(case, false, known = false).activeBaton)
        assertTrue("a cycle that has started goes on", route(case, true, prevSpot = true).spotTriggerOn)
        val growth = (0..60).map { k -> days(519) { i -> 30_000.0 * 1.0015.pow(i) * (1 + 0.0025 * max(0, i - 519 + k)) } }.first { route(it, false).activeBaton == "SPOT_CC" }
        assertTrue(route(growth, true).ema200Rising); assertEquals("SPOT_CC", route(growth, true).activeBaton)
    }

    @Test fun stopOfC4LooksBackFortyCandlesInABearMarket() {
        val bear = days(519) { 60_000.0 * 0.998.pow(it) }; val bull = days(519) { 30_000.0 * 1.001.pow(it) }
        assertEquals(40, route(bear, true).c4TrailBars); assertEquals(60, route(bear, false).c4TrailBars)
        assertEquals(60, route(bull, true).c4TrailBars); assertEquals("before the first scan", 60, SpotBarbellStatus().c4TrailBars)
        assertEquals("S1_SHORT", route(bear, true).activeBaton); assertFalse("S1 trades all coins there", route(bear, true).s1OnWeakCoins)
        val j = route(bear, true).toJson(); assertEquals(40, j.getInt("c4TrailBars")); assertFalse(j.getBoolean("ema200Rising"))
        // the 20 extra days are only there to compare EMA200 with its past value: EMA50, EMA200 and Vol20 do not change
        val a = route(bear, true); val c = route(bear.takeLast(500), true)
        assertEquals(c.btcEma50_1d, a.btcEma50_1d, 0.0); assertEquals(c.btcEma200_1d, a.btcEma200_1d, 0.0); assertEquals(c.btcVol20dPct, a.btcVol20dPct, 0.0)
    }

    // ---------------------------------------------------------------- signals

    private val n = 700

    private fun hours(range: Double, vol: (Int) -> Double, path: (Int) -> Double): List<Candle> = (0..n).map { i ->
        val o = path(max(0, i - 1)); val c = path(i)
        Candle(close - (n - i) * hour, o, max(o, c) * (1 + range / 2), min(o, c) * (1 - range / 2), c, vol(i))
    }

    private fun group(h1: List<Candle>): List<Candle> = h1.groupBy { it.time / (4 * hour) }.toSortedMap().map { (k, v) ->
        Candle(k * 4 * hour, v.first().open, v.maxOf { it.high }, v.minOf { it.low }, v.last().close, v.sumOf { it.volume })
    }

    private val btcFalls = hours(0.004, { 1.0 }) { i -> 50_000.0 - i * 5 }

    private fun eval(sym: String, h1: List<Candle>, baton: String, s: AppSettings = rules, bars: Int = 60, top: Boolean = true, weak: (() -> Boolean)?) = AppRuntime.brain.evaluateSymbol(
        symbol = sym, mexcSymbol = sym, candles1h = h1.takeLast(210), candles4h = group(h1).takeLast(120), btc1h = btcFalls,
        ticker = TickerSnapshot(sym, sym, h1.last().close, 0.0, 0L, 0.0, 9e8, 0.0, 8, now), settings = s, ddBrake = DdBrakeStatus(), engineStates = emptyMap(),
        activeBaton = baton, dynamicTop10Ranks = if (top) mapOf(sym to 2) else emptyMap(), nowMs = now, c4TrailBars = bars, weakCoin = weak
    )

    private val breakdown = hours(0.004, { if (it in n - 4 until n) 9_000.0 else 1_000.0 }) { i ->
        when { i < n - 124 -> 100.0 + 5.0 * sin((i - n + 124) / 26.0); i < n - 4 -> 99.5 + 0.25 * (if (i % 8 < 4) i % 8 else 8 - i % 8); else -> 99.0 - min(3, i - n + 4) * 0.7 }
    }
    private val breakout = hours(0.006, { if (it in n - 8 until n - 4) 9_000.0 else 1_000.0 }) { i ->
        when { i < n - 8 -> 100.0 + 0.3 * (i % 5 - 2); i < n - 4 -> 101.0 + (i - n + 8) * 0.6; else -> 103.0 + min(3, i - n + 4) * 0.2 }
    }

    @Test fun s1ShortsAWeakCoinInThePhaseOfC4() {
        val usual = eval("ETHUSDT", breakdown, "S1_SHORT", weak = null); assertNotNull(usual); usual!!
        var asked = 0; var broke = 0
        val sig = eval("ETHUSDT", breakdown, "TURTLE_C4", top = false) { asked++; true }; assertNotNull(sig); sig!!
        assertEquals(1, asked); assertEquals("S1_SHORT", sig.strategy); assertEquals("SHORT", sig.direction); assertEquals("TURTLE_C4", sig.marketRegime)
        assertEquals(usual.slPrice, sig.slPrice, 0.0); assertEquals(usual.activeSlPrice, sig.activeSlPrice, 0.0); assertEquals(usual.tpPrice, sig.tpPrice, 0.0)
        assertEquals(usual.riskUsdt, sig.riskUsdt, 0.0); assertEquals(240, sig.maxHoldHours); assertTrue(sig.note, sig.note.contains("слабка монета"))
        assertFalse(usual.note, usual.note.contains("слабка"))
        assertNull("a strong coin", eval("ETHUSDT", breakdown, "TURTLE_C4") { false }); assertNull("the rules are off", eval("ETHUSDT", breakdown, "TURTLE_C4", weak = null))
        assertNull("BTC itself", eval("BTCUSDT", breakdown, "TURTLE_C4") { true }); assertNull("storm", eval("ETHUSDT", breakdown, "USDT_SHIELD") { true })
        asked = 0; assertNull(eval("ETHUSDT", hours(0.004, { 1_000.0 }) { 100.0 }, "TURTLE_C4") { asked++; true }); assertEquals("daily candles are not loaded without a signal", 0, asked)
        // the breakdown counts for the breadth also when the coin itself is not weak
        AppRuntime.brain.evaluateSymbol("ETHUSDT", "ETH_USDT", breakdown.takeLast(210), group(breakdown).takeLast(120), btcFalls, null, rules, DdBrakeStatus(), emptyMap(), "TURTLE_C4", onRawS1Breakdown = { broke++ }, nowMs = now, weakCoin = { false })
        assertEquals(1, broke)
    }

    @Test fun c4IsHeldForThirtyDays() {
        val sig = eval("ETHUSDT", breakout, "TURTLE_C4", bars = 40) { true }; assertNotNull(sig); sig!!
        assertEquals("TURTLE_C4", sig.strategy); assertEquals(720, sig.maxHoldHours); assertTrue(sig.tpReason, sig.tpReason.contains("за мінімумом 40 свічок 4H")); assertTrue(sig.note, sig.note.contains("(до 30д)"))
        val old = eval("ETHUSDT", breakout, "TURTLE_C4", oldRules, weak = null)!!
        assertEquals(1440, old.maxHoldHours); assertTrue(old.tpReason, old.tpReason.contains("Donchian-10D Low (60×4H)")); assertTrue(old.note, old.note.contains("(до 60д)"))
        assertEquals("only the holding time differs", old.slPrice, sig.slPrice, 0.0); assertEquals(old.riskUsdt, sig.riskUsdt, 0.0)
        // a trade that was opened before the update keeps the 60 days it was opened with
        assertEquals(1440, SignalRecord.fromJson(old.toJson()).maxHoldHours)
    }

    // ---------------------------------------------------------------- settings

    @Test fun rulesAreOnAfterTheUpdateAndCanBeSwitchedOff() {
        ctx.stored.edit().putBoolean("migratedV289Pro3Autonomous", true).putBoolean("migratedV289SpotFix22_60_70", true).apply() // from v28.15
        assertTrue(AppRuntime.prefs.load().declineRulesEnabled)
        AppRuntime.saveSettingsFromJson("""{"declineRulesEnabled":false}"""); val s = AppRuntime.prefs.load(); assertFalse(s.declineRulesEnabled); assertTrue(s.c4CalmRiskEnabled); assertTrue(s.nightStopsFrozen)
        val j = s.toJson(); assertFalse(j.getBoolean("declineRulesEnabled"))
        ctx.stored.map.clear(); assertFalse(AppRuntime.prefs.restoreState(JSONObject().put("settings", j)).declineRulesEnabled)
        ctx.stored.map.clear(); assertTrue("a backup of v28.15", AppRuntime.prefs.restoreState(JSONObject().put("settings", JSONObject().put("depositUsdt", 500.0))).declineRulesEnabled)
    }
}
