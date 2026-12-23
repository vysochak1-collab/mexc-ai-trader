package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

class CoreV2812Test {
    companion object {
        private val dir: File = TestPhone.dir
        private val ctx = TestPhone.ctx
    }

    @Before fun reset() {
        AppRuntime.ensureInit(ctx)
        AppRuntime.journal.clearJournalPreserveSettings()
        ctx.stored.map.clear()
        AppRuntime.recentS1Breakouts.clear()
        AppRuntime.latestTickers.clear()
    }

    private fun trade(
        id: String, sym: String, strat: String = "TURTLE_C4", status: String = "TRACKING", created: Long = System.currentTimeMillis(),
        pnlUsdt: Double = 0.0, pnlR: Double = 0.0, exitAt: Long = 0L, user: Boolean = false
    ) = SignalRecord(
        id = id, symbol = sym, mexcSymbol = sym, strategy = strat, direction = if (strat == "S1_SHORT") "SHORT" else "LONG", session = "",
        aiProb = 0.6, expectedEvR = 0.3, entryPrice = 100.0, makerEntryPrice = 100.0, tpPrice = 0.0,
        slPrice = if (strat == "S1_SHORT") 103.0 else 95.0, makerFilled = true, status = status, createdAt = created,
        pnlUsdt = pnlUsdt, pnlR = pnlR, exitAt = exitAt, userEntered = user
    )

    // ---------------------------------------------------------------- price format

    @Test fun cheapCoinsKeepTheirDigits() {
        assertEquals("0.0000038891", PriceFmt.fmt(0.0000038891))
        assertEquals("0.000031230", PriceFmt.fmt(0.00003123))
        assertEquals("0.234567", PriceFmt.fmt(0.234567))
        assertEquals("7.5390", PriceFmt.fmt(7.539))
        assertEquals("45275.30", PriceFmt.fmt(45275.3))
        for (p in listOf(3.8891e-6, 9.99999e-5, 0.0123456, 0.99999, 1.0, 999.99, 1000.0, 98765.4)) {
            assertEquals("relative error of $p", 0.0, PriceFmt.fmt(p).toDouble() / p - 1.0, 6e-5)
        }
        assertEquals("0.00", PriceFmt.fmt(0.0))
    }

    // ---------------------------------------------------------------- Spot is skipped with 3+ open Turtle-C4 trades

    /** 300 days: slow rise, then a push so that BTC is about 9% above its EMA50 with EMA50 above EMA200. */
    private fun btcDays(now: Long, lastFactor: Double = 1.0): List<Candle> {
        val day = 86_400_000L
        val today = now / day * day
        return (0..300).map { i ->
            val c = (50_000.0 * Math.pow(1.0012, i.toDouble()) * (if (i > 285) 1.0 + 0.009 * (i - 285) else 1.0)) * (if (i >= 299) lastFactor else 1.0)
            Candle(today - (300 - i) * day, c, c * 1.01, c * 0.99, c, 1.0)
        }
    }

    private fun coin(s: String, score: Double) = SpotCoinCandidate(s, score, 0.7, 1.0, 0.985, 0.9, false, true)
    private val alts = listOf("SOLUSDT", "ETHUSDT", "XRPUSDT", "SUIUSDT", "LINKUSDT", "UNIUSDT").mapIndexed { i, s -> coin(s, 9.0 - i) }

    @Test fun spotCycleIsSkippedAndTheDecisionIsKept() {
        val now = System.currentTimeMillis()
        val btc = btcDays(now)
        val b = AppRuntime.brain
        val normal = b.computePro3AutopilotState(btc, 0.0, false, alts, 6, openC4Count = 2, spotSkipC4Count = 3)
        assertTrue("dist=${normal.distPct}", normal.distPct in 6.0..15.0)
        assertTrue(normal.spotTriggerOn); assertEquals("SPOT_CC", normal.activeBaton); assertEquals(0, normal.spotSkippedC4)
        assertEquals(75.0, normal.spotAllocPct, 1e-9); assertTrue(normal.spotPlanUk.contains("SOL"))

        val skipped = b.computePro3AutopilotState(btc, 0.0, false, alts, 6, openC4Count = 3, spotSkipC4Count = 3)
        assertTrue(skipped.spotTriggerOn); assertEquals("SPOT_CC", skipped.activeBaton); assertEquals(3, skipped.spotSkippedC4)
        assertEquals(0.0, skipped.spotAllocPct, 1e-9); assertTrue(skipped.spotPlanUk.contains("пропущено"))

        // Trades close later: the cycle stays skipped. A bought cycle stays bought when more C4 trades exist.
        assertEquals(3, b.computePro3AutopilotState(btc, 0.0, true, alts, 6, openC4Count = 0, spotSkipC4Count = 3, prevSpotSkippedC4 = 3).spotSkippedC4)
        assertEquals(0, b.computePro3AutopilotState(btc, 0.0, true, alts, 6, openC4Count = 5, spotSkipC4Count = 3).spotSkippedC4)
        // Rule off
        assertEquals(0, b.computePro3AutopilotState(btc, 0.0, false, alts, 6, openC4Count = 7, spotSkipC4Count = 0).spotSkippedC4)
        // BTC back under EMA50 ends the cycle and clears the mark
        val ended = b.computePro3AutopilotState(btcDays(now, 0.8), 0.0, true, alts, 6, prevSpotSkippedC4 = 4)
        assertFalse(ended.spotTriggerOn); assertEquals(0, ended.spotSkippedC4)
    }

