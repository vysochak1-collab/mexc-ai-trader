package com.mexcai.trader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.TreeMap

/** v28.18: the "Акції" tab. */
class CoreV2818Test : StockWorldCases() {

    // ------------------------------------------------------------ calendar

    /** Weekdays without trading from the candles of SPY, 2005–2026. */
    private val closedDays = "20050117,20050221,20050325,20050530,20050704,20050905,20051124,20051226,20060102,20060116,20060220,20060414,20060529,20060704,20060904,20061123,20061225,20070101,20070102,20070115,20070219,20070406,20070528,20070704,20070903,20071122,20071225,20080101,20080121,20080218,20080321,20080526,20080704,20080901,20081127,20081225,20090101,20090119,20090216,20090410,20090525,20090703,20090907,20091126,20091225,20100101,20100118,20100215,20100402,20100531,20100705,20100906,20101125,20101224,20110117,20110221,20110422,20110530,20110704,20110905,20111124,20111226,20120102,20120116,20120220,20120406,20120528,20120704,20120903,20121029,20121030,20121122,20121225,20130101,20130121,20130218,20130329,20130527,20130704,20130902,20131128,20131225,20140101,20140120,20140217,20140418,20140526,20140704,20140901,20141127,20141225,20150101,20150119,20150216,20150403,20150525,20150703,20150907,20151126,20151225,20160101,20160118,20160215,20160325,20160530,20160704,20160905,20161124,20161226,20170102,20170116,20170220,20170414,20170529,20170704,20170904,20171123,20171225,20180101,20180115,20180219,20180330,20180528,20180704,20180903,20181122,20181205,20181225,20190101,20190121,20190218,20190419,20190527,20190704,20190902,20191128,20191225,20200101,20200120,20200217,20200410,20200525,20200703,20200907,20201126,20201225,20210101,20210118,20210215,20210402,20210531,20210705,20210906,20211125,20211224,20220117,20220221,20220415,20220530,20220620,20220704,20220905,20221124,20221226,20230102,20230116,20230220,20230407,20230529,20230619,20230704,20230904,20231123,20231225,20240101,20240115,20240219,20240329,20240527,20240619,20240704,20240902,20241128,20241225,20250101,20250109,20250120,20250217,20250418,20250526,20250619,20250704,20250901,20251127,20251225,20260101,20260119,20260216,20260403,20260525,20260619,20260703,20260907,20261126,20261225"
    /** Days of mourning, hurricane Sandy: nobody can know them in advance. */
    private val unplanned = setOf(20070102, 20121029, 20121030, 20181205, 20250109)

    @Test fun calendarMatches22YearsOfTheExchange() {
        val closed = closedDays.split(",").map { it.toInt() }.toHashSet()
        var d = LocalDate.of(2005, 1, 3)
        var n = 0
        while (d.isBefore(LocalDate.of(2026, 12, 29))) {
            val v = UsSession.toInt(d)
            val weekday = d.dayOfWeek.value <= 5
            if (v !in unplanned) assertEquals("$d", weekday && v !in closed, UsSession.isTradingDay(d))
            if (UsSession.isTradingDay(d)) n++
            d = d.plusDays(1)
        }
        assertEquals("5531 real sessions and the 5 unplanned days off", 5531 + unplanned.size, n)
        assertTrue("New Year on Friday", UsSession.isHoliday(LocalDate.of(2027, 1, 1)))
        assertEquals("4 July 2027 is a Sunday", LocalDate.of(2027, 7, 6), UsSession.nextDay(LocalDate.of(2027, 7, 2)))
        assertEquals(LocalDate.of(2027, 3, 29), UsSession.nextDay(LocalDate.of(2027, 3, 25)))   // Good Friday
    }

    private fun kyiv(ms: Long): String = java.time.Instant.ofEpochMilli(ms).atZone(ZoneId.of("Europe/Kyiv")).let { "%02d:%02d".format(it.hour, it.minute) }
    private fun at(y: Int, m: Int, d: Int, h: Int, min: Int, zone: String = "Europe/Kyiv"): Long = ZonedDateTime.of(y, m, d, h, min, 0, 0, ZoneId.of(zone)).toInstant().toEpochMilli()

