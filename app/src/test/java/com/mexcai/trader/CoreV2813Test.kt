package com.mexcai.trader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone

/** v28.13: separate risk for S1 and Turtle-C4, loud alarm for night signals. */
class CoreV2813Test {
    private val ctx = TestPhone.ctx

    @Before fun reset() {
        AppRuntime.ensureInit(ctx)
        ctx.stored.map.clear()
        AppRuntime.journal.clearJournalPreserveSettings()
    }

    private fun plan(strategy: String, s: AppSettings = AppSettings(depositUsdt = 1_000.0), losses: Boolean = false, profile: Double = 1.0): RiskPlan {
        val short = strategy == "S1_SHORT"
        return RiskManager.calculate(
            direction = if (short) "SHORT" else "LONG", entryPrice = 100.0, tpPrice = if (short) 82.0 else 125.0, slPrice = if (short) 103.0 else 95.0,
            aiProb = 0.6, expectedEvR = 0.3, settings = s, ddBrake = DdBrakeStatus(),
            engineState = EngineRiskState(strategy, guard3SlActive = losses), strategy = strategy, setupRiskMult = profile, symbol = "ETHUSDT"
        )
    }

    @Test fun eachStrategyUsesItsOwnRisk() {
        val s1 = plan("S1_SHORT"); val c4 = plan("TURTLE_C4")
        assertEquals(30.0, s1.riskUsdt, 1e-6); assertEquals(3.0, s1.riskPct, 1e-6)
        assertEquals(20.0, c4.riskUsdt, 1e-6); assertEquals(2.0, c4.riskPct, 1e-6)
        // the loss at the stop, fees included, is exactly the planned one
        assertEquals(30.0, s1.positionSizeUsdt * (0.03 + 0.0004), 1e-6)
        assertEquals(20.0, c4.positionSizeUsdt * (0.05 + 0.0004), 1e-6)
        // three losses in a row halve it, the careful profile halves Turtle-C4 once more
        assertEquals(15.0, plan("S1_SHORT", losses = true).riskUsdt, 1e-6)
        assertEquals(5.0, plan("TURTLE_C4", losses = true, profile = 0.5).riskUsdt, 1e-6)
        val own = AppSettings(depositUsdt = 1_000.0, riskS1Pct = 1.5, riskC4Pct = 0.8)
        assertEquals(15.0, plan("S1_SHORT", own).riskUsdt, 1e-6); assertEquals(8.0, plan("TURTLE_C4", own).riskUsdt, 1e-6)
    }

    @Test fun oldSingleRiskIsSplitOnceAndKeepsItsScale() {
        assertEquals(Pair(3.0, 2.0), AppSettings.splitOldRisk(2.2)); assertEquals(Pair(1.5, 1.0), AppSettings.splitOldRisk(1.1))
        // update over v28.12: only the old key is stored
        ctx.stored.edit().putBoolean("migratedV289Pro3Autonomous", true).putBoolean("migratedV289SpotFix22_60_70", true).putFloat("maxRiskPct", 1.1f).apply()
        var s = AppRuntime.prefs.load()
        assertEquals(1.5, s.riskS1Pct, 1e-9); assertEquals(1.0, s.riskC4Pct, 1e-9)
        // from now on the two new numbers decide
        AppRuntime.saveSettingsFromJson("""{"riskS1Pct":2.7,"riskC4Pct":1.9}""")
        s = AppRuntime.prefs.load()
        assertEquals(2.7, s.riskS1Pct, 1e-9); assertEquals(1.9, s.riskC4Pct, 1e-9); assertEquals("S1 2.7% / C4 1.9%", s.copy(c4CalmRiskEnabled = false).riskLabel())
        // new installation
        ctx.stored.map.clear(); s = AppRuntime.prefs.load()
        assertEquals(3.0, s.riskS1Pct, 1e-9); assertEquals(2.0, s.riskC4Pct, 1e-9); assertTrue(s.nightAlarmEnabled)
    }

    @Test fun backupOfV2812RestoresItsRiskAsTwoNumbers() {
        val state = JSONObject().put("settings", JSONObject().put("depositUsdt", 5_000.0).put("maxRiskPct", 2.2))
        val s = AppRuntime.prefs.restoreState(state)
        assertEquals(3.0, s.riskS1Pct, 1e-9); assertEquals(2.0, s.riskC4Pct, 1e-9); assertEquals(5_000.0, s.depositUsdt, 0.01)
    }

