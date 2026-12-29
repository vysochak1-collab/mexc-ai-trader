package com.mexcai.trader

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZonedDateTime

/** v28.19: quarterly reports, headlines, size of the day and reinvestment of the "Акції" tab. */
class CoreV2819Test : StockWorldCases() {
    private fun ny(d: LocalDate, h: Int, m: Int) = ZonedDateTime.of(d.year, d.monthValue, d.dayOfMonth, h, m, 0, 0, UsSession.NY).toInstant().toEpochMilli()
    private fun evening(w: StockWorld, d: StockDesk) { w.now = UsSession.closeMs(base) + 13 * 60_000L; d.step() }
    private fun touch(w: StockWorld, d: StockDesk, t: String = "AAA") { val open = UsSession.openMs(next); val l = d.plan.levels.first { it.ticker == t }; w.set(t, open + 60_000L, l.level - 0.01); w.now = open; w.run(d, open + 4 * 60_000L) }

    // ---- daily candles at night

    @Test fun nightAnswerOfYahooHasNoClosingPrice() {
        // a real answer from 29.12.2026 03:30 Kyiv time: the session of the 28th has everything but the closing price
        fun answer(close: String, time: Long, price: String = "738.58") = """{"chart":{"result":[{"meta":{"currency":"USD","symbol":"SPY","instrumentType":"ETF","regularMarketTime":$time,"regularMarketPrice":$price,"longName":"SPDR"},"timestamp":[1798122600,1798468200],"indicators":{"quote":[{"high":[740.47,739.12],"close":[740.23,$close],"volume":[27997500,37379774],"open":[736.62,736.55],"low":[736.27,734.78]}]}}],"error":null}}"""
        val h = StockApi.parseDaily(answer("null", 1798491600))!!; assertEquals(listOf(20261224, 20261228), h.bars.map { it.date }); assertEquals("taken from the header", 738.58, h.bars.last().close, 0.0); assertEquals(734.78, h.bars.last().low, 0.0); assertEquals(20261228, h.tradedOn); assertFalse(h.waitsFor(20261228))
        assertEquals("a normal answer is not touched", 738.6, StockApi.parseDaily(answer("738.6", 1798491600))!!.bars.last().close, 0.0)
        val no = StockApi.parseDaily(answer("null", 1798491600, "null"))!!; assertEquals("no price at all: the day is awaited", 20261224, no.bars.last().date); assertTrue(no.waitsFor(20261228)); assertFalse(no.waitsFor(20261229))
        val old = StockApi.parseDaily(answer("null", 1798146000))!!; assertEquals("the header is about another day", 20261224, old.bars.last().date); assertFalse("there was no trading on the 28th", old.waitsFor(20261228))
    }

    @Test fun levelsAreNeverCountedFromTheDayBefore() {
        // v28.18 took yesterday's candles for the last ones three hours after the close
        val w = world(stocks = 3); w.late.addAll(w.daily.keys); val d = w.desk(); w.now = UsSession.closeMs(base) + 5 * 3_600_000L; d.step(); assertEquals(0, d.plan.base); assertEquals("Чекаю денну свічку за 2026-12-15", d.errorText)
        w.late.clear(); w.late.addAll(listOf("AAB", "AAC")); w.now += 4 * 60_000L; d.step(); assertEquals("half of the stocks are not ready", 0, d.plan.base); assertTrue(d.errorText, d.errorText.startsWith("Yahoo Finance віддала лише 2 з 4 акцій"))
        w.late.clear(); w.now += 4 * 60_000L; d.step(); assertEquals(UsSession.toInt(base), d.plan.base); assertEquals(3, d.plan.longs); assertEquals("", d.errorText)
        // an unplanned day off of the exchange: nothing was traded, so the candles of the day before are really the last
        val x = world(); for (t in x.daily.keys) x.daily[t]!!.removeAt(x.daily[t]!!.size - 1); val e = x.desk(); x.now = UsSession.closeMs(base) + 60 * 60_000L; e.step(); assertEquals(0, e.plan.base); x.now = UsSession.closeMs(base) + 4 * 3_600_000L; e.step(); assertEquals(UsSession.toInt(base), e.plan.base)
    }

