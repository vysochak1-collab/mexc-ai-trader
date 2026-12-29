package com.mexcai.trader

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.time.LocalDate
import java.time.ZonedDateTime
import java.util.TimeZone

/** v28.20: the stop and the take on the screen, clear signals, the widget, the chart and the accompaniment of an open stock position. */
class CoreV2820Test : StockWorldCases() {
    private val day2: LocalDate = UsSession.nextDay(next)
    private fun ny(d: LocalDate, h: Int, m: Int) = ZonedDateTime.of(d.year, d.monthValue, d.dayOfMonth, h, m, 0, 0, UsSession.NY).toInstant().toEpochMilli()
    private fun evening(w: StockWorld, d: StockDesk) { w.now = UsSession.closeMs(base) + 13 * 60_000L; d.step() }
    private fun touch(w: StockWorld, d: StockDesk, t: String = "AAA") { val open = UsSession.openMs(next); val l = d.plan.levels.first { it.ticker == t }; w.set(t, open + 60_000L, l.level - 0.01); w.now = open; w.run(d, open + 4 * 60_000L) }
    private fun position(w: StockWorld, d: StockDesk): StockTrade { evening(w, d); touch(w, d); val t = d.trades.single(); assertTrue(d.confirmEntry(t.id, t.entry).startsWith("✅")); return d.trades.single() }
    /** The daily candle of [day] and the price of the contract at its close. */
    private fun close(w: StockWorld, day: LocalDate, price: Double) {
        for (s in w.daily.keys.toList()) if (s == "SPY") w.daily[s]!!.add(DayBar(UsSession.toInt(day), 700.0, 703.0, 697.0, 700.0, 5e7)) else w.daily[s]!!.add(DayBar(UsSession.toInt(day), price, price * 1.004, price * 0.996, price, 2e6))
        w.set("AAA", UsSession.closeMs(day) - 60_000L, price)
    }
    private fun kyiv(body: () -> Unit) { val z = TimeZone.getDefault(); TimeZone.setDefault(TimeZone.getTimeZone("Europe/Kyiv")); try { body() } finally { TimeZone.setDefault(z) } }

    // ---- the stop and the take before the signal

    @Test fun levelsCarryTheStopAndTheTake() = kyiv {
        val w = world(stocks = 3); val d = w.desk(); evening(w, d); val a = d.toJson().getJSONObject("plan").getJSONArray("levels"); assertEquals(3, a.length())
        for (l in d.plan.levels) { val o = (0 until 3).map { a.getJSONObject(it) }.first { it.getString("ticker") == l.ticker }; assertEquals(l.level - 4 * l.atr, o.getDouble("stop"), 1e-9); assertEquals(l.level + 0.75 * l.atr, o.getDouble("take"), 1e-9); assertEquals(o.getDouble("sizeUsd") * 4 * l.atr / l.level, o.getDouble("riskUsd"), 1e-9) }
        // the message before the open names every level with both orders and says that it is not a signal yet
        w.run(d, UsSession.openMs(next) - 10 * 60_000L, 60_000L); val m = w.morning.split("\n"); assertEquals("Чекаю рівнів: 3. Це ще не сигнали, заходь лише після «⚡».", m[0]); assertEquals(5, m.size); assertEquals("Сесія до 23:00.", m.last())
        val l = d.plan.levels[0]; assertEquals("🎯 ${l.ticker} LONG ${StockFmt.px(l.level, 2)} • SL ${StockFmt.px(l.level - 4 * l.atr, 2)} • TP ${StockFmt.px(l.level + 0.75 * l.atr, 2)}", m[1])
        // and is not longer than a screen on a day with many levels
        val v = world(stocks = 12); val e = v.desk(); evening(v, e); v.now = UsSession.openMs(next) - 10 * 60_000L; e.step(); assertEquals(1 + 8 + 1 + 1, v.morning.split("\n").size); assertTrue(v.morning.contains("і ще 4 у вкладці «Акції»"))
    }