    @Test fun drawdownInPercentUsesTheRiskOfEachStrategy() {
        val t0 = System.currentTimeMillis() + 1_000L // after the reset made by clearJournal
        fun closed(id: String, strat: String, r: Double, at: Long) = SignalRecord(
            id = id, symbol = "ETHUSDT", mexcSymbol = "ETH_USDT", strategy = strat, direction = if (strat == "S1_SHORT") "SHORT" else "LONG", session = "",
            aiProb = 0.6, expectedEvR = 0.3, entryPrice = 100.0, makerEntryPrice = 100.0, tpPrice = 0.0, slPrice = 95.0, makerFilled = true,
            status = if (r > 0) "WIN" else "LOSS", createdAt = t0, exitAt = at, pnlR = r
        )
        AppRuntime.journal.addOrUpdateSignal(closed("a", "S1_SHORT", 2.0, t0 + 1)); AppRuntime.journal.addOrUpdateSignal(closed("b", "S1_SHORT", -1.0, t0 + 2))
        AppRuntime.journal.addOrUpdateSignal(closed("c", "TURTLE_C4", -1.0, t0 + 3))
        val dd = AppRuntime.journal.getDdBrakeStatus(AppRuntime.prefs.load())
        assertEquals(-2.0, dd.ddRFromPeak, 1e-9); assertEquals((3.0 + 2.0) * 0.85, dd.ddPctFromHwm, 1e-6)
    }

    private fun kyiv(y: Int, m: Int, d: Int, h: Int, min: Int = 0): Long =
        Calendar.getInstance(kyivTimeZone()).apply { clear(); set(y, m - 1, d, h, min) }.timeInMillis

    private fun utc(y: Int, m: Int, d: Int, h: Int, min: Int = 0): Long =
        Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { clear(); set(y, m - 1, d, h, min) }.timeInMillis

    @Test fun nightIsKyivTimeInWinterAndSummer() {
        for (h in listOf(23, 0, 2, 6, 7)) assertTrue("$h", NightAlarm.isNight(kyiv(2026, 12, 23, h)))
        for (h in listOf(8, 10, 14, 18, 22)) assertFalse("$h", NightAlarm.isNight(kyiv(2026, 12, 23, h)))
        assertTrue(NightAlarm.isNight(kyiv(2026, 12, 23, 7, 59)))
        // 4H closes that wake up: 00 and 04 UTC in winter (02:00, 06:00), 00, 04 and 20 UTC in summer (03:00, 07:00, 23:00)
        assertEquals(listOf(0, 4), (0..20 step 4).filter { NightAlarm.isNight(utc(2027, 1, 15, it, 1)) })
        assertEquals(listOf(0, 4, 20), (0..20 step 4).filter { NightAlarm.isNight(utc(2027, 7, 15, it, 1)) })
    }

    @Test fun alarmTextNamesTheTradeAndTheLastMoment() {
        fun sig(sym: String, dir: String, e: Double, sl: Double, at: Long) = SignalRecord(
            id = sym, symbol = sym, mexcSymbol = sym, strategy = "S1_SHORT", direction = dir, session = "", aiProb = 0.6, expectedEvR = 0.3,
            entryPrice = e, makerEntryPrice = e, tpPrice = 0.0, slPrice = sl, createdAt = at
        )
        val at = utc(2027, 1, 15, 0, 2)
        assertEquals(utc(2027, 1, 15, 1, 30), NightAlarm.entryValidUntil(at))
        val one = NightAlarm.textFor(listOf(sig("ZECUSDT", "SHORT", 41.25, 42.4, at)))
        assertEquals("⏰ Новий сигнал: ZECUSDT SHORT", one.first)
        assertEquals("ZECUSDT SHORT • вхід ≈ 41.2500 • SL 42.4000\nВхід дійсний до 03:30", one.second)
        val two = NightAlarm.textFor(listOf(sig("ZECUSDT", "SHORT", 41.25, 42.4, at), sig("PEPEUSDT", "SHORT", 0.0000038891, 0.0000039891, at)))
        assertEquals("⏰ Нові сигнали: 2", two.first); assertTrue(two.second, two.second.contains("PEPEUSDT SHORT • вхід ≈ 0.0000038891"))
    }
}