    /** The session after the entry is over: its candles and the price of the contract at the close. */
    private fun closeNext(w: StockWorld, price: Double = 90.5) {
        for (s in w.daily.keys.toList()) if (s == "SPY") w.daily[s]!!.add(DayBar(UsSession.toInt(next), 700.0, 703.0, 697.0, 700.0, 5e7)) else { w.daily[s]!!.add(DayBar(UsSession.toInt(next), price, price * 1.01, price * 0.99, price, 2e6)); w.set(s, w.now + 60_000L, price) }
    }

    @Test fun lateCandleOfAnOpenTradeDoesNotCostTheEveningSignal() {
        val w = world(stocks = 8); val d = w.desk(); evening(w, d); touch(w, d); val t = d.trades.single(); d.confirmEntry(t.id, t.entry); closeNext(w); w.late.add("AAA"); val day2 = UsSession.toInt(UsSession.nextDay(next)); fun a() = d.trades.first { it.ticker == "AAA" } // the others reach their levels as well
        w.run(d, UsSession.closeMs(next) + 14 * 60_000L, 60_000L); assertEquals("the levels are ready without this stock", UsSession.toInt(next), d.plan.base); assertNotEquals(day2, a().exitDay)
        w.late.clear(); w.run(d, w.now + 11 * 60_000L, 60_000L); assertEquals(day2, a().exitDay); assertTrue(a().exitLevel > 0.0)
    }

    @Test fun eveningSignalComesAlsoWithTheSignalsSwitchedOff() {
        val w = world(); val d = w.desk(); evening(w, d); touch(w, d); val t = d.trades.single(); d.confirmEntry(t.id, t.entry); d.updateSettings("""{"enabled":false}"""); closeNext(w); w.run(d, UsSession.closeMs(next) + 14 * 60_000L, 60_000L); val day2 = UsSession.nextDay(next)
        val lv = d.trades.single().exitLevel; assertEquals(UsSession.toInt(day2), d.trades.single().exitDay); w.set("AAA", UsSession.openMs(day2), (lv + d.trades.single().ownTake) / 2); assertTrue("between the evening level and the take", lv < d.trades.single().ownTake); w.run(d, UsSession.closeMs(day2) - 14 * 60_000L, 60_000L); assertEquals(listOf("close AAA"), w.log.filter { it.startsWith("close") }); assertEquals("and no new signals", 1, w.signals.size)
    }

    // ---- size of the day

    @Test fun sizeFollowsTheNumberOfStocksOnTheirLevels() {
        assertEquals(listOf(2 / 3.0, 2 / 3.0, 1.0, 1.0, 4 / 3.0, 4 / 3.0), listOf(1, 6, 7, 19, 20, 60).map { StockEngine.dayShare(it) })
        for ((n, usd) in listOf(3 to 100.0, 10 to 150.0, 22 to 200.0)) {
            val w = world(stocks = n); val d = w.desk(); evening(w, d); assertEquals(n, d.plan.longs); assertEquals(minOf(n, 20), d.plan.levels.size); touch(w, d, d.plan.levels.first().ticker)
            val t = d.trades.single(); assertEquals("$n stocks", usd, t.sizeUsd, 0.01); assertEquals("the screen shows the same sum before the signal", usd, d.toJson().getJSONObject("plan").getJSONArray("levels").getJSONObject(1).getDouble("sizeUsd"), 0.5)
        }
        // the loss at the stop follows the size: 3 % of the deposit becomes 4 %
        assertEquals(40.0, StockStake.of(1_000.0, 15.0, 100.0, 8.0, false, null, 0.0, 4 / 3.0).riskUsd, 1e-6)
        // a stock with an open trade is not counted as a new chance
        val w = world(stocks = 7); val d = w.desk(); evening(w, d); assertEquals(7, d.plan.longs); touch(w, d); w.now = UsSession.openMs(next) + 3_600_000L; d.rebuildPlan(); assertEquals(6, d.plan.longs)
        // a plan saved by v28.18 has no such number: the usual size
        val old = d.exportJson(); old.getJSONObject("plan").remove("longs"); old.getJSONObject("plan").remove("shorts"); assertEquals(1.0, StockPlan.fromJson(old.getJSONObject("plan")).dayShare(1), 0.0)
    }

    // ---- quarterly reports