    // ---- the signal in the words of the crypto signals

    @Test fun signalReadsLikeACryptoSignal() = kyiv {
        val t = StockTrade("x", "MRNASTOCK_USDT", "MRNA", "Moderna, Inc.", 1, 20261229, ny(LocalDate.of(2026, 12, 29), 10, 0), entry = 216.32, atr = 17.4, stop = 146.72, take = 229.37, scale = 2, sizeUsd = 100.0, marginUsd = 50.0, leverage = 2, riskUsd = 32.17,
            sizePart = 0.1, fee = 0.0002, validTo = 217.94, validUntil = ny(LocalDate.of(2026, 12, 29), 15, 45), report = "12.02 до відкриття", contractSize = 0.01)
        assertEquals("⚡ MRNA LONG 2x • АКЦІЇ (3.22%)", StockTexts.signalTitle(t))
        assertEquals("💰 Маржа $50.00 × 2 = позиція $100.00\n🎯 Вхід зараз ≈ 216.32 • SL 146.72 • TP 229.37\nРизик $32.17 • Вхід не дорожче 217.94, до 22:45\nВихід: TP або порада програми перед закриттям біржі\n📅 Наступний звіт: 12.02 до відкриття", StockTexts.signalText(t))
        val h = StockTexts.signalHtml(t); for (x in listOf("<b>⚡ АКЦІЇ MEXC v", ": MRNA 🟢 LONG (2x)</b>", "Контракт: <code>MRNASTOCK_USDT</code>", "⚖️ <b>1. Плече та сума:</b>", "Маржа: <code>$50.00</code> | Позиція: <code>$100.00</code>", "К-сть: <code>0.462 акц. (46 конт.)</code> | Ризик (SL): <b>-$32.17</b> (3.22%)",
            "🚪 <b>2. Вхід:</b> <b>⚡ РИНКОВИЙ ОРДЕР (0.02%) ЗАРАЗ</b> ≈ <code>216.32</code>, не дорожче <code>217.94</code>, до 22:45", "🛑 <b>3. Stop-Loss (Stop-Market):</b> <code>146.72</code> (-32.2%)", "🎯 <b>4. Тейк і вихід:</b> лімітка <b>TP</b> на <code>229.37</code> (+6.0%)")) assertTrue("$x\n$h", h.contains(x))
        val s = t.copy(side = -1, stop = 285.92, take = 203.27, validTo = 214.7); assertEquals("⚡ MRNA SHORT 2x • АКЦІЇ (3.22%)", StockTexts.signalTitle(s)); assertTrue(StockTexts.signalText(s).contains("Вхід не дешевше 214.70, до 22:45")); assertTrue(StockTexts.signalHtml(s).contains("🔴 SHORT")); assertTrue(StockTexts.signalHtml(s).contains("<code>285.92</code> (-32.2%)")); assertTrue(StockTexts.signalHtml(s).contains("<code>203.27</code> (+6.0%)"))
        // after "Зайшов" the bot repeats what has to be placed on the exchange, already for the user's own price
        val own = t.copy(own = true, ownEntry = 216.60, ownEntryAt = 1L, ownStop = 147.0, ownTake = 229.65); val e = StockTexts.enteredHtml(own)
        for (x in listOf("Ціна входу: <code>216.60</code> (сигнал був <code>216.32</code>, гірше на 0.13%)", "🛑 SL (Stop-Market): <code>147.00</code> (-$32.1", "🎯 TP (лімітка): <code>229.65</code> (+$5.98)")) assertTrue("$x\n$e", e.contains(x))
    }

    // ---- the accompaniment