    @Test fun sessionTimesInKyiv() {
        val dec = LocalDate.of(2026, 12, 29)
        assertEquals("16:30", kyiv(UsSession.openMs(dec))); assertEquals("23:00", kyiv(UsSession.closeMs(dec)))
        // the US changes its clocks on 14 March 2027, Ukraine on 28 March
        assertEquals("15:30", kyiv(UsSession.openMs(LocalDate.of(2027, 3, 15)))); assertEquals("16:30", kyiv(UsSession.openMs(LocalDate.of(2027, 3, 29))))
        assertEquals("short day", "20:00", kyiv(UsSession.closeMs(LocalDate.of(2026, 12, 24)))); assertEquals("20:00", kyiv(UsSession.closeMs(LocalDate.of(2026, 11, 27))))
        assertNull("16:29", UsSession.openNow(at(2026, 12, 29, 16, 29))); assertEquals(dec, UsSession.openNow(at(2026, 12, 29, 16, 30))); assertNull(UsSession.openNow(at(2026, 12, 29, 23, 0)))
        assertNull("Saturday", UsSession.openNow(at(2026, 12, 26, 18, 0)))
        assertEquals(LocalDate.of(2026, 12, 28), UsSession.lastClosed(at(2026, 12, 29, 23, 5), 720_000L)); assertEquals(dec, UsSession.lastClosed(at(2026, 12, 29, 23, 13), 720_000L))
        assertEquals("after midnight in Kyiv it is still the same evening in New York", dec, UsSession.lastClosed(at(2026, 12, 30, 1, 0)))
        assertEquals("Christmas and the weekend", LocalDate.of(2026, 12, 28), UsSession.currentOrNext(at(2026, 12, 25, 18, 0)))
        assertEquals(3, UsSession.sessionsBetween(LocalDate.of(2026, 12, 23), LocalDate.of(2026, 12, 29))); assertEquals(0, UsSession.sessionsBetween(dec, dec))
    }

    // ------------------------------------------------------------ data

    @Test fun contractNamesBecomeTickers() {
        assertEquals("NVDA", StockApi.tickerOf("NVDA_USDT PERPETUAL", "NVIDIA_USDT")); assertEquals("MU", StockApi.tickerOf("MUSTOCK_USDT PERPETUAL", "MUSTOCK_USDT"))
        assertEquals("BRK-B", StockApi.tickerOf("BRKBSTOCK_USDT PERPETUAL", "BRKBSTOCK_USDT")); assertEquals("T", StockApi.tickerOf("TSTOCK_USDT PERPETUAL", "TSTOCK_USDT")); assertNull(StockApi.tickerOf("700.HK_USDT", "X_USDT"))
        val raw = """{"success":true,"data":[
            {"symbol":"NVIDIA_USDT","displayNameEn":"NVDA_USDT PERPETUAL","state":0,"contractSize":0.01,"minVol":1,"maxLeverage":200,"takerFeeRate":0,"maintenanceMarginRate":0.004,"priceScale":2,"conceptPlate":["mc-trade-zone-Stock","mc-trade-zone-usstocks"]},
            {"symbol":"SOXL_USDT","displayNameEn":"SOXL_USDT PERPETUAL","state":0,"contractSize":0.01,"minVol":1,"maxLeverage":20,"takerFeeRate":0.0002,"maintenanceMarginRate":0.02,"priceScale":2,"conceptPlate":["mc-trade-zone-ETF"]},
            {"symbol":"BTC_USDT","displayNameEn":"BTC_USDT PERPETUAL","state":0,"conceptPlate":["mc-trade-zone-mainly"]},
            {"symbol":"SAMSUNG_USDT","displayNameEn":"SAMSUNG_USDT PERPETUAL","state":0,"conceptPlate":["mc-trade-zone-Stock"]},
            {"symbol":"FRHCSTOCK_USDT","displayNameEn":"FRHC_USDT PERPETUAL","state":0,"contractSize":0.01,"minVol":1,"maxLeverage":20,"takerFeeRate":0.0002,"maintenanceMarginRate":0.02,"priceScale":2,"conceptPlate":["mc-trade-zone-Stock","mc-trade-zone-tradfi"]},
            {"symbol":"NECSTOCK_USDT","displayNameEn":"NEC_USDT PERPETUAL","state":0,"conceptPlate":["mc-trade-zone-Stock","mc-trade-zone-jpstocks"]},
            {"symbol":"OPENAI_USDT","displayNameEn":"OPENAI_USDT PERPETUAL","state":0,"conceptPlate":["mc-trade-zone-Stock","mc-trade-zone-preipo","mc-trade-zone-usstocks"]},
            {"symbol":"OLDSTOCK_USDT","displayNameEn":"OLDSTOCK_USDT PERPETUAL","state":3,"conceptPlate":["mc-trade-zone-usstocks"]}]}"""
        val c = StockApi.parseContracts(raw)
        assertEquals(listOf("NVDA", "SOXL", "FRHC"), c.map { it.ticker }); assertEquals(0.004, c[0].maintenanceRate, 1e-9); assertEquals(0.0002, c[1].takerFee, 1e-9)
    }