    @Test fun noNewLongsWhileTheAltListIsUnknown() {
        val now = System.currentTimeMillis()
        val s = AppRuntime.brain.computePro3AutopilotState(btcDays(now), 0.0, false, emptyList(), 0, nQualKnown = false)
        assertEquals("USDT_SHIELD", s.activeBaton)
        // "sell" hints only make sense while coins are held
        assertEquals("", AppRuntime.brain.computePro3AutopilotState(btcDays(now, 0.8), 0.0, false, emptyList(), 0, listOf("SOLUSDT")).spotExitAlertsUk)
        assertEquals("TURTLE_C4", AppRuntime.brain.computePro3AutopilotState(btcDays(now), 0.0, false, emptyList(), 0).activeBaton)
    }

    @Test fun openC4CountIncludesBreakEvenTrades() {
        AppRuntime.journal.addOrUpdateSignal(trade("a", "ETHUSDT"))
        AppRuntime.journal.addOrUpdateSignal(trade("b", "SOLUSDT").copy(slMovedToBe = true, activeSlPrice = 101.0))
        AppRuntime.journal.addOrUpdateSignal(trade("c", "XRPUSDT", status = "ACTIVE_USER", user = true))
        AppRuntime.journal.addOrUpdateSignal(trade("d", "ADAUSDT", strat = "S1_SHORT"))
        AppRuntime.journal.addOrUpdateSignal(trade("e", "SUIUSDT", status = "LOSS"))
        assertEquals(3, AppRuntime.journal.countOpenByEngine("TURTLE_C4"))
    }

    @Test fun entryConfirmedOnTheChartUsesTheTrackedTrade() {
        AppRuntime.latestTickers["ETHUSDT"] = tick("ETHUSDT", 100.0)
        AppRuntime.journal.addOrUpdateSignal(trade("scan1", "ETHUSDT"))
        val chartCopy = trade("chart2", "ETHUSDT") // the chart evaluates the coin again and gets another id
        assertNull(AppRuntime.validateUserEntry(chartCopy, 100.5))
        val saved = AppRuntime.confirmUserEntry(chartCopy, 100.5)
        assertEquals("scan1", saved.id); assertEquals("ACTIVE_USER", saved.status); assertEquals(1, AppRuntime.journal.countOpenByEngine("TURTLE_C4"))
        assertNotNull(AppRuntime.validateUserEntry(trade("chart3", "ETHUSDT"), 100.5))
        AppRuntime.confirmUserExit("scan1", 103.0)
        assertNotNull(AppRuntime.validateUserEntry(AppRuntime.journal.findById("scan1")!!, 100.5)) // closed trades stay closed
        // no tracked trade: the setup from the chart is recorded as a new one
        assertNull(AppRuntime.validateUserEntry(trade("chart4", "SOLUSDT"), 100.0)); AppRuntime.confirmUserEntry(trade("chart4", "SOLUSDT"), 100.0)
        assertEquals("ACTIVE_USER", AppRuntime.journal.findById("chart4")!!.status)
    }

    // ---------------------------------------------------------------- manual deposit ceiling