    @Test fun reportBelongsToTheRightSession() {
        val tue = LocalDate.of(2026, 12, 15); val wed = LocalDate.of(2026, 12, 16); val fri = LocalDate.of(2026, 12, 18); val mon = LocalDate.of(2026, 12, 21)
        assertEquals(setOf(wed), StockReport(ny(tue, 16, 0), false).sessions()); assertEquals(setOf(tue), StockReport(ny(tue, 8, 30), false).sessions()); assertEquals("after the close on Friday", setOf(mon), StockReport(ny(fri, 16, 5), false).sessions())
        assertEquals("the time of day is not known", setOf(tue, wed), StockReport(ny(tue, 0, 0), true).sessions()); assertEquals("Thanksgiving", setOf(LocalDate.of(2026, 11, 27)), StockReport(ny(LocalDate.of(2026, 11, 26), 7, 0), false).sessions())
        assertEquals("15.12 після закриття", StockReport(ny(tue, 16, 0), false).text()); assertEquals("15.12 до відкриття (орієнтовно)", StockReport(ny(tue, 8, 30), true).text()); assertEquals("15.12", StockReport(ny(tue, 12, 0), false).text())
        // entries on Wednesday: not if the report is first traded on Wednesday or on Thursday
        fun blocked(day: LocalDate, h: Int, m: Int) = StockEngine.reportBlocks(wed, StockReport(ny(day, h, m), false))
        assertFalse(blocked(tue, 8, 30)); assertTrue(blocked(tue, 16, 0)); assertTrue(blocked(wed, 8, 30)); assertTrue(blocked(wed, 16, 0)); assertTrue(blocked(LocalDate.of(2026, 12, 17), 8, 30)); assertFalse(blocked(LocalDate.of(2026, 12, 17), 16, 0)); assertFalse(StockEngine.reportBlocks(wed, null))
    }

    @Test fun noEntryRightBeforeAReport() {
        val w = world(stocks = 3); w.reports!!["AAA"] = StockReport(ny(next, 16, 0), false); w.reports!!["AAB"] = StockReport(ny(LocalDate.of(2027, 2, 3), 8, 30), true); val d = w.desk(); evening(w, d); assertTrue(d.plan.reportsKnown); w.now = UsSession.openMs(next) - 10 * 60_000L; d.step()
        val a = d.plan.levels.first { it.ticker == "AAA" }; assertEquals(StockLevel.REPORT, a.state); assertEquals("звіт 16.12 після закриття: пропускаємо", a.note); assertEquals("03.02 до відкриття (орієнтовно)", d.plan.levels.first { it.ticker == "AAB" }.report); assertEquals("it still counts as a sign of a falling market", 3, d.plan.longs)
        touch(w, d); assertTrue("no signal", d.trades.isEmpty()); val l = d.plan.levels.first { it.ticker == "AAB" }; w.set("AAB", w.now + 10_000L, l.level - 0.01); w.run(d, w.now + 60_000L); assertEquals("03.02 до відкриття (орієнтовно)", d.trades.single().report)
        // the morning message counts only the levels that can work
        assertTrue(w.morning, w.morning.startsWith("Чекаю рівнів: 2.")); assertFalse(w.morning.contains("AAA"))
        // only such levels: nothing to announce
        val w1 = world(); w1.reports!!["AAA"] = StockReport(ny(next, 8, 30), false); val d1 = w1.desk(); evening(w1, d1); w1.now = UsSession.openMs(next) - 10 * 60_000L; d1.step(); assertTrue(w1.log.none { it.startsWith("open") })
        // no dates in the evening: they are asked for again, also for a plan of v28.18
        val w3 = world(stocks = 2); w3.reports = null; val d3 = w3.desk(); evening(w3, d3); assertFalse(d3.plan.reportsKnown); assertEquals(StockLevel.WAIT, d3.plan.levels[0].state); w3.reports = hashMapOf("AAA" to StockReport(ny(next, 16, 0), false)); w3.now += 5 * 60_000L; d3.step(); assertFalse("not before ten minutes", d3.plan.reportsKnown)
        w3.now += 6 * 60_000L; d3.step(); assertTrue(d3.plan.reportsKnown); assertEquals(StockLevel.REPORT, d3.plan.levels.first { it.ticker == "AAA" }.state); assertEquals("звіт 16.12 після закриття: пропускаємо", d3.plan.levels.first { it.ticker == "AAA" }.note); assertEquals(StockLevel.WAIT, d3.plan.levels.first { it.ticker == "AAB" }.state); val asked = w3.requests; w3.now += 30 * 60_000L; d3.step(); assertEquals("known once a day", asked, w3.requests)
        // Yahoo does not give the dates: the signals go on, the screen warns
        val w2 = world(); w2.reports = null; val d2 = w2.desk(); evening(w2, d2); assertFalse(d2.plan.reportsKnown); assertFalse(d2.toJson().getJSONObject("plan").getBoolean("reportsKnown")); touch(w2, d2); assertEquals(1, d2.trades.size)
    }