    @Test fun yahooCandlesAreParsed() {
        val t = { d: LocalDate -> UsSession.openMs(d) / 1000 }
        val a = LocalDate.of(2026, 12, 23); val b = LocalDate.of(2026, 12, 24); val c = LocalDate.of(2026, 12, 28)
        val raw = """{"chart":{"result":[{"meta":{"currency":"USD","instrumentType":"ETF","longName":"ProShares UltraPro Short QQQ"},"timestamp":[${t(a)},${t(b)},${t(c)}],
            "indicators":{"quote":[{"open":[10,null,11],"high":[10.5,null,11.5],"low":[9.5,null,10.5],"close":[10.2,null,11.2],"volume":[1000,null,2000]}]}}]}}"""
        val h = StockApi.parseDaily(raw)!!
        assertEquals("a halted day is left out", listOf(20261223, 20261228), h.bars.map { it.date }); assertEquals(11.2, h.bars[1].close, 1e-9)
        assertTrue(StockApi.isInverseFund(h)); assertFalse(StockApi.isInverseFund(StockHistory(h.bars, "USD", "ETF", "ProShares UltraPro QQQ")))
        assertFalse("a company may have any name", StockApi.isInverseFund(StockHistory(h.bars, "USD", "EQUITY", "Bear Creek Mining")))
    }

    // ------------------------------------------------------------ money

    @Test fun sizeAndLeverageKeepTheLiquidationBehindTheStop() {
        val nvda = StockContract("NVIDIA_USDT", "NVDA", 0.01, 1.0, 200, 0.0, 0.004, 2)
        // 3 % ATR: the stop is 12 % away, the position is 15 % of the deposit, cut to a loss of 3 %
        val a = StockStake.of(1_000.0, 15.0, 100.0, 3.0, false, nvda, 5e7)
        assertEquals(150.0, a.sizeUsd, 1e-6); assertEquals(18.0, a.riskUsd, 1e-6); assertEquals(6, a.leverage); assertEquals(25.0, a.marginUsd, 1e-6)
        // 8 % ATR: the stop is 32 % away, so the size shrinks and the loss at the stop stays at 3 %
        val b = StockStake.of(1_000.0, 15.0, 100.0, 8.0, false, nvda, 5e7)
        assertEquals(30.0, b.riskUsd, 1e-6); assertEquals(93.75, b.sizeUsd, 1e-6); assertEquals(2, b.leverage)
        val w = StockStake.of(1_000.0, 15.0, 100.0, 3.0, true, nvda, 5e7); assertEquals("a weak market halves the size", 75.0, w.sizeUsd, 1e-6)
        val thin = StockStake.of(100_000.0, 15.0, 100.0, 3.0, false, nvda, 200_000.0); assertEquals("1 % of the turnover of a thin contract", 2_000.0, thin.sizeUsd, 1e-6)
        assertTrue("less than one contract", StockStake.of(10.0, 15.0, 190.0, 5.0, false, nvda.copy(minVol = 2.0), 5e7).tooSmall)
        for (atr in listOf(2.5, 3.0, 4.0, 5.0, 7.0, 10.0, 14.0)) for (mmr in listOf(0.004, 0.01, 0.02, 0.05)) {
            val lev = StockEngine.leverage(atr, 100.0, mmr, 200)
            val liquidation = 1.0 / lev - mmr      // distance of the liquidation of an isolated position
            assertTrue("ATR $atr, mmr $mmr: x$lev", lev == 1 || liquidation > 4.0 * atr / 100.0 * 1.1)
        }
    }

    // ------------------------------------------------------------ the whole flow with an artificial market

    @Test fun levelsArePreparedAfterTheClose() {
        val w = world(stocks = 3); w.add("SQQQ", strongDip(), "ETF", "ProShares UltraPro Short QQQ"); w.add("THIN", strongDip().map { DayBar(it.date, it.open, it.high, it.low, it.close, 1_000.0) })
        val d = w.desk()
        w.now = UsSession.closeMs(base) + 5 * 60_000L; d.step(); assertEquals("the daily candle is not final yet, the plan of the day before is not needed", 0, d.plan.levels.count { d.plan.forDate == UsSession.toInt(next) })
        w.now = UsSession.closeMs(base) + 13 * 60_000L; d.step()
        assertEquals(UsSession.toInt(next), d.plan.forDate); assertEquals("calm stocks, inverse funds and stocks without turnover are left out", setOf("AAA", "AAB", "AAC"), d.plan.levels.map { it.ticker }.toSet())
        val lv = d.plan.levels.first { it.ticker == "AAA" }; val f = StockEngine.facts(w.daily["AAA"]!!)!!
        assertEquals(94.0, f.close, 1e-9); assertEquals(f.close - f.atr, lv.level, 1e-9); assertTrue(f.rsi2 < 15.0); assertTrue(f.distance > 0.05)
        assertEquals("the deepest fall goes first", "AAC", d.plan.levels.first().ticker)
        assertEquals("nothing is loaded again", UsSession.toInt(base), d.plan.base)
    }