    @Test fun ceilingWorksAtOnceAndMoneyIsConserved() {
        AppRuntime.updateDeposit(40_000.0); AppRuntime.updateVaultUsdt(5_000.0)
        val (s, moved) = AppRuntime.updateMaxWorkingDeposit(25_000.0)
        assertEquals(15_000.0, moved, 0.01); assertEquals(25_000.0, s.depositUsdt, 0.01); assertEquals(20_000.0, s.vaultUsdt, 0.01); assertEquals(25_000.0, s.hwmDepositUsdt, 0.01)
        // a larger deposit typed by hand is cut as well
        val d = AppRuntime.updateDeposit(26_000.0)
        assertEquals(25_000.0, d.depositUsdt, 0.01); assertEquals(21_000.0, d.vaultUsdt, 0.01)
        // raising or removing it moves nothing back
        assertEquals(0.0, AppRuntime.updateMaxWorkingDeposit(30_000.0).second, 1e-9)
        val off = AppRuntime.updateMaxWorkingDeposit(0.0).first
        assertEquals(0.0, off.maxWorkingDepositUsdt, 1e-9); assertEquals(25_000.0, off.depositUsdt, 0.01)
        // below the minimum = off
        assertEquals(0.0, AppRuntime.updateMaxWorkingDeposit(50.0).first.maxWorkingDepositUsdt, 1e-9)
    }

    @Test fun lastMonthCanBeCorrectedAfterACeilingMove() {
        AppRuntime.updateDeposit(10_000.0); AppRuntime.prefs.resetHwmToCurrentDeposit()
        AppRuntime.applyEditableMonthlyProfit(1_000.0, "ADD_CURRENT") // 40% work, 60% Safe
        assertEquals(10_400.0, AppRuntime.prefs.load().depositUsdt, 0.01)
        AppRuntime.updateMaxWorkingDeposit(10_100.0)
        var s = AppRuntime.prefs.load()
        assertEquals(10_100.0, s.depositUsdt, 0.01); assertEquals(900.0, s.vaultUsdt, 0.01)
        AppRuntime.applyEditableMonthlyProfit(0.0, "EDIT_LAST")
        s = AppRuntime.prefs.load()
        assertEquals(10_000.0, s.depositUsdt, 0.02); assertEquals(0.0, s.vaultUsdt, 0.02)
    }

    @Test fun settingsFormWithoutMoneyFieldsKeepsTheMoney() {
        AppRuntime.updateDeposit(7_777.0); AppRuntime.updateVaultUsdt(3_333.0)
        val s = AppRuntime.saveSettingsFromJson("""{"riskS1Pct":2.5,"riskC4Pct":1.5,"maxWorkingDepositUsdt":5000,"spotSkipC4Count":4}""")
        assertEquals(5_000.0, s.depositUsdt, 0.01); assertEquals(6_110.0, s.vaultUsdt, 0.01)
        assertEquals(4, s.spotSkipC4Count); assertEquals(2.5, s.riskS1Pct, 1e-9); assertEquals(1.5, s.riskC4Pct, 1e-9)
        assertEquals(4, AppRuntime.prefs.load().spotSkipC4Count)
    }

    @Test fun monthlySettlementRunsOnceUnderConcurrentCalls() {
        AppRuntime.updateDeposit(1_000.0); AppRuntime.prefs.resetHwmToCurrentDeposit()
        val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply { set(java.util.Calendar.DAY_OF_MONTH, 1); add(java.util.Calendar.DAY_OF_MONTH, -3) }
        AppRuntime.journal.addOrUpdateSignal(trade("m", "ETHUSDT", status = "WIN", pnlUsdt = 100.0, pnlR = 4.0, exitAt = cal.timeInMillis, created = cal.timeInMillis - 1, user = true))
        val th = (1..8).map { Thread { AppRuntime.checkAndApplyMonthlyHwmCompound(); AppRuntime.checkAndApplyAnnualVaultTransfer() } }
        th.forEach { it.start() }; th.forEach { it.join() }
        val s = AppRuntime.prefs.load()
        assertEquals(1_040.0, s.depositUsdt, 0.01); assertEquals(60.0, s.vaultUsdt, 0.01)
    }

    // ---------------------------------------------------------------- update check

    private fun release(tag: String, assets: String, body: String = "") =
        """{"tag_name":"$tag","html_url":"https://github.com/o/r/releases/tag/$tag","body":${JSONObject.quote(body)},"assets":[$assets]}"""
    private fun apk(v: String) = """{"name":"mexc-ai-trader-v$v.apk","browser_download_url":"https://github.com/o/r/releases/download/v$v/mexc-ai-trader-v$v.apk"}"""