    @Test fun reportDuringATradeIsAnnouncedOnce() {
        val w = world(stocks = 2); val d = w.desk(); evening(w, d); touch(w, d); w.set("AAB", w.now + 5_000L, d.plan.levels.first { it.ticker == "AAB" }.level - 0.01); w.run(d, w.now + 60_000L); assertEquals(2, d.trades.size); val t = d.trades.first { it.ticker == "AAA" }; d.confirmEntry(t.id, t.entry); val day2 = UsSession.nextDay(next)
        for (s in listOf("AAA", "AAB")) { w.daily[s]!!.add(DayBar(UsSession.toInt(next), 90.5, 95.0, 89.5, 90.5, 2e6)); w.set(s, w.now + 60_000L, 90.5); w.reports!![s] = StockReport(ny(day2, 16, 0), false) }; w.daily["SPY"]!!.add(DayBar(UsSession.toInt(next), 700.0, 703.0, 697.0, 700.0, 5e7))
        w.run(d, UsSession.closeMs(next) + 14 * 60_000L, 60_000L); val x = d.trades.first { it.ticker == "AAA" }; assertEquals(listOf(UsSession.toInt(UsSession.nextDay(day2))), x.reportSessions); assertFalse(d.toJson().getJSONArray("trades").getJSONObject(0).getBoolean("reportNear"))
        w.run(d, UsSession.closeMs(day2) - 20 * 60_000L, 60_000L); assertTrue("the report comes before the next session", (0 until 2).map { d.toJson().getJSONArray("trades").getJSONObject(it) }.first { it.getString("ticker") == "AAA" }.getBoolean("reportNear")); assertTrue(w.log.none { it.startsWith("report") })
        w.run(d, UsSession.closeMs(day2) - 1_000L, 20_000L); assertEquals("once, and only for the user's own trade", listOf("report AAA"), w.log.filter { it.startsWith("report") }); assertTrue("the trade goes on", d.trades.first { it.ticker == "AAA" }.ownOpen)
        assertTrue(StockTexts.reportText(x).startsWith("Квартальний звіт 17.12 після закриття. Після нього ціна може різко стрибнути."))
        // the phone slept through the first round of the evening
        val y = world(); val e = y.desk(); evening(y, e); touch(y, e); val u = e.trades.single(); e.confirmEntry(u.id, u.entry); closeNext(y); y.reports!!["AAA"] = StockReport(ny(day2, 16, 0), false); y.run(e, UsSession.closeMs(day2) - 20 * 60_000L, 60_000L); assertTrue(y.log.none { it.startsWith("report") }); y.now = UsSession.closeMs(day2) - 4 * 60_000L; e.step(); y.now += 20_000L; e.step(); assertEquals(listOf("report AAA"), y.log.filter { it.startsWith("report") })
    }