    @Test fun signalComesOnlyAtTheLevelAndOnlyInTheSession() {
        val w = world(); val d = w.desk(); w.now = UsSession.closeMs(base) + 13 * 60_000L; d.step()
        val lv = d.plan.levels.single(); val open = UsSession.openMs(next); val close = UsSession.closeMs(next)
        w.set("AAA", open - 5 * 3_600_000L, lv.level - 0.2)                       // touched at night on MEXC
        w.run(d, open - 20 * 60_000L, 600_000L); assertTrue("no signals outside the US session", w.signals.isEmpty())
        w.set("AAA", open - 60_000L, lv.level + 1.0)
        w.run(d, open - 60_000L); assertEquals(listOf("open in 15 min, levels 1"), w.log)
        w.run(d, open + 30 * 60_000L); assertTrue(w.signals.isEmpty())
        w.set("AAA", w.now + 60_000L, lv.level - 0.01); w.run(d, w.now + 5 * 60_000L)
        assertEquals("one signal, not one for every tick", 1, w.signals.size)
        val t = w.signals[0]; assertEquals(1, t.side); assertEquals("bought at the ask", (lv.level - 0.01) * 1.00025, t.entry, 1e-6)
        assertEquals(t.entry - 4 * lv.atr, t.stop, 1e-9); assertEquals(t.entry + 0.75 * lv.atr, t.take, 1e-9); assertEquals("one stock on its level is a weak day: two thirds of 15 %", 100.0, t.sizeUsd, 0.01); assertEquals(t.sizeUsd / t.leverage, t.marginUsd, 1e-9)
        assertTrue(StockTexts.signalText(t).startsWith("💰 Маржа ${PriceFmt.usd(t.marginUsd)} × ${t.leverage} = позиція $100.00\n🎯 Вхід зараз ≈ ${StockFmt.px(t.entry, 2)} • SL ${StockFmt.px(t.stop, 2)} • TP ${StockFmt.px(t.take, 2)}\n")); assertTrue(StockTexts.signalTitle(t).startsWith("⚡ AAA LONG ${t.leverage}x • АКЦІЇ ("))
        // another stock that comes to its level 10 minutes before the close is too late
        val w2 = world(); val d2 = w2.desk(); w2.now = UsSession.closeMs(base) + 13 * 60_000L; d2.step(); w2.now = open; w2.run(d2, close - 10 * 60_000L, 60_000L)
        w2.set("AAA", w2.now, lv.level - 0.5); w2.run(d2, close + 60_000L); assertTrue(w2.signals.isEmpty())
    }

    @Test fun newsGapSpreadAndFundingStopTheEntry() {
        val w = world(stocks = 3); val d = w.desk(); w.now = UsSession.closeMs(base) + 13 * 60_000L; d.step(); val open = UsSession.openMs(next)
        val lv = d.plan.levels.associateBy { it.ticker }
        w.set("AAA", open - 1, lv["AAA"]!!.level - 1.2 * lv["AAA"]!!.atr)          // opened more than 1 ATR below the level
        w.set("AAB", open - 1, lv["AAB"]!!.level - 0.1); w.spread["AAB_USDT"] = 0.006
        w.set("AAC", open - 1, lv["AAC"]!!.level - 0.1); w.funding["AAC_USDT"] = 0.002
        w.now = open; w.run(d, open + 5 * 60_000L); assertTrue(w.signals.isEmpty())
        assertEquals(StockLevel.GAP, d.plan.levels.first { it.ticker == "AAA" }.state); assertTrue(d.plan.levels.first { it.ticker == "AAB" }.note.startsWith("спред 0.60%")); assertTrue(d.plan.levels.first { it.ticker == "AAC" }.note.startsWith("фандинг 0.20%"))
        w.spread["AAB_USDT"] = 0.001; w.run(d, open + 8 * 60_000L); assertEquals("the spread has narrowed", listOf("AAB"), w.signals.map { it.ticker })
    }