    @Test fun newerReleaseIsOffered() {
        val i = GitHubUpdater.parseRelease(release("v28.12.73", apk("28.12.73")), "28.9.71", false, "")
        assertTrue(i.ok); assertTrue(i.hasUpdate); assertEquals("28.12.73", i.latestVersion); assertTrue(i.downloadUrl.endsWith("v28.12.73.apk")); assertFalse(i.signatureConflict)
        assertFalse(GitHubUpdater.parseRelease(release("v28.9.71", apk("28.9.71")), "28.9.71", false, "").hasUpdate)
        assertFalse(GitHubUpdater.parseRelease(release("v28.9.99", apk("28.9.99")), "28.12.73", false, "").hasUpdate)
        assertTrue(GitHubUpdater.isNewerVersion("28.12.100", "28.12.99")); assertTrue(GitHubUpdater.isNewerVersion("29.0.1", "28.12.99"))
    }

    @Test fun releaseWithoutApkIsNotOffered() {
        val i = GitHubUpdater.parseRelease(release("v28.13.80", ""), "28.12.73", false, "")
        assertFalse(i.hasUpdate); assertTrue(i.ok); assertTrue(i.message.contains("28.13.80"))
    }

    @Test fun anotherSigningKeyIsReported() {
        val key = "e3".repeat(32); val other = "ab".repeat(32)
        assertFalse(GitHubUpdater.parseRelease(release("v28.13.1", apk("28.13.1"), "Зміни\nsigner-sha256: ${key.uppercase()}\n"), "28.12.73", false, key).signatureConflict)
        assertTrue(GitHubUpdater.parseRelease(release("v28.13.1", apk("28.13.1"), "signer-sha256: $other"), "28.12.73", false, key).signatureConflict)
        assertFalse(GitHubUpdater.parseRelease(release("v28.13.1", apk("28.13.1")), "28.12.73", false, key).signatureConflict)
    }

    // ---------------------------------------------------------------- messages lost without network

    @Test fun failedMessagesAreSentLaterInOrder() {
        val q = PendingMessages(maxSize = 3, ttlMs = 30 * 60_000L); val got = ArrayList<String>()
        q.add("old", 0L); q.add("a", 10 * 60_000L); q.add("b", 20 * 60_000L); q.add("c", 39 * 60_000L) // "old" is pushed out by maxSize
        assertEquals(0, q.flush(39 * 60_000L) { false }); assertEquals(3, q.size())
        assertEquals(2, q.flush(41 * 60_000L) { got.add(it); true }) // "a" is older than 30 min
        assertTrue(got[0].endsWith("\nb")); assertTrue(got[0].contains("21 хв")); assertTrue(got[1].contains("c")); assertEquals(0, q.size())
    }

    // ---------------------------------------------------------------- journal

    @Test fun wrongFileDoesNotWipeTheJournal() {
        AppRuntime.journal.addOrUpdateSignal(trade("keep", "ETHUSDT"))
        AppRuntime.importBackup("""{"foo":1}""", false)
        assertNotNull(AppRuntime.journal.findById("keep"))
    }

    private fun lastMonth(): Long = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        .apply { set(java.util.Calendar.DAY_OF_MONTH, 1); add(java.util.Calendar.DAY_OF_MONTH, -3) }.timeInMillis

    @Test fun reinstallWithAnOldBackupDoesNotBookLastMonthTwice() {
        val t = trade("m", "ETHUSDT", status = "WIN", pnlUsdt = 100.0, pnlR = 4.0, exitAt = lastMonth(), created = lastMonth() - 1, user = true)
        val oldBackup = JSONObject().put("bundleVersion", "v28.9").put("stats", JSONObject()).put("journal", JSONArray().put(t.toJson())).toString()
        // new installation: the user types the current deposit and Safe, then imports the old file
        AppRuntime.updateDeposit(1_040.0); AppRuntime.updateVaultUsdt(60.0)
        AppRuntime.importBackup(oldBackup, true)
        assertNotNull(AppRuntime.journal.findById("m"))
        assertFalse(AppRuntime.checkAndApplyMonthlyHwmCompound().first)
        val s = AppRuntime.prefs.load()
        assertEquals(1_040.0, s.depositUsdt, 0.01); assertEquals(60.0, s.vaultUsdt, 0.01)
    }