    @Test fun answersOfYahooAreParsed() {
        val now = 1_798_500_000_000L
        val r = StockApi.parseReports("""{"quoteResponse":{"result":[{"symbol":"NVDA","earningsTimestamp":1794949200,"earningsTimestampStart":1803502800,"earningsTimestampEnd":1803502800,"isEarningsDateEstimate":true},{"symbol":"EL","earningsTimestamp":1801661400,"earningsTimestampStart":1801661400,"isEarningsDateEstimate":false},{"symbol":"SPY"},{"symbol":"OLD","earningsTimestamp":1794949200,"earningsTimestampStart":1794949200}],"error":null}}""", now)
        assertEquals(setOf("NVDA", "EL"), r.keys); assertEquals(StockReport(1_803_502_800_000L, true), r["NVDA"]); assertEquals("24.02 після закриття (орієнтовно)", r["NVDA"]!!.text()); assertEquals("03.02 до відкриття", r["EL"]!!.text())
        val n = StockApi.parseNews("""{"news":[{"title":"Why Pfizer Stock Looks Like A Business On Sale","publisher":"Trefis","link":"https://x.com/1","providerPublishTime":1798471806,"relatedTickers":["PFE","MRK","ABT","MRNA"]},{"title":"Moderna falls","publisher":"Zacks","link":"https://x.com/2","providerPublishTime":1798471000,"relatedTickers":["MRNA","PFE"]},{"title":"Moderna again","publisher":"Reuters","link":"https://x.com/3","providerPublishTime":1798477000,"relatedTickers":["mrna"]},{"title":"No link","publisher":"A","relatedTickers":["MRNA"]},{"title":"Bad link","link":"javascript:alert(1)","relatedTickers":["MRNA"]}]}""", "MRNA")
        assertEquals("only about the stock itself, the newest first", listOf("Moderna again", "Moderna falls"), n.map { it.title }); assertEquals("https://x.com/3", n[0].url); assertTrue(StockApi.parseReports("{}").isEmpty()); assertTrue(StockApi.parseNews("{}", "X").isEmpty())
    }

    @Test fun headlinesComeWithTheSignal() {
        val w = world(); val d = w.desk(); evening(w, d); w.headlines["AAA"] = listOf(StockNews("Fresh <b>news</b>", "Reuters", UsSession.openMs(next) - 3_600_000L, "https://n.com/a?x=1&y=2"), StockNews("Old", "Zacks", UsSession.openMs(next) - 9 * 86_400_000L, "https://n.com/b")); touch(w, d)
        val t = d.trades.single(); assertEquals(listOf("Fresh <b>news</b>"), t.news.map { it.title }); assertEquals("survives a restart", t, StockTrade.fromJson(JSONObject(t.toJson().toString()))); assertTrue(StockTexts.signalText(t).endsWith("\n📰 Fresh <b>news</b>")); assertTrue(StockTexts.signalHtml(t).contains("<a href=\"https://n.com/a?x=1&amp;y=2\">Fresh &lt;b&gt;news&lt;/b&gt;</a> (Reuters)"))
    }

    // ---- reinvestment

    @Test fun moneySchemeOfTheCryptoPart() {
        // 40 % of the new profit stays in work, 60 % goes to the Safe
        val a = CapitalRules.settleMonth(1_000.0, 0.0, 1_000.0, 100.0, 0.4); assertEquals(1_040.0, a.work, 1e-9); assertEquals(60.0, a.safe, 1e-9); assertEquals(1_040.0, a.hwm, 1e-9); assertEquals(40.0, a.toWork, 1e-9)
        val b = CapitalRules.settleMonth(a.work, a.safe, a.hwm, -50.0, 0.4); assertEquals(990.0, b.work, 1e-9); assertEquals("a loss does not touch the Safe", 60.0, b.safe, 1e-9); assertEquals(1_040.0, b.hwm, 1e-9)
        val c = CapitalRules.settleMonth(b.work, b.safe, b.hwm, 100.0, 0.4); assertEquals("only what is above the mark is divided", 90.0, c.safe, 1e-9); assertEquals(1_060.0, c.work, 1e-9)
        val y = CapitalRules.returnFromSafe(c.work, c.safe, c.hwm, 0.7); assertEquals(1_123.0, y.work, 1e-9); assertEquals(27.0, y.safe, 1e-9); assertEquals(1_123.0, y.hwm, 1e-9); val u = CapitalRules.returnFromSafe(900.0, 100.0, 1_000.0, 0.7); assertEquals("the transfer does not pay for a loss", 1_070.0, u.hwm, 1e-9)
        assertEquals(100.0, CapitalRules.settleMonth(1_000.0, 0.0, 1_000.0, 100.0, 1.0).toWork, 1e-9)
    }