    @Test fun fourNewTradesADayAndEightPlaces() {
        val w = world(stocks = 14); val d = w.desk(); w.now = UsSession.closeMs(base) + 13 * 60_000L; d.step(); assertEquals(14, d.plan.levels.size)
        val open = UsSession.openMs(next); for (l in d.plan.levels) w.set(l.ticker, open - 1, l.level - 0.05)
        w.now = open; w.run(d, open + 10 * 60_000L); assertEquals(4, w.signals.size); assertEquals("the best levels go first", d.plan.levels.take(4).map { it.ticker }, w.signals.map { it.ticker })
        // the next two sessions: the same levels are touched again, 8 trades are open after the first of them
        var day = next
        repeat(2) {
            for ((k, b) in w.daily) if (k != "SPY") { val l = b.last(); b.add(DayBar(UsSession.toInt(day), l.close, l.close * 1.001, l.close * 0.97, l.close * 0.985, 2_000_000.0)); w.set(k, UsSession.closeMs(day) - 1_000L, l.close * 0.985) }
            w.daily["SPY"]!!.add(DayBar(UsSession.toInt(day), 700.0, 703.0, 697.0, 700.5, 5e7))
            w.run(d, UsSession.closeMs(day) + 14 * 60_000L, 60_000L); val nd = UsSession.nextDay(day); assertEquals(UsSession.toInt(nd), d.plan.forDate)
            for (l in d.plan.levels) w.set(l.ticker, UsSession.openMs(nd) - 1, l.level - 0.01)
            w.run(d, UsSession.openMs(nd) + 10 * 60_000L, 60_000L); day = nd
        }
        assertEquals(8, d.trades.count { it.isOpen }); assertEquals(8, w.signals.size)
        assertTrue(d.plan.levels.joinToString { "${it.ticker} ${it.state} ${it.note}" }, d.plan.levels.any { it.note == "усі 8 місць зайняті" })
    }

    private fun withPosition(w: StockWorld, d: StockDesk): StockTrade {
        w.now = UsSession.closeMs(base) + 13 * 60_000L; d.step(); val lv = d.plan.levels.single(); val open = UsSession.openMs(next)
        w.set("AAA", open + 60_000L, lv.level); w.now = open; w.run(d, open + 5 * 60_000L); return d.trades.single()
    }

    /** Daily candle of [day] and the price of the contract at its close. */
    private fun closeDay(w: StockWorld, day: LocalDate, close: Double, high: Double = close * 1.004, low: Double = close * 0.996) {
        w.daily["AAA"]!!.add(DayBar(UsSession.toInt(day), close, high, low, close, 2_000_000.0)); w.daily["SPY"]!!.add(DayBar(UsSession.toInt(day), 700.0, 703.0, 697.0, 700.5, 5e7))
        w.set("AAA", UsSession.closeMs(day) - 20 * 60_000L, close)
    }

    @Test fun eveningRuleAsksToCloseAndReminds() {
        val w = world(); val d = w.desk(); val t = withPosition(w, d); assertTrue(d.confirmEntry(t.id, t.entry).startsWith("✅ AAA: вхід"))
        closeDay(w, next, 91.0, high = 92.0, low = 90.0); w.run(d, UsSession.closeMs(next) + 14 * 60_000L, 60_000L)
        assertFalse("no evening check on the day of the entry", w.log.any { it.startsWith("close") })
        val day2 = UsSession.nextDay(next); val x = d.trades.single(); assertEquals(UsSession.toInt(day2), x.exitDay); assertEquals("yesterday's high or the mean of four closes", 92.0, x.exitLevel, 1e-9)
        w.set("AAA", UsSession.closeMs(day2) - 30 * 60_000L, 92.3)                   // above 92, below the take
        assertTrue(92.3 < x.ownTake)
        w.run(d, UsSession.closeMs(day2) - 14 * 60_000L, 20_000L); assertEquals(listOf("close AAA"), w.log.filter { it.startsWith("close") })
        val r = d.trades.single(); assertFalse(r.ruleOpen); assertEquals(StockEngine.WHY_EVENING, r.why); assertEquals(92.3, r.exit, 1e-9); assertTrue("the position of the user stays open until he closes it", r.ownOpen); assertEquals(UsSession.toInt(day2), r.closeAsked)
        w.run(d, UsSession.closeMs(day2) + 60_000L, 20_000L); assertEquals(listOf("close AAA", "close AAA again"), w.log.filter { it.startsWith("close") })
        val msg = d.confirmExit(t.id, 92.4); val done = d.trades.single(); assertFalse(done.isOpen)
        val pct = ((92.4 / t.entry - 1) - 0.0002 * (1 + 92.4 / t.entry)) * 100; assertEquals(pct, done.ownPct(), 1e-9); assertEquals(100.0 * pct / 100, done.ownUsd(), 0.01); assertTrue(msg, msg.contains("результат"))
        val s = d.statsJson(); assertEquals(1, s.getInt("ownCount")); assertEquals(1, s.getInt("ruleWins")); assertEquals(done.ownUsd(), s.getDouble("ownUsd"), 1e-9)
        assertEquals("Ця угода вже закрита", d.confirmExit(t.id, 95.0))
    }