    @Test fun newBackupBringsBackMoneySettingsAndSpotCycle() {
        AppRuntime.saveSettingsFromJson("""{"depositUsdt":12000,"vaultUsdt":8000,"maxWorkingDepositUsdt":15000,"riskS1Pct":2.5,"riskC4Pct":1.5,"nightAlarmEnabled":false,"spotSkipC4Count":4,"telegramBotToken":"123456:SECRET","githubToken":"ghp_SECRET"}""")
        AppRuntime.prefs.setSpotSchmittOn(true); AppRuntime.prefs.setSpotHeld(listOf("SOLUSDT", "SUIUSDT"), "план")
        AppRuntime.prefs.recordMonthlyHwmCompound("2026-11", 400.0, 600.0, 12_400.0, 8_600.0, 12_400.0)
        AppRuntime.journal.addOrUpdateSignal(trade("t1", "ETHUSDT"))
        val file = AppRuntime.exportBackup()
        assertFalse(file.contains("SECRET"))

        // new installation
        AppRuntime.journal.clearJournalPreserveSettings(); ctx.stored.map.clear()
        val msg = AppRuntime.importBackup(file, true)
        val s = AppRuntime.prefs.load()
        assertEquals(12_400.0, s.depositUsdt, 0.01); assertEquals(8_600.0, s.vaultUsdt, 0.01); assertEquals(15_000.0, s.maxWorkingDepositUsdt, 0.01)
        assertEquals(2.5, s.riskS1Pct, 1e-9); assertEquals(1.5, s.riskC4Pct, 1e-9); assertFalse(s.nightAlarmEnabled); assertEquals(4, s.spotSkipC4Count); assertEquals("2026-11", s.lastWeeklyCompoundKey); assertEquals(400.0, s.lastWeeklyAddedUsdt, 0.01)
        assertTrue(AppRuntime.prefs.getSpotSchmittOn()); assertEquals(listOf("SOLUSDT", "SUIUSDT"), AppRuntime.prefs.getSpotHeld()); assertEquals("план", AppRuntime.prefs.getSpotEntryPlan())
        assertTrue(msg, msg.contains("12400")); assertNotNull(AppRuntime.journal.findById("t1"))

        // an app already in use keeps its own money
        AppRuntime.updateDeposit(20_000.0)
        AppRuntime.importBackup(file, true)
        assertEquals(15_000.0, AppRuntime.prefs.load().depositUsdt, 0.01) // 20000 was cut by the 15000 ceiling, not replaced by 12400
    }

    @Test fun oldOpenTradeStaysVisibleAfterImport() {
        val now = System.currentTimeMillis(); val d = 86_400_000L
        for (i in 0 until 60) AppRuntime.journal.addOrUpdateSignal(trade("n$i", "C${i}USDT", status = "WIN", created = now - i * 3_600_000L))
        val arr = JSONArray().put(trade("open", "BTCUSDT", created = now - 40 * d).toJson()).put(trade("oldwin", "ETHUSDT", status = "WIN", created = now - 41 * d).toJson())
        AppRuntime.journal.importRecords(arr, true)
        val shown = AppRuntime.journal.getRecentSignals(50)
        assertTrue(shown.any { it.id == "open" }); assertFalse(shown.any { it.id == "oldwin" }); assertEquals("n0", shown.first().id)
    }

    @Test fun priceTicksDoNotRewriteTheJournalFile() {
        AppRuntime.journal.addOrUpdateSignal(trade("t", "ETHUSDT").copy(entryTimingStatus = "PLACE_NOW", entryTimingLabel = "x"))
        val f = File(dir, "ai_experience_log.jsonl"); f.setLastModified(1_000_000L)
        for (i in 1..20) AppRuntime.journal.updateEntryTiming("t", "PLACE_NOW", "відхил. $i%", 95)
        assertEquals(1_000_000L, f.lastModified()); assertEquals("відхил. 20%", AppRuntime.journal.findById("t")!!.entryTimingLabel)
        AppRuntime.journal.updateEntryTiming("t", "CHASE_GUARD", "y", 20)
        assertTrue(f.lastModified() != 1_000_000L)
    }

    // ---------------------------------------------------------------- prices and admission

    private fun tick(s: String, p: Double, ageMs: Long = 0L, vol: Double = 9e6) =
        TickerSnapshot(s, s, p, 0.0, 0L, 0.0, vol, 1.0, 8, System.currentTimeMillis() - ageMs)