    @Test fun guideSaysWhatToDoNow() = kyiv {
        val w = world(); val d = w.desk(); val t = position(w, d); assertEquals(listOf("signal AAA LONG", "entered AAA"), w.log.takeLast(2))
        val g = d.guide(t, t.ownEntry, w.now); assertEquals(StockGuide.HOLD, g.code); assertEquals("✅ ТРИМАТИ", g.title); assertEquals(0, g.held); assertEquals("the entry stands at 4 / 4.75 of the way from the stop to the take", 4 / 4.75, g.place, 1e-6); assertEquals(g.place, g.entryPlace, 1e-9)
        assertEquals("Перша вечірня перевірка 17.12 о 22:45. До того працюють SL і TP", g.evening); assertEquals("перша перевірка 17.12 о 22:45", g.eveningShort); assertTrue(g.way, Regex("До тейка \\d+\\.\\d% \\(\\+\\$\\d+\\.\\d\\d\\), до стопа \\d+\\.\\d% \\(-\\$\\d+\\.\\d\\d\\)").matches(g.way))
        assertEquals(StockGuide.NEAR_STOP, d.guide(t, t.ownStop + 0.4 * t.atr, w.now).code); assertEquals(StockGuide.HOLD, d.guide(t, t.ownStop + 0.6 * t.atr, w.now).code); assertEquals(StockGuide.NEAR_TAKE, d.guide(t, t.ownTake - 0.05 * t.atr, w.now).code); assertEquals("no price: as at the entry", g.place, d.guide(t, 0.0, w.now).place, 1e-9)
        for (p in listOf(t.ownStop - 0.01, t.ownEntry * 0.6)) { val c = d.guide(t, p, w.now); assertEquals(StockGuide.CHECK, c.code); assertEquals("🚨 ПЕРЕВІР ПОЗИЦІЮ", c.title); assertTrue(c.way, c.way.startsWith("Ціна вже за SL: ")); assertEquals(0.0, c.place, 0.0) }; assertTrue(d.guide(t, t.ownEntry * 1.5, w.now).way.startsWith("Ціна вже за TP: "))
        // the next session has its evening level
        close(w, next, 90.0); w.run(d, UsSession.closeMs(next) + 14 * 60_000L, 60_000L); val x = d.trades.single(); assertEquals(UsSession.toInt(day2), x.exitDay); val lv = StockFmt.px(x.exitLevel, 2)
        val n = d.guide(x, 90.0, w.now); assertEquals(1, n.held); assertEquals("written at 23:14, the check is on the next evening", "17.12 о 22:45: закрити, якщо ціна вища за $lv. Зараз ні", n.evening); assertEquals("22:45: закрити, якщо вище $lv", n.eveningShort)
        w.now = UsSession.openMs(day2) + 60_000L; assertEquals("Сьогодні о 22:45: закрити, якщо ціна вища за $lv. Зараз так", d.guide(x, x.exitLevel + 0.01, w.now).evening)
        // the last of the ten sessions, and a trade that the rules have already ended
        var last = next; repeat(10) { last = UsSession.nextDay(last) }; w.now = UsSession.openMs(last) + 1L; val z = d.guide(x, 90.0, w.now); assertEquals(10, z.held); assertEquals("Сьогодні о 22:45: закрити, це остання сесія", z.evening); assertEquals("22:45: закрити, остання сесія", z.eveningShort); w.now = UsSession.openMs(day2) + 60_000L
        val c = d.guide(x.copy(closeAsked = x.exitDay), 95.0, w.now); assertEquals(StockGuide.CLOSE, c.code); assertEquals("🔔 ЗАКРИЙ ПОЗИЦІЮ", c.title); assertEquals("", c.evening)
        // a short is the mirror image
        val s = x.copy(side = -1, ownStop = x.ownEntry + 4 * x.atr, ownTake = x.ownEntry - 0.75 * x.atr); val q = d.guide(s, s.ownEntry, w.now); assertEquals(4 / 4.75, q.place, 1e-6); assertEquals(StockGuide.NEAR_STOP, d.guide(s, s.ownStop - 0.4 * s.atr, w.now).code); assertTrue(q.evening, q.evening.contains("якщо ціна нижча за $lv"))
        // the page gets the same words
        val o = d.toJson().getJSONArray("trades").getJSONObject(0); assertEquals(d.guide(x, d.priceOf("AAA_USDT"), w.now).evening, o.getJSONObject("guide").getString("evening")); assertTrue(o.getDouble("shares") > 0); assertTrue(o.getDouble("liq") < x.ownStop)
    }