    @Test fun takeAndStopWorkAroundTheClock() {
        val w = world(); val d = w.desk(); val t = withPosition(w, d); d.confirmEntry(t.id, t.entry)
        closeDay(w, next, 91.0); w.set("AAA", UsSession.closeMs(next) + 4 * 3_600_000L, t.take + 0.1)          // 3 o'clock at night
        w.run(d, UsSession.closeMs(next) + 5 * 3_600_000L, 60_000L); val x = d.trades.single(); assertEquals(StockEngine.WHY_TAKE, x.why); assertEquals(t.take, x.exit, 1e-9); assertEquals(StockEngine.WHY_TAKE, x.ownWhy); assertTrue(w.log.contains("own AAA тейк"))
        val w2 = world(); val d2 = w2.desk(); val t2 = withPosition(w2, d2); w2.set("AAA", w2.now + 60_000L, t2.stop - 0.5); w2.run(d2, w2.now + 120_000L); assertEquals(StockEngine.WHY_STOP, d2.trades.single().why)
    }

    @Test fun collapseIsAStopAndASplitIsNot() {
        // the stock lost three quarters of its price in one minute: the stop is filled at the new price
        val w = world(); val d = w.desk(); val t = withPosition(w, d); d.confirmEntry(t.id, t.entry); w.daily["AAA"]!!.add(DayBar(UsSession.toInt(next), 91.0, 91.5, 90.5, 91.0, 1e6))
        w.set("AAA", w.now + 60_000L, t.entry / 4); w.run(d, w.now + 120_000L); val x = d.trades.single(); assertEquals(StockEngine.WHY_STOP, x.why); assertEquals(t.entry / 4, x.exit, 1e-9); assertEquals(t.entry / 4, x.ownExit, 1e-9); assertTrue(w.log.contains("own AAA стоп"))
        // an ordinary touch is recorded at the stop itself
        val w0 = world(); val d0 = w0.desk(); val t0 = withPosition(w0, d0); w0.set("AAA", w0.now + 60_000L, t0.stop - 0.1); w0.run(d0, w0.now + 120_000L); assertEquals(t0.stop, d0.trades.single().exit, 1e-9)
        // four shares for one: Yahoo has divided the old prices too. Before the session it cannot be told from a collapse
        fun split(phoneOff: Boolean) {
            val file = File.createTempFile("stocks", ".json").also { it.delete() }; val v = world(); val e = v.desk(file); val q = withPosition(v, e); e.confirmEntry(q.id, q.entry); val day2 = UsSession.nextDay(next)
            closeDay(v, next, 91.0); v.now = UsSession.closeMs(next) + 60_000L; e.step(); v.set("AAA", UsSession.openMs(day2) - 8 * 3_600_000L, 91.0 / 4)
            if (!phoneOff) { v.run(e, UsSession.openMs(day2) - 3_600_000L, 60_000L); assertTrue("waits for the session", e.trades.single().ownOpen); assertFalse(v.log.any { it.startsWith("own") }) }
            v.daily["AAA"] = v.daily["AAA"]!!.map { DayBar(it.date, it.open / 4, it.high / 4, it.low / 4, it.close / 4, it.volume * 4) }.toMutableList()
            val g = if (phoneOff) v.desk(file) else e; v.now = UsSession.openMs(day2) + 60_000L; v.run(g, UsSession.openMs(day2) + 240_000L)
            val y = g.trades.single(); assertEquals(StockEngine.WHY_SPLIT, y.why); assertEquals(StockEngine.WHY_SPLIT, y.ownWhy); assertEquals("no result, only the fees", -0.04, y.ownPct(), 1e-9); assertEquals(listOf("own AAA спліт акції"), v.log.filter { it.startsWith("own") }); file.delete()
        }
        split(phoneOff = false); split(phoneOff = true)
        assertTrue(StockTexts.closedTitle(d.trades.single().copy(ownWhy = StockEngine.WHY_SPLIT)).startsWith("⚠️ AAA: спліт")); assertTrue(StockTexts.closedTitle(x).startsWith("❌ AAA: стоп"))
    }

    @Test fun lookingAtPricesDoesNotWearOutTheMemory() {
        val file = File.createTempFile("stocks", ".json").also { it.delete() }; val w = world(); val d = w.desk(file); withPosition(w, d); val seen = LinkedHashSet<String>(); val end = w.now + 30 * 60_000L
        while (w.now < end) { w.now += 6_000L; d.step(); seen.add(file.readText()) }
        assertTrue("${seen.size} writes in 30 minutes", seen.size in 25..32); val saved = JSONObject(file.readText()).getJSONArray("trades").getJSONObject(0).getLong("checkedAt"); assertTrue("the time of the last look is at most a minute old", w.now - saved <= 66_000L); file.delete()
    }