    @Test fun frozenStreamPriceIsReplacedByRest() {
        AppRuntime.latestTickers["AUSDT"] = tick("AUSDT", 1.0, ageMs = 5_000L); AppRuntime.latestTickers["BUSDT"] = tick("BUSDT", 1.0, ageMs = 60_000L)
        AppRuntime.mergeRestMetadata(mapOf("AUSDT" to tick("AUSDT", 2.0), "BUSDT" to tick("BUSDT", 2.0)), preserveWsPrice = true)
        assertEquals(1.0, AppRuntime.getTicker("AUSDT")!!.lastPrice, 0.0); assertEquals(2.0, AppRuntime.getTicker("BUSDT")!!.lastPrice, 0.0)
    }

    @Test fun delistedCoinsLeaveTheList() {
        val all = (1..100).associate { "C${it}USDT" to tick("C${it}USDT", 1.0) }
        AppRuntime.replaceTickersAtomic(all + mapOf("GONEUSDT" to tick("GONEUSDT", 1.0, vol = 9e9), "HELDUSDT" to tick("HELDUSDT", 1.0)))
        AppRuntime.journal.addOrUpdateSignal(trade("h", "HELDUSDT"))
        AppRuntime.mergeRestMetadata(mapOf("C1USDT" to tick("C1USDT", 2.0)), preserveWsPrice = true) // incomplete answer: nothing is removed
        assertNotNull(AppRuntime.getTicker("GONEUSDT"))
        AppRuntime.mergeRestMetadata(all, preserveWsPrice = true)
        assertNull(AppRuntime.getTicker("GONEUSDT")); assertNotNull(AppRuntime.getTicker("HELDUSDT")); assertNotNull(AppRuntime.getTicker("C100USDT"))
    }

    @Test fun realFundingReplacesTheEstimate() {
        val h = 3_600_000L; val open = 1_800_000_000_000L / (24 * h) * (24 * h) + 15_000L; val exit = open + 30 * 24 * h
        val t = trade("f", "ETHUSDT", created = open, user = true).copy(userEntryPrice = 100.0, userEnteredAt = open, positionSizeUsdt = 1_000.0, riskUsdt = 50.0, fundingBps = 0.1)
        AppRuntime.journal.addOrUpdateSignal(t)
        val est = t.estimateFundingAccrualPct(exit); assertEquals(-0.09, est, 1e-9) // 90 payments of 0.001%
        val (pct, r, usd) = t.computeWeightedOutcome(102.0, true, true, exit)
        AppRuntime.journal.addOrUpdateSignal(t.copy(status = "WIN", exitPrice = 102.0, exitAt = exit, pnlPct = pct, pnlR = r, pnlUsdt = usd, accruedFundingPct = est))
        // really 0.03% every 8h while the coin cost 110; payments before the entry and after the exit do not count
        val paid = (-3..95).map { Pair((open / (8 * h) + it) * 8 * h, 0.0003) }
        val x = AppRuntime.journal.applyExactFunding("f", paid) { 110.0 }!!
        assertEquals(-90 * 0.03 * 1.1, x.accruedFundingPct, 1e-9); assertEquals(2.0 - 0.04 - 2.97, x.pnlPct, 1e-6); assertEquals(x.pnlPct / 5.0, x.pnlR, 1e-6)
        assertEquals(1_000.0 * x.pnlPct / 100.0, x.pnlUsdt, 1e-6); assertEquals("LOSS", x.status); assertTrue(x.fundingExact)
        assertEquals(x.pnlR, AppRuntime.journal.applyExactFunding("f", paid) { 200.0 }!!.pnlR, 0.0) // only once
        assertTrue(SignalRecord.fromJson(x.toJson()).fundingExact)
    }

    @Test fun chartAppliesTheScannerRules() {
        val set = AppRuntime.prefs.load().copy(macroNewsGuardEnabled = false)
        val s1 = trade("z", "ADAUSDT", strat = "S1_SHORT"); AppRuntime.latestTickers["ADAUSDT"] = tick("ADAUSDT", 100.0)
        assertTrue(AppRuntime.entryBlockReason(s1, set)!!.contains("потрібно 3"))
        listOf("A", "B", "C").forEach { AppRuntime.recordS1Breakout("${it}USDT") }
        assertNull(AppRuntime.entryBlockReason(s1, set))
        AppRuntime.latestTickers["ADAUSDT"] = tick("ADAUSDT", 100.0, vol = 3e6)
        assertNotNull(AppRuntime.entryBlockReason(s1, set))
        AppRuntime.journal.addOrUpdateSignal(trade("q", "SOLUSDT"))
        assertNotNull(AppRuntime.entryBlockReason(trade("w", "SOLUSDT"), set))
    }
}