    @Test fun everyEveningThereIsAnAnswer() {
        val w = world(); val d = w.desk(); val t = position(w, d); w.set("AAA", w.now + 1_000L, 90.0); w.run(d, UsSession.closeMs(next) - 1_000L, 60_000L); assertTrue("the day of the entry has no evening check", w.log.none { it.startsWith("hold") || it.startsWith("close") })
        close(w, next, 90.0); w.run(d, UsSession.closeMs(next) + 14 * 60_000L, 60_000L); val x = d.trades.single(); assertTrue("90 is below the evening level ${x.exitLevel}", 90.0 < x.exitLevel)
        w.run(d, UsSession.closeMs(day2) - 1_000L, 30_000L); assertEquals("once, though there are two looks", listOf("hold AAA 90.00"), w.log.filter { it.startsWith("hold") || it.startsWith("close") })
        val live = StockLive(x, 90.0, d.guide(x, 90.0)); assertTrue(StockTexts.holdTitle(live).startsWith("🌙 AAA: тримаємо далі, -")); assertTrue(StockTexts.holdText(live).startsWith("Ціна 90.00 не вища за вечірній рівень ${StockFmt.px(x.exitLevel, 2)}, тому не закриваємо."))
        // the daily prices have not come all day: that is said as well, not kept silent
        val u = world(); val g = u.desk(); position(u, g); close(u, next, 90.0); u.yahooWorks = false; u.run(g, UsSession.closeMs(day2) - 1_000L, 60_000L); assertEquals(listOf("no level AAA 90.00"), u.log.filter { it.startsWith("hold") || it.startsWith("close") || it.startsWith("no level") })
        assertTrue(StockTexts.holdTitle(live, false).startsWith("🌙 AAA: вечірньої поради немає, -")); assertTrue(StockTexts.holdText(live, false).startsWith("Yahoo Finance сьогодні не віддала денних цін"))
        // the next evening the price is above the level: close, and no "hold"
        close(w, day2, 90.0); w.run(d, UsSession.closeMs(day2) + 14 * 60_000L, 60_000L); val day3 = UsSession.nextDay(day2); val lv = d.trades.single().exitLevel; w.set("AAA", UsSession.openMs(day3), lv + 0.05); assertTrue(lv + 0.05 < t.ownTake)
        w.run(d, UsSession.closeMs(day3) - 1_000L, 30_000L); assertEquals(1, w.log.count { it.startsWith("hold") }); assertEquals(listOf("close AAA", "close AAA again"), w.log.filter { it.startsWith("close") })
        // a trade the user has not entered is followed silently
        val v = world(); val e = v.desk(); evening(v, e); touch(v, e); v.set("AAA", v.now + 1_000L, 90.0); close(v, next, 90.0); v.run(e, UsSession.closeMs(day2) - 1_000L, 60_000L); assertTrue(v.log.none { it.startsWith("hold") || it.startsWith("near") }); assertTrue(v.shade.isEmpty())
    }

