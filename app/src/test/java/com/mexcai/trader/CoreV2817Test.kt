package com.mexcai.trader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Calendar
import java.util.TimeZone

/** v28.17: the sum to put (margin in dollars) is said in plain sight everywhere a signal is shown. */
class CoreV2817Test {
    private val at = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { clear(); set(2026, 11, 28, 0, 1) }.timeInMillis
    private fun sig(sym: String = "XRPUSDT", margin: Double = 0.0, lev: Int = 10) = SignalRecord(
        id = sym, symbol = sym, mexcSymbol = sym, strategy = "S1_SHORT", direction = "SHORT", session = "", aiProb = 0.6, expectedEvR = 0.3,
        entryPrice = 0.789, makerEntryPrice = 0.789, tpPrice = 0.67344, slPrice = 0.80826, createdAt = at,
        aiLeverage = lev, marginUsdt = margin, positionSizeUsdt = margin * lev, status = "TRACKING", entryTimingStatus = "PLACE_NOW"
    )

    @Test fun moneyIsShort() {
        assertEquals("$118.10", PriceFmt.usd(118.1)); assertEquals("$7.05", PriceFmt.usd(7.05)); assertEquals("$1181", PriceFmt.usd(1181.0))
        assertEquals("$0.00", PriceFmt.usd(Double.NaN)); assertEquals("$0.00", PriceFmt.usd(0.0))
    }

    @Test fun stakeNamesTheMarginAndTheLeverage() {
        assertEquals("$118.10 × 10x", sig(margin = 118.1).stakeText())
        assertEquals("nothing to say before the size is known", "", sig().stakeText())
        // the numbers come from the same risk plan as before: 3 % of $1000 with a stop 2.44 % away
        val s = sig(); val plan = RiskManager.calculateForSignal(s, AppSettings(depositUsdt = 1_000.0), DdBrakeStatus(), EngineRiskState("S1_SHORT")); val sized = s.withRiskPlan(plan)
        assertEquals(30.0, plan.riskUsdt, 0.01); assertEquals(plan.positionSizeUsdt / plan.leverage, plan.marginUsdt, 0.01)
        assertEquals("${PriceFmt.usd(plan.marginUsdt)} × ${plan.leverage}x", sized.stakeText())
    }

    @Test fun nightAlarmSaysHowMuchToPut() {
        val (title, text) = NightAlarm.textFor(listOf(sig(margin = 118.1), sig("LINKUSDT", 106.85)))
        assertEquals("⏰ Нові сигнали: 2", title)
        assertTrue(text, text.startsWith("XRPUSDT SHORT • 💰 маржа $118.10 × 10x • вхід ≈ 0.789000 • SL 0.808260\nLINKUSDT SHORT • 💰 маржа $106.85 × 10x"))
        assertTrue(text, text.endsWith("Вхід дійсний до 03:30"))
    }

    @Test fun sumToPutIsOfferedOnlyWhileTheEntryIsValid() {
        assertTrue(sig(margin = 118.1).entryIsOpen())
        assertFalse("90 minutes are over or the price ran away", sig(margin = 118.1).copy(entryTimingStatus = "CHASE_GUARD").entryIsOpen())
        assertFalse(sig(margin = 118.1).copy(userEntered = true, status = "ACTIVE_USER").entryIsOpen())
        assertFalse(sig(margin = 118.1).copy(status = "WIN").entryIsOpen())
    }

    @Test fun pagesShowTheMargin() {
        val dir = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }
        val page = File(dir, "chart_ui.html").readText()
        assertTrue(page.contains("id=\"stakeStrip\"")); assertTrue(page.contains("Ставити (маржа)")); assertTrue(page.contains("id=\"csRmMargin\""))
        // the block stands above the levels, not at the bottom of the card
        val card = page.substring(page.indexOf("class=\"sig-card "), page.indexOf("sig-ex-btn", page.indexOf("class=\"sig-card ")))
        assertTrue(card.indexOf("Ставити (маржа)") in 1 until card.indexOf("lvl-grid"))
        val pc = File(dir, "pc_dashboard.html").readText(); assertTrue(pc.contains("Ставити (маржа)"))
        assertEquals("both PC pages are the same", pc, listOf(File("../pc-client/index.html"), File("pc-client/index.html")).first { it.isFile }.readText())
    }
}