    @Test fun missedTimeIsReplayed() {
        // the phone is off for two days: the take was reached and the price came back
        val file = File.createTempFile("stocks", ".json").also { it.delete() }
        val w = world(); val d = w.desk(file); val t = withPosition(w, d); d.confirmEntry(t.id, t.entry); val day2 = UsSession.nextDay(next)
        closeDay(w, next, 91.0); w.set("AAA", UsSession.openMs(day2) + 3_600_000L, t.take + 0.3); w.set("AAA", UsSession.openMs(day2) + 2 * 3_600_000L, 90.0); closeDay(w, day2, 90.0)
        w.now = UsSession.closeMs(day2) + 20 * 60_000L; val again = w.desk(file); assertEquals(1, again.trades.size); again.step(); val x = again.trades.single(); assertEquals(StockEngine.WHY_TAKE, x.why); assertEquals(StockEngine.WHY_TAKE, x.ownWhy); assertEquals("the price jumped over the take: the limit order is filled at the better price", t.take + 0.3, x.ownExit, 1e-9)
        // the same two days without the take: the evening rule of the second session ended the trade
        val f2 = File.createTempFile("stocks", ".json").also { it.delete() }; val w2 = world(); val e = w2.desk(f2); val t2 = withPosition(w2, e); e.confirmEntry(t2.id, t2.entry)
        closeDay(w2, next, 91.0, high = 91.5); closeDay(w2, day2, 92.0); w2.now = UsSession.closeMs(day2) + 6 * 3_600_000L; val e2 = w2.desk(f2); e2.step(); val y = e2.trades.single()
        assertEquals(StockEngine.WHY_EVENING, y.why); assertEquals(92.0, y.exit, 1e-9); assertEquals(UsSession.closeMs(day2), y.exitAt); assertTrue("the user's own position is only his to close", y.ownOpen)
        assertTrue(file.delete()); assertTrue(f2.delete())
    }

    @Test fun levelTouchedWhileThePhoneWasOffline() {
        val w = world(); val d = w.desk(); w.now = UsSession.closeMs(base) + 13 * 60_000L; d.step(); val lv = d.plan.levels.single(); val open = UsSession.openMs(next)
        w.set("AAA", open + 5 * 60_000L, lv.level - 0.1); w.set("AAA", open + 12 * 60_000L, lv.level + 0.2 * lv.atr)
        w.now = open + 20 * 60_000L; d.step(); assertEquals("still close enough", 1, w.signals.size)
        val w2 = world(); val d2 = w2.desk(); w2.now = UsSession.closeMs(base) + 13 * 60_000L; d2.step(); w2.set("AAA", open + 5 * 60_000L, lv.level - 0.1); w2.set("AAA", open + 12 * 60_000L, lv.level + 0.6 * lv.atr)
        w2.now = open + 20 * 60_000L; d2.step(); w2.run(d2, open + 60 * 60_000L); assertTrue("the price has run away", w2.signals.isEmpty())
    }

    @Test fun shortsOnlyInAFallingMarketAfterARally() {
        fun levels(spy: List<DayBar>): List<StockLevel> { val w = StockWorld(UsSession.closeMs(base) + 13 * 60_000L); w.add("SPY", spy); w.add("AAA", strongDip()); w.add("BBB", weakRally()); val d = w.desk(); d.step(); return d.plan.levels }
        assertEquals("the market rises", listOf(1), levels(spyUp()).map { it.side }); assertEquals("falls and has just risen for two days", setOf(1, -1), levels(spyDown(0.01)).map { it.side }.toSet()); assertEquals("falls without a rally", listOf(1), levels(spyDown(-0.01)).map { it.side })
        val w = StockWorld(UsSession.closeMs(base) + 13 * 60_000L); w.add("SPY", spyDown(0.01)); w.add("BBB", weakRally()); val d = w.desk(); d.step(); val lv = d.plan.levels.single(); assertTrue(lv.level > lv.close); val open = UsSession.openMs(next)
        w.set("BBB", open + 60_000L, lv.level + 0.02); w.now = open; w.run(d, open + 4 * 60_000L); val t = d.trades.single(); assertEquals(-1, t.side); assertTrue(t.stop > t.entry && t.take < t.entry); assertEquals("half a position in a weak market", 50.0, t.sizeUsd, 0.01)
        w.set("BBB", w.now + 30_000L, t.take - 0.01); w.run(d, w.now + 120_000L); assertTrue(d.trades.single().rulePct() > 0.0)
        val off = w.desk(); off.updateSettings("""{"shorts":false}"""); off.step(); w.now = open + 10 * 60_000L; w.set("BBB", w.now, lv.level + 0.02); off.step(); assertTrue(off.trades.isEmpty())
    }