    @Test fun closeToTheStopIsSaidOnce() {
        val w = world(); val d = w.desk(); val t = position(w, d); val p = t.ownStop + 0.3 * t.atr; w.set("AAA", w.now + 60_000L, p); w.run(d, w.now + 10 * 60_000L); assertEquals(1, w.log.count { it == "near stop AAA" }); assertTrue(d.trades.single().stopWarned)
        assertEquals("the shade says it too", StockGuide.NEAR_STOP, w.shade.single().guide.code); w.set("AAA", w.now + 1_000L, t.ownEntry); w.set("AAA", w.now + 120_000L, p); w.run(d, w.now + 300_000L); assertEquals(1, w.log.count { it == "near stop AAA" })
        val x = StockLive(d.trades.single(), p, d.guide(d.trades.single(), p)); assertTrue(StockTexts.nearStopTitle(x).startsWith("⚠️ AAA близько до стопа: -")); assertTrue(StockTexts.nearStopText(x).contains("SL ${StockFmt.px(t.ownStop, 2)}. Перевір, що Stop-Market стоїть на біржі."))
        w.set("AAA", w.now + 1_000L, t.ownStop - 0.1); w.run(d, w.now + 60_000L); assertTrue(w.log.contains("own AAA стоп")); assertTrue("the line in the shade goes away with the position", w.shade.isEmpty())
    }

    @Test fun collapseWhileTheExchangeIsClosedIsAnnouncedAtOnce() {
        val w = world(); val d = w.desk(); val t = position(w, d); close(w, next, 91.0); w.run(d, UsSession.closeMs(next) + 14 * 60_000L, 60_000L); val night = UsSession.closeMs(next) + 3 * 3_600_000L; w.set("AAA", night, t.entry * 0.62)
        w.run(d, night + 60_000L); assertEquals(1, w.log.count { it.startsWith("big move AAA") }); assertTrue(d.trades.single().ownOpen); w.run(d, UsSession.openMs(day2) - 60_000L, 60_000L); assertEquals("once a night", 1, w.log.count { it.startsWith("big move") }); assertTrue(w.log.none { it.startsWith("own") })
        val u = d.trades.single(); assertEquals("🚨 AAA LONG: ціна впала на 38% від входу", StockTexts.jumpTitle(u, u.ownEntry * 0.62)); assertEquals("🚨 AAA SHORT: ціна зросла на 45% від входу", StockTexts.jumpTitle(u.copy(side = -1), u.ownEntry * 1.45)); assertTrue(StockTexts.jumpText(u, u.ownEntry * 0.62).contains("SL ${StockFmt.px(u.ownStop, 2)}. Відкрий MEXC і перевір позицію: спрацював стоп чи акцію поділили (спліт)."))
        // after the open it turns out to be a collapse, and the stop is recorded
        w.run(d, UsSession.openMs(day2) + 5 * 60_000L); assertEquals(listOf("own AAA стоп"), w.log.filter { it.startsWith("own") })
        // nothing is said about a trade that the user has not entered
        val v = world(); val e = v.desk(); evening(v, e); touch(v, e); close(v, next, 91.0); v.run(e, UsSession.closeMs(next) + 14 * 60_000L, 60_000L); v.set("AAA", v.now + 1_000L, 50.0); v.run(e, v.now + 600_000L, 60_000L); assertTrue(v.log.none { it.startsWith("big move") })
        // a restart in the same night does not repeat it
        val file = File.createTempFile("stocks", ".json").also { it.delete() }; val x = world(); val f = x.desk(file); val q = position(x, f); close(x, next, 91.0); x.run(f, UsSession.closeMs(next) + 14 * 60_000L, 60_000L); x.set("AAA", x.now + 1_000L, q.entry * 1.5); x.run(f, x.now + 120_000L)
        val again = x.desk(file); x.run(again, x.now + 300_000L); assertEquals(1, x.log.count { it.startsWith("big move AAA +") }); file.delete()
    }