    /** A closed trade of the user. */
    private fun closed(d: StockDesk, id: String, at: Long, pct: Double, size: Double = 1_000.0, pot: Boolean = true) =
        StockTrade(id, "AAA_USDT", "AAA", "", 1, 20261216, at - 1, 100.0, 3.0, 88.0, 102.0, 2, size, size / 5, 5, 120.0, 0.15, 0.0, 101.0, at, exit = 100.0, exitAt = at, why = "тейк", own = true, ownEntry = 100.0, ownEntryAt = at - 1, ownExit = 100.0 + pct, ownExitAt = at, ownWhy = "тейк", ownPot = pot)

    @Test fun separateDepositReinvestsByItself() {
        val file = File.createTempFile("stocks", ".json").also { it.delete() }; val w = world(); w.now = ny(LocalDate.of(2026, 12, 10), 12, 0); val d = w.desk(file, deposit = 5_000.0); assertEquals(5_000.0, d.deposit(), 0.0)
        d.updateSettings("""{"depositUsdt":1000}"""); assertEquals(1_000.0, d.pot.hwm, 0.0); d.importJson(JSONObject().put("trades", org.json.JSONArray().put(closed(d, "a", w.now + 1, 8.0).toJson()).put(closed(d, "b", w.now + 2, 2.0).toJson()).put(closed(d, "c", w.now + 3, 50.0, pot = false).toJson())), merge = true)
        val m = d.monthResult("2026-12", true); assertEquals(2, m.trades); assertEquals(100.0, m.usd, 1e-9); assertEquals(500.0, d.monthResult("2026-12", false).usd, 1e-9); assertEquals(100.0, d.toJson().getJSONObject("pot").getDouble("monthUsd"), 1e-9)
        w.now = ny(LocalDate.of(2026, 12, 31), 12, 0); d.settle(); assertEquals("the month is not over", 1_000.0, d.deposit(), 0.0)
        // 1 January: 40 % of $100 stays, 60 % goes to the Safe, then 70 % of the Safe returns
        w.now = ny(LocalDate.of(2027, 1, 1), 6, 0); d.settle(); assertEquals(1_000.0 + 40 + 42, d.deposit(), 1e-9); assertEquals(18.0, d.pot.safe, 1e-9); assertEquals(1_082.0, d.pot.hwm, 1e-9)
        val said = w.log.filter { it.startsWith("money") }; assertEquals(2, said.size); assertTrue(said[0], said[0].startsWith("money 📅 Акції, місяць 2026-12: результат +$100.00. У роботу +$40.00, у Сейф +$60.00.")); assertTrue(said[1], said[1].startsWith("money 🎆 Акції, новий рік: із Сейфу в роботу +$42.00."))
        d.settle(); val again = w.desk(file); again.settle(); assertEquals("only once, also after a restart", 1_082.0, again.deposit(), 1e-9); assertEquals(18.0, again.pot.safe, 1e-9)
        // the phone was off for two months: both are settled one after the other
        again.importJson(JSONObject().put("trades", org.json.JSONArray().put(closed(d, "e", ny(LocalDate.of(2027, 1, 20), 12, 0), -10.0).toJson()).put(closed(d, "f", ny(LocalDate.of(2027, 2, 20), 12, 0), 15.0).toJson())), merge = true); w.now = ny(LocalDate.of(2027, 3, 5), 12, 0); again.settle()
        assertEquals("-$100, then +$150: $50 are new", 1_082.0 + 20, again.deposit(), 1e-9); assertEquals(18.0 + 30, again.pot.safe, 1e-9); assertEquals("2027-02", again.pot.monthKey)
        // the share and the Safe can be changed by hand
        again.updateSettings("""{"reinvestPct":100}"""); again.setSafe(500.0); assertEquals(500.0, again.pot.safe, 0.0); again.importJson(JSONObject().put("trades", org.json.JSONArray().put(closed(d, "g", ny(LocalDate.of(2027, 3, 6), 12, 0), 10.0).toJson())), merge = true); w.now = ny(LocalDate.of(2027, 4, 1), 12, 0); again.settle(); assertEquals(1_202.0, again.deposit(), 1e-9); assertEquals(500.0, again.pot.safe, 0.0)
        w.yearly = 0.0; w.now = ny(LocalDate.of(2028, 1, 2), 12, 0); again.settle(); assertEquals("the yearly return is switched off", 500.0, again.pot.safe, 0.0); file.delete()
    }