    @Test fun failuresAreSaidAndRetried() {
        val w = world(); val d = w.desk(); w.yahooWorks = false; w.now = UsSession.closeMs(base) + 13 * 60_000L; d.step(); assertTrue(d.errorText, d.errorText.startsWith("Yahoo Finance не відповідає")); assertEquals(0, d.plan.base)
        w.yahooWorks = true; w.now += 60_000L; d.step(); assertEquals("not before 5 minutes have passed", 0, d.plan.base); w.now += 300_000L; d.step(); assertEquals(UsSession.toInt(base), d.plan.base); assertEquals("", d.errorText)
        // an unplanned day off: there is no candle for the day that the calendar calls a session
        val w2 = world(); for (k in w2.daily.keys.toList()) w2.daily[k]!!.removeAt(250); val e = w2.desk(); w2.now = UsSession.closeMs(base) + 13 * 60_000L; e.step(); assertTrue(e.errorText.startsWith("Чекаю денну свічку")); assertEquals(0, e.plan.base)
        w2.now = UsSession.closeMs(base) + 4 * 3_600_000L; e.step(); assertEquals(UsSession.toInt(base), e.plan.base); assertEquals("", e.errorText)
        // another price on MEXC than on the exchange: a split or a wrong contract
        val w3 = world(); w3.path["AAA_USDT"] = TreeMap(mapOf(0L to 47.0)); val g = w3.desk(); w3.now = UsSession.closeMs(base) + 13 * 60_000L; g.step(); assertTrue(g.plan.levels.isEmpty())
    }

    @Test fun ownDepositSettingsAndBackup() {
        val w = world(); val d = w.desk(deposit = 2_000.0); assertEquals(2_000.0, d.deposit(), 0.0); d.updateSettings("""{"depositUsdt":500}"""); assertEquals(500.0, d.deposit(), 0.0); d.updateSettings("""{"sizePct":20}"""); assertEquals("one button changes one setting", 500.0, d.deposit(), 0.0)
        val t = withPosition(w, d); assertEquals(500 * 0.2 * 2 / 3, t.sizeUsd, 0.01); d.updateSettings("""{"depositUsdt":0}"""); assertEquals(2_000.0, d.deposit(), 0.0)
        assertTrue(d.confirmEntry(t.id, t.entry * 2).startsWith("🛑 Перевір ціну")); d.confirmEntry(t.id, 0.0); assertEquals("Вхід уже записано", d.confirmEntry(t.id, 0.0)); d.undoEntry(t.id); assertFalse(d.trades.single().own); d.confirmEntry(t.id, t.entry)
        val copy = w.desk(); copy.importJson(JSONObject(d.exportJson().toString()), merge = true); assertEquals(20.0, copy.settings.sizePct, 0.0); assertEquals(d.trades.single(), copy.trades.single())
        copy.importJson(JSONObject(d.exportJson().toString()), merge = true); assertEquals("the same backup twice", 1, copy.trades.size)
        val j = d.toJson(); assertTrue(j.getBoolean("sessionOpen")); assertEquals(1, j.getJSONArray("trades").length()); assertEquals("DONE", j.getJSONObject("plan").getJSONArray("levels").getJSONObject(0).getString("state")); assertNotNull(j.getJSONObject("stats"))
    }

    @Test fun withoutTheStreamPricesComeOneByOne() {
        val w = world(); w.streamWorks = false; val d = w.desk(); val t = withPosition(w, d); assertEquals("AAA", t.ticker); w.set("AAA", w.now + 60_000L, t.take + 0.1); w.run(d, w.now + 120_000L); assertEquals(StockEngine.WHY_TAKE, d.trades.single().why)
    }

    @Test fun switchedOffMeansNoSignalsButOpenTradesAreFollowed() {
        val w = world(); val d = w.desk(); val t = withPosition(w, d); d.updateSettings("""{"enabled":false}"""); w.set("AAA", w.now + 60_000L, t.take + 0.1); w.run(d, w.now + 120_000L); assertEquals(StockEngine.WHY_TAKE, d.trades.single().why)
        val w2 = world(); val e = w2.desk(); e.updateSettings("""{"enabled":false}"""); w2.now = UsSession.closeMs(base) + 13 * 60_000L; e.step(); assertEquals(0, e.plan.base)
    }

    @Test fun pageHasTheTab() {
        val dir = listOf(File("src/main/assets"), File("app/src/main/assets")).first { it.isDirectory }; val page = File(dir, "chart_ui.html").readText()
        assertTrue(page.contains("id=\"tab-stocks\"")); assertEquals(5, Regex("class=\"nav-btn[^>]*data-tab=").findAll(page).count()); assertFalse("tabs are found by name, not by number", page.contains("querySelectorAll(\".nav-btn\")["))
        for (f in listOf("stockSettings", "stockEnter", "stockExit", "stockUndo", "stockRebuild", "stockOpenMexc")) assertTrue(f, page.contains(f))
    }
}