    @Test fun openPositionsStandInTheMorningMessageAndInTheShade() = kyiv {
        val w = world(stocks = 2); val d = w.desk(); evening(w, d); touch(w, d); val t = d.trades.single(); assertTrue("nothing while there is no position of the user", w.shade.isEmpty()); d.confirmEntry(t.id, t.entry); assertEquals("AAA", w.shade.single().trade.ticker)
        d.updateSettings("""{"enabled":false}"""); close(w, next, 90.0); w.run(d, UsSession.openMs(day2) - 5 * 60_000L, 60_000L); assertEquals("also with the signals switched off", 1, w.log.count { it == "open in 15 min, levels 0, own 1" })
        val x = d.trades.single(); assertTrue(w.morning, w.morning.startsWith("👤 AAA LONG: ${StockTexts.pct2(x.ownPct(90.0))} • SL ${StockFmt.px(x.ownStop, 2)} • TP ${StockFmt.px(x.ownTake, 2)}\n   Сьогодні о 22:45: закрити, якщо ціна вища за ${StockFmt.px(x.exitLevel, 2)}. Зараз ні\nСесія до 23:00.")); assertFalse(w.morning.contains("рівнів"))
        val s = w.shade.single(); assertEquals("🔴 AAA LONG ${x.leverage}x: ${StockTexts.pct2(x.ownPct(90.0))} (-${PriceFmt.usd(-x.ownUsd(90.0))})", StockTexts.liveTitle(s)); assertTrue(StockTexts.liveText(s), StockTexts.liveText(s).startsWith("Зараз 90.00 • SL ${StockFmt.px(x.ownStop, 2)} • TP ${StockFmt.px(x.ownTake, 2)}\n✅ ТРИМАТИ\n"))
        d.confirmExit(x.id, 90.0); assertTrue("gone at once", w.shade.isEmpty())
        // the scanner is stopped: no lines with old prices
        val v = world(); val e = v.desk(); position(v, e); assertEquals(1, v.shade.size); e.stopped(); assertTrue(v.shade.isEmpty()); v.run(e, v.now + 30_000L); assertEquals(1, v.shade.size)
    }

    // ---- the user's prices against the prices of the signals

    @Test fun ownPricesAreComparedWithTheSignals() {
        val w = world(); val d = w.desk(); evening(w, d); touch(w, d); val t = d.trades.single(); d.confirmEntry(t.id, t.entry * 1.002); val u = d.trades.single(); assertEquals(-0.2, u.entryGapPct, 0.001); assertNull("the trade is not over", u.gapPct); assertEquals("гірше на 0.20%", StockTexts.gap(u.entryGapPct))
        w.set("AAA", w.now + 1_000L, t.take + 0.2); w.run(d, w.now + 60_000L); val x = d.trades.single(); assertFalse(x.ruleOpen); assertTrue("the own take is higher, as the own entry", x.ownTake > x.take); if (x.ownOpen) d.confirmExit(x.id, x.take)
        val y = d.trades.single(); assertEquals(y.ownPct() - y.rulePct(), y.gapPct!!, 1e-9); assertTrue(y.gapPct!! < 0); val st = d.statsJson(); assertEquals(1, st.getInt("gapCount")); assertEquals(y.gapPct!!, st.getDouble("gapAvgPct"), 1e-9); assertEquals(y.gapPct!!, d.toJson().getJSONArray("trades").getJSONObject(0).getDouble("gapPct"), 1e-9)
        val s = t.copy(side = -1, own = true, ownEntry = t.entry * 1.002); assertEquals("a short sold higher is a better price", 0.2, s.entryGapPct, 0.001); assertEquals("краще на 0.20%", StockTexts.gap(s.entryGapPct)); assertEquals("та сама ціна", StockTexts.gap(0.001)); assertEquals(0.0, t.entryGapPct, 0.0)
        // the new fields survive a restart, and a trade of v28.19 has none of them
        val z = y.copy(contractSize = 0.01, stopWarned = true, jumpSaid = 20261217); assertEquals(z, StockTrade.fromJson(JSONObject(z.toJson().toString()))); val old = JSONObject(z.toJson().toString()); for (k in listOf("contractSize", "stopWarned", "jumpSaid")) old.remove(k)
        val o = StockTrade.fromJson(old); assertEquals(0L, o.lots); assertFalse(o.stopWarned); assertEquals(0, o.jumpSaid); assertTrue(o.shares > 0); assertEquals("1.08 акц. (108 конт.)", StockTexts.qty(z.copy(sizeUsd = 100.0, entry = 92.5)))
    }