    @Test fun resultFoundOutInALaterMonthIsNotLost() {
        val w = world(); val d = w.desk(); d.updateSettings("""{"depositUsdt":1000}"""); evening(w, d); touch(w, d); val t = d.trades.single(); d.confirmEntry(t.id, t.entry); assertTrue(d.trades.single().ownPot)
        // the take is reached on 30 December, the phone wakes up on 2 January: December has been settled by then
        val hit = ny(LocalDate.of(2026, 12, 30), 12, 0); w.set("AAA", hit, d.trades.single().ownTake + 0.1); for (s in listOf("AAA", "SPY", "CALM")) { var day = next; while (day < LocalDate.of(2026, 12, 31)) { val c = if (s == "SPY") 700.0 else 90.5; w.daily[s]!!.add(DayBar(UsSession.toInt(day), c, c * 1.01, c * 0.99, c, 2e6)); day = UsSession.nextDay(day) } }
        w.now = ny(LocalDate.of(2027, 1, 2), 12, 0); d.step(); val x = d.trades.single(); assertFalse(x.ownOpen); assertEquals("2026-12", d.pot.monthKey); assertEquals("booked where it can still be settled", w.now, x.ownExitAt); assertEquals(1, d.monthResult("2027-01", true).trades); assertEquals(1_000.0, d.deposit(), 0.0)
        w.now = ny(LocalDate.of(2027, 2, 1), 12, 0); d.settle(); assertEquals(1_000.0 + x.ownUsd() * 0.4, d.deposit(), 1e-9)
    }

    @Test fun sharedDepositLeavesTheMonthToTheCryptoPart() {
        val w = world(); val d = w.desk(deposit = 2_000.0); evening(w, d); touch(w, d); val t = d.trades.single(); d.confirmEntry(t.id, t.entry); assertFalse(d.trades.single().ownPot); d.importJson(JSONObject().put("trades", org.json.JSONArray().put(closed(d, "old", w.now - 1, 1.0, pot = false).toJson())), merge = true)
        // the user separates the money: the open trade goes to the new deposit, the closed one stays in the shared month
        d.updateSettings("""{"depositUsdt":800}"""); assertTrue(d.trades.first { it.id == t.id }.ownPot); assertFalse(d.trades.first { it.id == "old" }.ownPot); assertEquals(10.0, d.monthResult("2026-12", false).usd, 1e-9)
        d.confirmExit(t.id, t.entry * 1.1); assertEquals(1, d.monthResult("2026-12", true).trades); val usd = d.monthResult("2026-12", true).usd; assertTrue(usd > 0)
        // and joins it again in the same month: nothing is lost
        d.updateSettings("""{"depositUsdt":0}"""); assertEquals(2_000.0, d.deposit(), 0.0); assertEquals(10.0 + usd, d.monthResult("2026-12", false).usd, 1e-9); assertEquals(0, d.monthResult("2026-12", true).trades); w.now = ny(LocalDate.of(2027, 1, 2), 12, 0); d.settle(); assertEquals("the crypto part settles it", 2_000.0, d.deposit(), 0.0); assertTrue(w.log.none { it.startsWith("money") })
        // a backup carries the Safe
        d.updateSettings("""{"depositUsdt":900}"""); d.setSafe(77.0); val copy = world().desk(); copy.importJson(JSONObject(d.exportJson().toString()), merge = true); assertEquals(77.0, copy.pot.safe, 0.0); assertEquals(900.0, copy.deposit(), 0.0)
    }

    @Test fun pageShowsTheNewParts() {
        val page = File("src/main/assets/chart_ui.html").readText()
        for (x in listOf("id=\"stPotPills\"", "id=\"stSafe\"", "id=\"stMonth\"", "id=\"stShare\"", "id=\"stDay\"", "stNewsBlock(t, S)", "Квартальний звіт")) assertTrue(x, page.contains(x))
        val main = File("src/main/java/com/mexcai/trader/MainActivity.kt").readText(); for (x in Regex("callBridge\\(['\"](stock[A-Za-z]+)").findAll(page).map { it.groupValues[1] }.toSet()) assertTrue(x, main.contains("fun $x("))
    }
}