    // ---- the widget and the chart

    @Test fun widgetTurnsOverPositionsAndSignals() {
        val w = world(stocks = 3); val d = w.desk(); assertEquals("", d.waitText()); evening(w, d); assertTrue(d.waitText(), d.waitText().startsWith("📈 Акції: чекаю рівнів 3, найближче AA")); assertTrue(d.overlayTrades().isEmpty()); touch(w, d); val a = d.trades.single(); assertEquals(listOf(a.id), d.overlayTrades().map { it.id })
        w.set("AAB", w.now + 1_000L, d.plan.levels.first { it.ticker == "AAB" }.level - 0.01); w.run(d, w.now + 60_000L); val b = d.trades.first { it.ticker == "AAB" }; assertEquals("the newest signal first", listOf("AAB", "AAA"), d.overlayTrades().map { it.ticker })
        d.confirmEntry(a.id, a.entry); assertEquals("the user's position stands before the signals", listOf("AAA", "AAB"), d.overlayTrades().map { it.ticker }); w.now = b.validUntil; assertEquals("the time for the entry is over", listOf("AAA"), d.overlayTrades().map { it.ticker }); d.confirmExit(a.id, a.entry); assertTrue(d.overlayTrades().isEmpty())
        d.updateSettings("""{"enabled":false}"""); assertEquals("", d.waitText())
    }

    @Test fun chartKnowsStocksFromCoins() {
        val w = world(stocks = 2); val d = w.desk(); assertNull(d.chartOf("AAAUSDT")); evening(w, d); val c = d.chartOf("AAAUSDT")!!; assertEquals("AAA_USDT", c.symbol); assertEquals("AAA", c.ticker); assertEquals(2, c.scale); assertEquals("without a level, by the list of contracts", "CALM", d.chartOf("calm_usdt")!!.ticker); assertNull(d.chartOf("BTCUSDT")); assertNull(d.chartOf(""))
        w.now = UsSession.openMs(next); val bars = d.chartCandles("AAA_USDT", 60); assertEquals(StockDesk.CHART_BARS, bars.size); assertEquals(w.now / 3_600_000L * 3_600_000L, bars.last().time); w.mexcWorks = false; assertTrue(d.chartCandles("AAA_USDT", 60).isEmpty())
        // a restored open trade is known before the list of contracts is loaded
        w.mexcWorks = true; touch(w, d); val e = world().desk(); e.importJson(JSONObject(d.exportJson().toString()), merge = false); assertEquals("AAA_USDT", e.chartOf("AAAUSDT")!!.symbol)
        val t = StockApi.parseTick(JSONObject("""{"symbol":"NVIDIA_USDT","lastPrice":190.5,"bid1":190.4,"ask1":190.6,"amount24":5000000,"fundingRate":0.0001,"riseFallRate":-0.0123,"timestamp":1}"""))!!; assertEquals(-0.0123, t.change24h, 0.0)
    }

    @Test fun pageAndAppFitTogether() {
        val page = File("src/main/assets/chart_ui.html").readText(); val main = File("src/main/java/com/mexcai/trader/MainActivity.kt").readText()
        for (x in listOf("id=\"chartStockBox\"", "id=\"chartCoinBox\"", "function stChartLines()", "function openStockChart(", "🚀 MEXC + Віджет", "id=\"stCompare\"", "⚡ ВХІД ЗАРАЗ")) assertTrue(x, page.contains(x))
        for (x in Regex("callBridge\\(['\"]([A-Za-z]+)").findAll(page).map { it.groupValues[1] }.toSet()) assertTrue(x, main.contains("fun $x("))
        assertEquals("the page for the computer is the same in both places", File("src/main/assets/pc_dashboard.html").readText(), File("../pc-client/index.html").readText())
    }
}
