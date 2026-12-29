package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.ReentrantLock
import kotlin.math.abs

/** Messages of the stock tab to the user. */
interface StockOut {
    fun signal(t: StockTrade)
    fun closeTonight(t: StockTrade, price: Double, closeMs: Long, reminder: Boolean)
    fun ownClosed(t: StockTrade)
    /** A quarter of an hour before the open: the levels of the day and the user's open positions. */
    fun beforeOpen(plan: StockPlan, own: List<StockLive>, openMs: Long, closeMs: Long)
    /** v28.19: the quarterly report of a stock from the user's own trade comes before the next session. */
    fun reportAhead(t: StockTrade) {}
    /** v28.19: the monthly settlement of the separate deposit or the yearly return from its Safe. */
    fun moneyMoved(text: String) {}
    /** v28.20: the user has entered. */
    fun entered(t: StockTrade) {}
    /** v28.20: in the evening the rules leave the position of the user open. [known] = false: the level of the evening could not be calculated. */
    fun holdTonight(x: StockLive, known: Boolean) {}
    /** v28.20: the price has come close to the stop, once per trade. */
    fun nearStop(x: StockLive) {}
    /** v28.20: more than 30 % away from the entry while the exchange is closed, so it cannot be told whether it is a collapse or a split. */
    fun bigMove(t: StockTrade, price: Double) {}
    /** v28.20: the open positions of the user for the notification that stays in the shade. */
    fun live(list: List<StockLive>) {}
    fun changed()
}

/** The user's result of a month in the stock tab. */
class StockMonth(val usd: Double, val trades: Int)

/**
 * v28.18: the "Акції" tab. Once a day after the close of the US session it prepares price levels for the next one, during the session
 * it gives a signal when a contract of MEXC reaches its level, follows the open trades and says in the evening which of them to close.
 * It has its own file, deposit, places and statistics and never touches the crypto journal, the Safe or their limits.
 */
class StockDesk(
    private val file: File?,
    private val data: StockData,
    private val out: StockOut,
    private val mainDeposit: () -> Double,
    /** Which part of the Safe returns to work on 1 January, 0.7 as in the crypto part. */
    private val yearlyReturn: () -> Double = { 0.7 },
    /** A fresh price from the live stream or null. */
    private val quote: (String) -> StockTick?,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    @Volatile var settings: StockSettings = StockSettings()
        private set
    @Volatile var plan: StockPlan = StockPlan()
        private set
    @Volatile var trades: List<StockTrade> = emptyList()
        private set
    /** The Safe of the separate deposit. While the deposit is shared with crypto, the Safe of the crypto part is used. */
    @Volatile var pot: StockPot = StockPot()
        private set
    @Volatile var busyText: String = ""
        private set
    @Volatile var errorText: String = ""
        private set

    private val lock = Any()
    private val stepLock = ReentrantLock()
    private var saidBeforeOpen = 0
    private var eveningMark = ""
    private var lastLookMs = 0L
    private var lastStepMs = 0L
    private var savedAtMs = 0L
    private var nextPlanTryMs = 0L
    private var nextReportsTryMs = 0L
    private var nextExitTryMs = 0L
    private var contracts: List<StockContract> = emptyList()
    private var contractsAtMs = 0L
    private var cacheBase = 0
    private val factsCache = ConcurrentHashMap<String, StockFacts>()
    private val barsCache = ConcurrentHashMap<String, List<DayBar>>()
    private val namesCache = ConcurrentHashMap<String, String>()
    private val unusable: MutableSet<String> = Collections.newSetFromMap(ConcurrentHashMap())
    private val restTicks = ConcurrentHashMap<String, StockTick>()
    private val restTickAt = ConcurrentHashMap<String, Long>()
    private val retryAt = ConcurrentHashMap<String, Long>()
    private val notSplit = ConcurrentHashMap<String, Int>()

    init { load() }

    // ---------------------------------------------------------------- storage

    private fun load() {
        val f = file ?: return
        try {
            if (f.exists()) restore(JSONObject(f.readText()))
        } catch (_: Exception) {
        }
    }

    private fun restore(o: JSONObject) {
        o.optJSONObject("settings")?.let { settings = StockSettings.fromJson(it) }
        o.optJSONObject("plan")?.let { plan = StockPlan.fromJson(it) }
        o.optJSONObject("pot")?.let { pot = StockPot.fromJson(it) }
        val a = o.optJSONArray("trades") ?: JSONArray()
        trades = (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(StockTrade::fromJson) }.filter { it.id.isNotBlank() }
        saidBeforeOpen = o.optInt("saidBeforeOpen")
        eveningMark = o.optString("eveningMark")
    }

    private fun save() {
        savedAtMs = clock()
        val f = file ?: return
        try {
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(exportJson().toString())
            if (!tmp.renameTo(f)) { f.delete(); tmp.renameTo(f) }
        } catch (_: Exception) {
        }
    }

    /** Everything that a backup needs. */
    fun exportJson(): JSONObject = synchronized(lock) {
        JSONObject().apply {
            put("settings", settings.toJson())
            put("plan", plan.toJson())
            put("pot", pot.toJson())
            put("trades", JSONArray().also { a -> trades.forEach { a.put(it.toJson()) } })
            put("saidBeforeOpen", saidBeforeOpen)
            put("eveningMark", eveningMark)
        }
    }

    /** Trades of a backup are added to the present ones. Its settings are used only when nothing has been set up here yet. */
    fun importJson(o: JSONObject, merge: Boolean) {
        synchronized(lock) {
            val untouched = trades.isEmpty() && settings == StockSettings()
            if (!merge || untouched) {
                o.optJSONObject("settings")?.let { settings = StockSettings.fromJson(it, settings) }
                o.optJSONObject("pot")?.let { pot = StockPot.fromJson(it) }
            }
            val a = o.optJSONArray("trades") ?: JSONArray()
            val came = (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(StockTrade::fromJson) }.filter { it.id.isNotBlank() }
            val ids = came.mapTo(HashSet()) { it.id }
            trades = ((if (merge) trades.filter { it.id !in ids } else emptyList()) + came).sortedBy { it.openedAt }.takeLast(MAX_TRADES)
            save()
        }
        out.changed()
    }

    private fun putTrade(t: StockTrade) = synchronized(lock) {
        val i = trades.indexOfFirst { it.id == t.id }
        trades = (if (i >= 0) trades.toMutableList().also { it[i] = t } else trades + t).takeLast(MAX_TRADES)
        save()
    }

    /** Changes the current version of a trade, so that a button pressed during a network request is not overwritten. */
    private fun change(id: String, f: (StockTrade) -> StockTrade?): StockTrade? = synchronized(lock) {
        val cur = trades.firstOrNull { it.id == id } ?: return null
        val next = f(cur) ?: return null
        if (next != cur) putTrade(next)
        next
    }

    private fun mark(lv: StockLevel, state: String, note: String) = synchronized(lock) {
        plan = plan.copy(levels = plan.levels.map { if (it.symbol == lv.symbol && it.side == lv.side) it.copy(state = state, note = note) else it })
    }

    // ---------------------------------------------------------------- buttons

    fun updateSettings(json: String) {
        try {
            synchronized(lock) {
                val before = settings
                settings = StockSettings.fromJson(JSONObject(json), before)
                // A deposit typed by hand starts a new count: later profit is measured from it
                val separate = settings.depositUsdt > 0.0
                if (separate && settings.depositUsdt != before.depositUsdt) pot = pot.copy(hwm = settings.depositUsdt)
                if (separate != before.depositUsdt > 0.0) {
                    // Results that have not been settled yet follow the open trades to the new deposit, nothing is counted twice or lost
                    val settled = pot.monthKey
                    trades = trades.map { t ->
                        val moves = t.ownOpen || (!separate && t.own && t.ownPot && monthKey(t.ownExitAt) > settled)
                        if (moves) t.copy(ownPot = separate) else t
                    }
                    if (separate) pot = pot.copy(monthKey = monthKey(clock(), -1), year = yearOf(clock()))
                }
                save()
            }
            out.changed()
        } catch (_: Exception) {
        }
    }

    fun deposit(): Double = settings.depositUsdt.takeIf { it > 0.0 } ?: mainDeposit()

    /** The amount in the Safe of the tab, typed by hand. */
    fun setSafe(usd: Double) {
        if (!usd.isFinite() || usd < 0.0) return
        synchronized(lock) { pot = pot.copy(safe = usd.coerceAtMost(100_000_000.0)); save() }
        out.changed()
    }

    // ---------------------------------------------------------------- reinvestment

    /** UTC months, as in the crypto journal. [shift] = -1 is the month before. */
    private fun monthKey(ms: Long, shift: Int = 0): String =
        YearMonth.from(Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC)).plusMonths(shift.toLong()).toString()

    private fun yearOf(ms: Long): Int = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).year

    /** The user's closed trades of a month: those that belong to the shared deposit ([ownPot] = false) or to the separate one. */
    fun monthResult(key: String, ownPot: Boolean): StockMonth {
        val list = trades.filter { it.own && !it.ownOpen && it.ownPot == ownPot && monthKey(it.ownExitAt) == key }
        return StockMonth(list.sumOf { it.ownUsd() }, list.size)
    }

    /** Settles the finished month and the finished year of the separate deposit. The shared one is settled together with crypto. */
    fun settle(now: Long = clock()) {
        val said = ArrayList<String>()
        synchronized(lock) {
            if (settings.depositUsdt <= 0.0) return
            val last = monthKey(now, -1)
            if (pot.monthKey < last) {
                // Usually one month, more when the phone was off for long
                var key = if (pot.monthKey.isBlank()) last else maxOf(YearMonth.parse(pot.monthKey).plusMonths(1).toString(), monthKey(now, -12))
                while (key <= last) {
                    val m = monthResult(key, ownPot = true)
                    if (m.trades > 0) {
                        val r = CapitalRules.settleMonth(settings.depositUsdt, pot.safe, pot.hwm, m.usd, settings.reinvestPct / 100.0)
                        settings = settings.copy(depositUsdt = r.work)
                        pot = pot.copy(safe = r.safe, hwm = r.hwm, lastToWork = r.toWork, lastToSafe = r.toSafe)
                        said.add("📅 Акції, місяць $key: результат ${signedUsd(m.usd)}. У роботу ${signedUsd(r.toWork)}, у Сейф +${PriceFmt.usd(r.toSafe)}. Тепер у роботі ${PriceFmt.usd(r.work)}, у Сейфі ${PriceFmt.usd(r.safe)}")
                    }
                    key = YearMonth.parse(key).plusMonths(1).toString()
                }
                pot = pot.copy(monthKey = last)
                save()
            }
            val year = yearOf(now)
            if (pot.year < year) {
                val part = yearlyReturn()
                if (pot.year > 0 && part > 0.0 && pot.safe > 0.01) {
                    val r = CapitalRules.returnFromSafe(settings.depositUsdt, pot.safe, pot.hwm, part)
                    settings = settings.copy(depositUsdt = r.work)
                    pot = pot.copy(safe = r.safe, hwm = r.hwm)
                    said.add("🎆 Акції, новий рік: із Сейфу в роботу +${PriceFmt.usd(r.toWork)}. Тепер у роботі ${PriceFmt.usd(r.work)}, у Сейфі ${PriceFmt.usd(r.safe)}")
                }
                pot = pot.copy(year = year)
                save()
            }
        }
        for (s in said) out.moneyMoved(s)
        if (said.isNotEmpty()) out.changed()
    }

    /** The user has opened the position on MEXC at [price]. Returns a text for the user. */
    fun confirmEntry(id: String, price: Double): String {
        val now = clock()
        val cur = trades.firstOrNull { it.id == id } ?: return "Сигнал не знайдено"
        if (cur.own) return "Вхід уже записано"
        if (!cur.ruleOpen) return "🛑 Угода за правилами вже закрита (${cur.why}): входити пізно"
        val px = if (price.isFinite() && price > 0.0) price else live(cur.symbol, now)?.price ?: cur.entry
        if (abs(px / cur.entry - 1.0) > 0.25) return "🛑 Перевір ціну: ${StockFmt.px(px, cur.scale)} далеко від сигналу ${StockFmt.px(cur.entry, cur.scale)}"
        change(id) {
            it.copy(
                own = true, ownPot = settings.depositUsdt > 0.0, ownEntry = px, ownEntryAt = now, ownExit = 0.0, ownExitAt = 0L, ownWhy = "",
                ownStop = StockEngine.stop(it.side, px, it.atr), ownTake = StockEngine.take(it.side, px, it.atr)
            )
        }
        trades.firstOrNull { it.id == id }?.let(out::entered)
        out.live(ownLive(now))
        out.changed()
        return "✅ ${cur.ticker}: вхід ${StockFmt.px(px, cur.scale)} записано. Постав на біржі SL ${StockFmt.px(StockEngine.stop(cur.side, px, cur.atr), cur.scale)} і TP ${StockFmt.px(StockEngine.take(cur.side, px, cur.atr), cur.scale)}"
    }

    fun confirmExit(id: String, price: Double): String {
        val now = clock()
        val cur = trades.firstOrNull { it.id == id } ?: return "Угоду не знайдено"
        if (!cur.ownOpen) return "Ця угода вже закрита"
        val px = if (price.isFinite() && price > 0.0) price else live(cur.symbol, now)?.price ?: return "Немає ціни: введи її вручну"
        val done = change(id) { if (it.ownOpen) it.copy(ownExit = px, ownExitAt = now, ownWhy = "закрито вручну") else null } ?: return "Ця угода вже закрита"
        out.live(ownLive(now))
        out.changed()
        return "✅ ${done.ticker}: закрито ${StockFmt.px(px, done.scale)}, результат ${StockFmt.pct(done.ownPct())} (${signedUsd(done.ownUsd())})"
    }

    /** The button was pressed by mistake: the position was not opened. */
    fun undoEntry(id: String): String {
        change(id) { if (it.ownOpen) it.copy(own = false, ownEntry = 0.0, ownEntryAt = 0L, ownStop = 0.0, ownTake = 0.0, stopWarned = false) else null } ?: return "Нема чого скасовувати"
        out.live(ownLive(clock()))
        out.changed()
        return "Позначку «Зайшов» знято"
    }

    /** The button "Оновити рівні". */
    fun rebuildPlan() {
        nextPlanTryMs = 0L
        synchronized(lock) { plan = plan.copy(base = 0) }
        cacheBase = 0
        step()
    }

    // ---------------------------------------------------------------- the loop

    /** One turn of the loop. Returns how long to wait for the next one. */
    fun step(): Long {
        if (!stepLock.tryLock()) return 5_000L
        try {
            val now = clock()
            settle(now)
            // With the signals switched off an open trade still needs its evening price
            if (settings.enabled || trades.any { it.isOpen }) { refreshPlan(now); refreshReports(now); refreshExitLevels(now) }
            followOpen(clock())
            val at = clock()
            val session = UsSession.openNow(at)
            if (session != null) {
                eveningCheck(at, session)
                if (settings.enabled) lookForEntries(at, session)
            } else sayBeforeOpen(at)
            out.live(ownLive(at))
            lastStepMs = at
            val anyOpen = trades.any { it.isOpen }
            return when {
                session != null && (anyOpen || (settings.enabled && plan.levels.any { it.state == StockLevel.WAIT })) -> 6_000L
                anyOpen -> 20_000L
                // The minute before the open must not be slept through
                else -> (UsSession.openMs(UsSession.currentOrNext(at)) - at).let { if (it in 1L..60_000L) it + 1_000L else 60_000L }
            }
        } finally {
            stepLock.unlock()
        }
    }

    private fun live(symbol: String, now: Long): StockTick? {
        quote(symbol)?.let { return it }
        // Without the live stream each price is asked for separately, not more often than once in 8 seconds
        val at = restTickAt[symbol] ?: 0L
        if (now - at < 8_000L) return restTicks[symbol]
        restTickAt[symbol] = now
        val t = data.tick(symbol)
        if (t != null) restTicks[symbol] = t else restTicks.remove(symbol)
        return t
    }

    // ---------------------------------------------------------------- levels for the next session

    private fun fail(text: String, now: Long, retryMs: Long) {
        errorText = text
        busyText = ""
        nextPlanTryMs = now + retryMs
        out.changed()
    }

    private fun refreshPlan(now: Long) {
        val base = UsSession.lastClosed(now, PLAN_DELAY_MS)
        if (plan.base == UsSession.toInt(base) || now < nextPlanTryMs) return
        try {
            buildPlan(base, now)
        } catch (e: Exception) {
            fail("Не вдалося підготувати рівні: ${e.message}", now, 300_000L)
        } finally {
            busyText = ""
        }
    }

    private fun contractList(now: Long): List<StockContract> {
        if (contracts.isEmpty() || now - contractsAtMs > 12L * 3_600_000L) {
            val c = data.contracts()
            if (c.isNotEmpty()) { contracts = c; contractsAtMs = now }
        }
        return contracts
    }

    private fun contractOf(symbol: String, now: Long): StockContract? = contractList(now).firstOrNull { it.symbol == symbol }

    private fun loadHistory(ticker: String, day: Int, keepBars: Boolean): Boolean {
        if (factsCache.containsKey(ticker) && (!keepBars || barsCache.containsKey(ticker))) return true
        if (ticker in unusable && !keepBars) return true
        val h = data.daily(ticker) ?: return false
        if (h.waitsFor(day)) return false
        val bars = h.bars.filter { it.date <= day }
        if (keepBars) barsCache[ticker] = bars
        val f = if (h.currency == "USD" && !StockApi.isInverseFund(h) && bars.lastOrNull()?.date == day) StockEngine.facts(bars) else null
        if (f != null) { factsCache[ticker] = f; namesCache[ticker] = h.name } else unusable.add(ticker)
        return true
    }

    private fun buildPlan(base: LocalDate, now: Long) {
        val b = UsSession.toInt(base)
        busyText = "Завантажую список контрактів MEXC"
        errorText = ""
        out.changed()
        val list = contractList(now)
        if (list.isEmpty()) return fail("MEXC не віддала список контрактів. Спробую ще раз за хвилину.", now, 60_000L)
        val ticks = data.ticks()
        if (ticks.isEmpty()) return fail("MEXC не віддала ціни. Спробую ще раз за хвилину.", now, 60_000L)
        val spyHistory = data.daily("SPY") ?: return fail("Yahoo Finance не відповідає: немає денних цін акцій. Спробую за 5 хвилин.", now, 300_000L)
        val spyBars = spyHistory.bars.filter { it.date <= b }
        val day = spyBars.lastOrNull()?.date ?: 0
        // An unplanned day off of the exchange: there will be no candle for it, so yesterday's candles stay the last ones
        if (day < b && (spyHistory.waitsFor(b) || now - UsSession.closeMs(base) < 3L * 3_600_000L)) return fail("Чекаю денну свічку за ${UsSession.fromInt(b)}", now, 180_000L)
        val spy = StockEngine.facts(spyBars) ?: return fail("Yahoo Finance віддала замало історії SPY", now, 300_000L)
        val market = StockEngine.market(spy)

        if (cacheBase != b) { factsCache.clear(); barsCache.clear(); namesCache.clear(); unusable.clear(); cacheBase = b }
        val openTickers = trades.filter { it.isOpen }.mapTo(HashSet()) { it.ticker }
        val todo = list.filter { (ticks[it.symbol]?.turnover24h ?: 0.0) >= MIN_CONTRACT_TURNOVER || it.ticker in openTickers }.distinctBy { it.ticker }
        data.prepare()
        val done = AtomicInteger(0)
        val failed = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(4)
        try {
            for (c in todo) pool.execute {
                if (!loadHistory(c.ticker, day, c.ticker in openTickers)) failed.incrementAndGet()
                val n = done.incrementAndGet()
                if (n % 20 == 0) { busyText = "Завантажую денні ціни акцій: $n з ${todo.size}"; out.changed() }
            }
            pool.shutdown()
            if (!pool.awaitTermination(12, TimeUnit.MINUTES)) return fail("Yahoo Finance відповідає надто повільно. Спробую за 5 хвилин.", now, 300_000L)
        } finally {
            pool.shutdownNow()
        }
        if (failed.get() * 100 > todo.size * 15) {
            return fail("Yahoo Finance віддала лише ${todo.size - failed.get()} з ${todo.size} акцій. Довантажу за 3 хвилини.", now, 180_000L)
        }

        busyText = "Рахую рівні"
        val next = UsSession.toInt(UsSession.nextDay(base))
        val closeMs = UsSession.closeMs(UsSession.fromInt(day))
        val levels = ArrayList<StockLevel>()
        val all = intArrayOf(1, -1).associateWith { side ->
            todo.mapNotNull { c -> factsCache[c.ticker]?.let { Pair(c, it) } }
                .filter { StockEngine.isCandidate(side, it.second, market) }
                .sortedByDescending { StockEngine.score(side, it.second) }
        }
        busyText = "Перевіряю дати квартальних звітів"
        val asked = (all.values.flatMap { g -> g.take(StockEngine.ARMED + 5).map { it.first.ticker } } + openTickers).distinct()
        val reports = if (asked.isEmpty()) emptyMap() else data.reports(asked)
        val session = UsSession.fromInt(next)
        for (side in intArrayOf(1, -1)) {
            val good = all.getValue(side)
            var n = 0
            for ((c, f) in good) {
                if (n >= StockEngine.ARMED) break
                val px = closeOnMexc(c.symbol, closeMs) ?: continue
                val ratio = px / f.close
                // Another price means a split, a wrong ticker or a dead contract
                if (abs(ratio - 1.0) > MAX_BASIS) continue
                val atr = f.atr * ratio
                // The button "Оновити рівні" in the middle of a session: a level that has already given a signal stays used
                val used = trades.any { it.ticker == c.ticker && it.day == next }
                levels.add(
                    StockLevel(
                        symbol = c.symbol, ticker = c.ticker, name = namesCache[c.ticker].orEmpty(), side = side, close = px,
                        level = StockEngine.level(side, px, atr), atr = atr, ratio = ratio, rsi2 = f.rsi2, distance = f.distance,
                        score = StockEngine.score(side, f), scale = c.priceScale,
                        state = if (used) StockLevel.DONE else StockLevel.WAIT
                    ).withReport(session, reports?.get(c.ticker))
                )
                n++
            }
        }
        // The evening prices of the open trades for the next session
        for (t in trades.filter { it.isOpen }) factsCache[t.ticker]?.let { setExitLevel(t, it, next) }
        if (reports != null) noteReports(reports) else nextReportsTryMs = clock() + RETRY_MS
        // A stock with an open trade is not a new chance, so it is not counted
        fun count(side: Int): Int = all.getValue(side).count { it.first.ticker !in openTickers }
        synchronized(lock) {
            plan = StockPlan(
                b, next, clock(), market.spy, market.spySma200, market.spyRsi2, factsCache.size, levels,
                longs = count(1), shorts = count(-1), reportsKnown = reports != null
            )
            retryAt.clear()
            notSplit.clear()
            save()
        }
        factsCache.clear(); barsCache.clear(); namesCache.clear(); unusable.clear(); cacheBase = 0
        errorText = ""
        out.changed()
    }

    private fun setExitLevel(t: StockTrade, f: StockFacts, next: Int) {
        val ratio = (closeOnMexc(t.symbol, UsSession.closeMs(UsSession.fromInt(f.date))) ?: return) / f.close
        if (abs(ratio - 1.0) > MAX_BASIS) return
        change(t.id) { it.copy(ratio = ratio, exitLevel = StockEngine.exitLevel(it.side, f) * ratio, exitDay = next) }
    }

    /** The candles of a stock with an open trade did not come together with the others: without them there is no evening signal. */
    private fun refreshExitLevels(now: Long) {
        val next = plan.forDate
        if (plan.base == 0 || now < nextExitTryMs) return
        val late = trades.filter { it.isOpen && it.day < next && it.exitDay != next }
        if (late.isEmpty()) return
        nextExitTryMs = now + RETRY_MS
        for (t in late) {
            val h = data.daily(t.ticker) ?: continue
            if (!h.waitsFor(plan.base)) StockEngine.facts(h.bars.filter { it.date <= plan.base })?.let { setExitLevel(t, it, next) }
        }
        out.changed()
    }

    private fun StockLevel.withReport(session: LocalDate, r: StockReport?): StockLevel {
        val blocked = state == StockLevel.WAIT && StockEngine.reportBlocks(session, r)
        return copy(
            report = r?.text().orEmpty(), state = if (blocked) StockLevel.REPORT else state,
            note = if (blocked) "звіт ${r?.text()}: пропускаємо" else note
        )
    }

    private fun noteReports(reports: Map<String, StockReport>) {
        for (t in trades.filter { it.isOpen }) {
            val r = reports[t.ticker]
            change(t.id) { it.copy(report = r?.text().orEmpty(), reportSessions = r?.sessions().orEmpty().map(UsSession::toInt)) }
        }
    }

    /** Yahoo did not give the dates of the reports together with the levels, or the levels were made by v28.18: they are asked for again. */
    private fun refreshReports(now: Long) {
        if (plan.reportsKnown || plan.base == 0 || now < nextReportsTryMs) return
        nextReportsTryMs = now + RETRY_MS
        val asked = (plan.levels.map { it.ticker } + trades.filter { it.isOpen }.map { it.ticker }).distinct()
        val reports = (if (asked.isEmpty()) emptyMap() else data.reports(asked)) ?: return
        val session = UsSession.fromInt(plan.forDate)
        noteReports(reports)
        synchronized(lock) {
            plan = plan.copy(levels = plan.levels.map { it.withReport(session, reports[it.ticker]) }, reportsKnown = true)
            save()
        }
        out.changed()
    }

    /** Price of the contract at the moment when the US session closed. */
    private fun closeOnMexc(symbol: String, closeMs: Long): Double? {
        val c = data.candles(symbol, 5, closeMs - 45L * 60_000L, closeMs) ?: return null
        return c.lastOrNull { it.time < closeMs }?.close?.takeIf { it > 0.0 }
    }

    private fun sayBeforeOpen(now: Long) {
        val next = UsSession.currentOrNext(now)
        val day = UsSession.toInt(next)
        val open = UsSession.openMs(next)
        if (now !in (open - 15L * 60_000L) until open || saidBeforeOpen == day || plan.forDate != day) return
        saidBeforeOpen = day
        save()
        val own = ownLive(now)
        val levels = if (settings.enabled) visibleLevels().filter { it.state == StockLevel.WAIT } else emptyList()
        if (own.isNotEmpty() || levels.isNotEmpty()) out.beforeOpen(plan.copy(levels = levels), own, open, UsSession.closeMs(next))
    }

    private fun visibleLevels(): List<StockLevel> = plan.levels.filter { it.side > 0 || settings.shorts }

    // ---------------------------------------------------------------- entries

    private fun lookForEntries(now: Long, session: LocalDate) {
        val day = UsSession.toInt(session)
        val open = UsSession.openMs(session)
        val close = UsSession.closeMs(session)
        if (plan.forDate != day || now < open + 5_000L || now > close - LAST_ENTRY_MS) return
        // Nothing was watched for a while: a level may have been touched meanwhile
        val afterGap = now - lastLookMs > 120_000L
        lastLookMs = now
        for (side in intArrayOf(1, -1)) {
            if (side < 0 && !settings.shorts) continue
            for (lv in plan.levels) {
                if (lv.side != side || lv.state != StockLevel.WAIT || now < (retryAt[lv.symbol] ?: 0L)) continue
                val q = live(lv.symbol, now) ?: continue
                val beyond = side * (q.price - lv.level) <= 0.0
                if (!beyond && !(afterGap && side * (q.price - lv.level) <= LATE_ATR * lv.atr)) continue
                if (trades.any { it.isOpen && it.ticker == lv.ticker }) { mark(lv, StockLevel.BUSY, "угода вже відкрита"); continue }
                if (trades.count { it.isOpen && it.side == side } >= StockEngine.SLOTS) { mark(lv, lv.state, "усі ${StockEngine.SLOTS} місць зайняті"); continue }
                if (trades.count { it.day == day && it.side == side } >= StockEngine.NEW_PER_DAY) { mark(lv, lv.state, "сьогодні вже ${StockEngine.NEW_PER_DAY} нові угоди"); continue }
                // Funding of 0.1 % every 8 hours would eat the whole expected profit
                if (side * q.funding > MAX_FUNDING) { mark(lv, lv.state, "фандинг ${pct2(q.funding)} проти нас"); continue }
                val bars = data.candles(lv.symbol, 5, open, now)
                val first = bars?.firstOrNull { it.time >= open }
                if (first == null) { retryAt[lv.symbol] = now + 15_000L; continue }
                if (StockEngine.isNewsGap(side, lv.level, first.open, lv.atr)) {
                    mark(lv, StockLevel.GAP, "відкрилась ${StockFmt.px(first.open, lv.scale)}, далеко за рівнем: новина")
                    continue
                }
                if (!beyond && bars.none { side * ((if (side > 0) it.low else it.high) - lv.level) <= 0.0 }) continue
                val book = data.book(lv.symbol)
                if (book == null) { retryAt[lv.symbol] = now + 15_000L; continue }
                val spread = (book.second - book.first) / ((book.second + book.first) / 2.0)
                if (spread > MAX_SPREAD) {
                    mark(lv, lv.state, "спред ${pct2(spread)}: чекаю вужчого")
                    retryAt[lv.symbol] = now + 30_000L
                    continue
                }
                val px = if (side > 0) book.second else book.first
                if (side * (px - lv.level) > LATE_ATR * lv.atr) { retryAt[lv.symbol] = now + 15_000L; continue }
                openSignal(lv, px, q, day, close, now)
            }
        }
    }

    private fun openSignal(lv: StockLevel, px: Double, q: StockTick, day: Int, closeMs: Long, now: Long) {
        val c = contractOf(lv.symbol, now)
        val stake = StockStake.of(deposit(), settings.sizePct, px, lv.atr, plan.market.weak, c, q.turnover24h, plan.dayShare(lv.side))
        val fresh = try { data.news(lv.ticker).filter { now - it.atMs < 3L * 86_400_000L }.take(3) } catch (_: Exception) { emptyList() }
        val t = StockTrade(
            id = "${lv.ticker}_${day}_${if (lv.side > 0) "L" else "S"}", symbol = lv.symbol, ticker = lv.ticker, name = lv.name, side = lv.side,
            day = day, openedAt = now, entry = px, atr = lv.atr, stop = StockEngine.stop(lv.side, px, lv.atr), take = StockEngine.take(lv.side, px, lv.atr),
            scale = lv.scale, sizeUsd = stake.sizeUsd, marginUsd = stake.marginUsd, leverage = stake.leverage, riskUsd = stake.riskUsd,
            sizePart = stake.part, contractSize = c?.contractSize ?: 0.0, fee = c?.takerFee ?: 0.0004, validTo = lv.level + lv.side * LATE_ATR * lv.atr, validUntil = closeMs - LAST_ENTRY_MS,
            tooSmall = stake.tooSmall, checkedAt = now, ratio = lv.ratio, report = lv.report, news = fresh
        )
        mark(lv, StockLevel.DONE, "")
        putTrade(t)
        out.signal(t)
        out.changed()
    }

    // ---------------------------------------------------------------- open trades

    private fun closeRule(id: String, x: StockExit): StockTrade? =
        change(id) { if (it.ruleOpen) it.copy(exit = x.price, exitAt = x.atMs, why = x.why) else null }

    private fun closeOwn(id: String, x: StockExit) {
        // Found out only in a later month, whose predecessor may have been settled already: the result goes to the present one, or it would be lost
        val now = clock()
        val at = if (monthKey(x.atMs) == monthKey(now)) x.atMs else now
        val done = change(id) { if (it.ownOpen) it.copy(ownExit = x.price, ownExitAt = at, ownWhy = x.why) else null } ?: return
        out.ownClosed(done)
    }

    private fun hit(side: Int, price: Double, stop: Double, take: Double, atr: Double, now: Long): StockExit? = when {
        // A jump over the stop: the order on the exchange is filled at the new price, not at the stop
        side * (price - stop) <= 0.0 -> StockExit(if (side * (stop - price) > 0.25 * atr) price else stop, now, StockEngine.WHY_STOP)
        side * (price - take) >= 0.0 -> StockExit(take, now, StockEngine.WHY_TAKE)
        else -> null
    }

    private fun followOpen(now: Long) {
        val looked = HashSet<String>()
        for (t in trades.filter { it.isOpen }) {
            if (now < (retryAt[t.id] ?: 0L)) continue
            var cur = t
            if (now - t.checkedAt > CATCH_UP_MS) cur = catchUp(t, now) ?: continue
            if (!cur.isOpen) continue
            val q = live(cur.symbol, now) ?: continue
            if (wasSplit(cur, q.price, now) ?: continue) { closeAfterSplit(cur, now); continue }
            if (cur.ruleOpen) hit(cur.side, q.price, cur.stop, cur.take, cur.atr, now)?.let { closeRule(cur.id, it) }
            if (cur.ownOpen) {
                val x = hit(cur.side, q.price, cur.ownStop, cur.ownTake, cur.atr, now)
                if (x != null) closeOwn(cur.id, x)
                else if (!cur.stopWarned && cur.side * (q.price - cur.ownStop) <= NEAR_STOP_ATR * cur.atr) {
                    change(cur.id) { it.copy(stopWarned = true) }?.let { out.nearStop(StockLive(it, q.price, guide(it, q.price, now))) }
                }
            }
            looked.add(cur.id)
        }
        if (looked.isEmpty()) return
        synchronized(lock) {
            trades = trades.map { if (it.id in looked) it.copy(checkedAt = now) else it }
            // The rest of the changes is saved at once, the time of the last look once a minute
            if (now - savedAtMs > 60_000L) save()
        }
    }

    /**
     * A price more than 30 % away from the entry is a collapse of the stock or its split. After a split Yahoo divides the old prices as
     * well, so the candle of the entry day no longer matches the entry. null = cannot be told yet, the trade waits.
     */
    private fun wasSplit(t: StockTrade, price: Double, now: Long): Boolean? {
        if (abs(price / t.entry - 1.0) <= 0.3) return false
        val session = UsSession.openNow(now)
        if (session != null && notSplit[t.id] == UsSession.toInt(session)) return false
        // The history is recalculated before the open, so outside the session it may still be the old one
        val day = if (session == null) null else data.daily(t.ticker)?.bars?.firstOrNull { it.date == t.day }
        if (session == null || day == null) {
            retryAt[t.id] = now + 120_000L
            // v28.20: v28.19 kept silent until the open
            val ahead = UsSession.toInt(UsSession.currentOrNext(now))
            if (t.ownOpen && t.jumpSaid != ahead) change(t.id) { it.copy(jumpSaid = ahead) }?.let { out.bigMove(it, price) }
            return null
        }
        val split = (day.high + day.low) / 2.0 * t.ratio / t.entry !in 0.7..1.45
        if (!split) notSplit[t.id] = UsSession.toInt(session)
        return split
    }

    private fun closeAfterSplit(t: StockTrade, now: Long) {
        closeRule(t.id, StockExit(t.entry, now, StockEngine.WHY_SPLIT))
        if (t.ownOpen) closeOwn(t.id, StockExit(t.ownEntry, now, StockEngine.WHY_SPLIT))
    }

    /** The phone was off or without a network: the missed time is replayed from the candles of the contract. */
    private fun catchUp(t: StockTrade, now: Long): StockTrade? {
        val long = now - t.checkedAt > 5L * 86_400_000L
        val minutes = if (long) 30 else 5
        val step = minutes * 60_000L
        val from = maxOf(t.checkedAt, now - 40L * 86_400_000L)
        val candles = data.candles(t.symbol, minutes, from / step * step, now) ?: return null
        candles.lastOrNull()?.let { if (wasSplit(t, it.close, now) ?: return null) { closeAfterSplit(t, now); return null } }
        val entryDay = UsSession.fromInt(t.day)
        val missedClose = generateSequence(UsSession.nextDay(entryDay)) { UsSession.nextDay(it) }
            .takeWhile { UsSession.closeMs(it) <= now }.any { UsSession.closeMs(it) > from }
        val levels = if (missedClose) data.daily(t.ticker)?.let { StockEngine.exitLevels(t.side, it.bars, t.ratio) } ?: return null else emptyMap()
        if (t.ruleOpen) StockEngine.replay(t.side, t.stop, t.take, entryDay, from, candles, step, levels)?.let { closeRule(t.id, it) }
        if (t.ownOpen) {
            // The evening rule only advises, so for the user's own position only the orders on the exchange count
            StockEngine.replay(t.side, t.ownStop, t.ownTake, entryDay, maxOf(from, t.ownEntryAt), candles, step, emptyMap(), evenings = false)
                ?.let { closeOwn(t.id, it) }
        }
        return change(t.id) { it.copy(checkedAt = now) }
    }

    /** 15 minutes before the close: which trades end tonight. Asked again 5 minutes before the close. */
    private fun eveningCheck(now: Long, session: LocalDate) {
        val close = UsSession.closeMs(session)
        if (now < close - EVENING_MS) return
        val day = UsSession.toInt(session)
        val second = now >= close - EVENING_LAST_MS
        val stamp = "$day-${if (second) 2 else 1}"
        if (eveningMark == stamp || (eveningMark == "$day-2")) return
        val firstLook = eveningMark != "$day-1"
        eveningMark = stamp
        save()
        for (t in trades.filter { it.isOpen && it.day < day }) {
            val q = live(t.symbol, now) ?: continue
            val timeUp = UsSession.sessionsBetween(UsSession.fromInt(t.day), session) >= StockEngine.MAX_SESSIONS
            val ends = t.exitDay == day && StockEngine.endsTonight(t.side, q.price, t.exitLevel)
            if (!ends && !timeUp) {
                if (firstLook && t.ownOpen) {
                    if (UsSession.toInt(UsSession.nextDay(session)) in t.reportSessions) out.reportAhead(t)
                    else out.holdTonight(StockLive(t, q.price, guide(t, q.price, now)), known = t.exitDay == day)
                }
                continue
            }
            if (t.ruleOpen) closeRule(t.id, StockExit(q.price, now, if (ends) StockEngine.WHY_EVENING else StockEngine.WHY_TIME))
            if (t.ownOpen) {
                change(t.id) { it.copy(closeAsked = day) }
                out.closeTonight(t, q.price, close, reminder = t.closeAsked == day)
            }
        }
        out.changed()
    }

    // ---------------------------------------------------------------- v28.20: an open position in words

    /** Last known price of a contract, 0 when there is none. */
    fun priceOf(symbol: String): Double = quote(symbol)?.price ?: restTicks[symbol]?.price ?: 0.0

    /** The loop has been stopped: the lines in the shade would show old prices. */
    fun stopped() = out.live(emptyList())

    private fun ownLive(now: Long): List<StockLive> =
        trades.filter { it.ownOpen }.map { t -> priceOf(t.symbol).let { p -> StockLive(t, p, guide(t, p, now)) } }

    fun guide(t: StockTrade, price: Double, now: Long = clock()): StockGuide {
        val px = if (price > 0.0) price else t.ownEntry
        val session = UsSession.currentOrNext(now)
        val day = UsSession.toInt(session)
        val entryDay = UsSession.fromInt(t.day)
        val held = UsSession.sessionsBetween(entryDay, session)
        val asked = t.closeAsked > 0 && t.closeAsked >= t.exitDay
        val pct = { v: Double -> String.format(java.util.Locale.US, "%.1f%%", abs(v / px - 1.0) * 100.0) }
        // More than 30 % away while the exchange is closed, or the seconds before the end of the trade is recorded
        val beyond = t.side * (px - t.ownStop) < 0.0 || t.side * (t.ownTake - px) < 0.0
        val way = if (beyond) "Ціна вже за ${if (t.side * (px - t.ownStop) < 0.0) "SL" else "TP"}: ордер на біржі мав спрацювати, або акцію поділили (спліт). Відкрий MEXC і подивись" else "До тейка ${pct(t.ownTake)} (${signedUsd(t.ownUsd(t.ownTake))}), до стопа ${pct(t.ownStop)} (${signedUsd(t.ownUsd(t.ownStop))})"
        fun at(d: LocalDate, word: String): String {
            val ms = UsSession.closeMs(d) - EVENING_MS
            return (if (StockTexts.date(ms) == StockTexts.date(now)) word else StockTexts.date(ms)) + " о ${StockTexts.time(ms)}"
        }
        val first = UsSession.nextDay(entryDay)
        val lv = StockFmt.px(t.exitLevel, t.scale)
        val hm = StockTexts.time(UsSession.closeMs(session) - EVENING_MS)
        val (evening, short) = when {
            asked -> Pair("", "")
            held == 0 -> Pair("Перша вечірня перевірка ${at(first, "сьогодні")}. До того працюють SL і TP", "перша перевірка ${at(first, "сьогодні")}")
            held >= StockEngine.MAX_SESSIONS -> Pair("${at(session, "Сьогодні")}: закрити, це остання сесія", "$hm: закрити, остання сесія")
            t.exitDay == day && t.exitLevel > 0.0 -> Pair(
                "${at(session, "Сьогодні")}: закрити, якщо ціна ${if (t.side > 0) "вища" else "нижча"} за $lv. Зараз ${if (StockEngine.endsTonight(t.side, px, t.exitLevel)) "так" else "ні"}",
                "$hm: закрити, якщо ${if (t.side > 0) "вище" else "нижче"} $lv"
            )
            else -> Pair("Вечірній рівень ще рахується", "рівень ще рахується")
        }
        val code = when {
            asked -> StockGuide.CLOSE
            beyond -> StockGuide.CHECK
            t.side * (px - t.ownStop) <= NEAR_STOP_ATR * t.atr -> StockGuide.NEAR_STOP
            t.side * (t.ownTake - px) <= NEAR_TAKE_ATR * t.atr -> StockGuide.NEAR_TAKE
            else -> StockGuide.HOLD
        }
        val title = when (code) {
            StockGuide.CLOSE -> "🔔 ЗАКРИЙ ПОЗИЦІЮ"
            StockGuide.CHECK -> "🚨 ПЕРЕВІР ПОЗИЦІЮ"
            StockGuide.NEAR_STOP -> "⚠️ БЛИЗЬКО ДО СТОПА"
            StockGuide.NEAR_TAKE -> "🎯 БЛИЗЬКО ДО ТЕЙКА"
            else -> "✅ ТРИМАТИ"
        }
        val span = t.ownTake - t.ownStop
        fun place(p: Double) = if (span != 0.0) ((p - t.ownStop) / span).coerceIn(0.0, 1.0) else 0.0
        return StockGuide(code, title, way, evening, short, held, place(px), place(t.ownEntry))
    }

    /** What the floating widget shows: the user's open positions, then the signals that can still be entered. */
    fun overlayTrades(now: Long = clock()): List<StockTrade> {
        val list = trades
        return list.filter { it.ownOpen }.sortedByDescending { it.ownEntryAt } + list.filter { it.ruleOpen && !it.own && now < it.validUntil }.sortedByDescending { it.openedAt }
    }

    /** The levels that are waited for, in one phrase for the empty widget. */
    fun waitText(): String {
        val wait = visibleLevels().filter { it.state == StockLevel.WAIT }
        if (!settings.enabled || wait.isEmpty()) return ""
        val near = wait.mapNotNull { l -> priceOf(l.symbol).takeIf { it > 0.0 }?.let { Pair(l, l.side * (it / l.level - 1.0) * 100.0) } }.minByOrNull { it.second }
        return "📈 Акції: чекаю рівнів ${wait.size}" + (near?.let { ", найближче ${it.first.ticker} ${StockFmt.px(it.first.level, it.first.scale)} (ще ${String.format(java.util.Locale.US, "%.1f", maxOf(0.0, it.second))}%)" } ?: "")
    }

    /** A stock contract on the chart tab. */
    class StockChart(val symbol: String, val ticker: String, val scale: Int)

    /** The stock contract behind a symbol of the chart ("NVIDIAUSDT"), null when it is a coin. */
    fun chartOf(symbol: String): StockChart? {
        fun same(x: String) = x.replace("_", "").equals(symbol.replace("_", ""), ignoreCase = true)
        trades.lastOrNull { same(it.symbol) }?.let { return StockChart(it.symbol, it.ticker, it.scale) }
        plan.levels.firstOrNull { same(it.symbol) }?.let { return StockChart(it.symbol, it.ticker, it.scale) }
        return contracts.firstOrNull { same(it.symbol) }?.let { StockChart(it.symbol, it.ticker, it.priceScale) }
    }

    fun chartCandles(contract: String, minutes: Int): List<Candle> {
        val now = clock()
        return data.candles(contract, minutes, now - minutes * 60_000L * CHART_BARS, now).orEmpty().takeLast(CHART_BARS)
    }

    /** The ticker of a contract asked for at once, also when the stream is on: the chart shows the change in 24 hours as well. */
    fun freshTick(contract: String): StockTick? = data.tick(contract)

    // ---------------------------------------------------------------- the screen

    private fun signedUsd(v: Double): String = (if (v < 0.0) "-" else "+") + PriceFmt.usd(abs(v))
    private fun pct2(v: Double): String = String.format(java.util.Locale.US, "%.2f%%", v * 100.0)

    fun statsJson(): JSONObject {
        val list = trades
        val rule = list.filter { !it.ruleOpen }
        val own = list.filter { it.own && !it.ownOpen }
        return JSONObject().apply {
            put("ruleCount", rule.size)
            put("ruleWins", rule.count { it.rulePct() > 0.0 })
            put("ruleAvgPct", if (rule.isEmpty()) 0.0 else rule.sumOf { it.rulePct() } / rule.size)
            put("ruleDepositPct", rule.sumOf { it.rulePct() * it.sizePart })
            put("ownCount", own.size)
            put("ownWins", own.count { it.ownPct() > 0.0 })
            put("ownUsd", own.sumOf { it.ownUsd() })
            val both = own.mapNotNull { it.gapPct }
            put("gapCount", both.size)
            put("gapAvgPct", if (both.isEmpty()) 0.0 else both.average())
        }
    }

    fun toJson(): JSONObject {
        val now = clock()
        val s = settings
        val p = plan
        val session = UsSession.currentOrNext(now)
        val isOpen = UsSession.openNow(now) != null
        // The first session that has not begun yet: a report before it is traded with a jump
        val ahead = UsSession.toInt(if (isOpen) UsSession.nextDay(session) else session)
        val list = trades
        val shown = list.filter { it.isOpen } + list.filter { !it.isOpen }.takeLast(25)
        return JSONObject().apply {
            put("settings", s.toJson())
            put("deposit", deposit())
            put("ownDeposit", s.depositUsdt > 0.0)
            put("pot", pot.toJson().apply {
                val m = monthResult(monthKey(now), s.depositUsdt > 0.0)
                put("monthUsd", m.usd); put("monthTrades", m.trades); put("yearlyPct", yearlyReturn() * 100.0)
            })
            put("busy", busyText)
            put("error", errorText)
            put("now", now)
            put("sessionOpen", isOpen)
            put("openMs", UsSession.openMs(session))
            put("closeMs", UsSession.closeMs(session))
            put("shortDay", UsSession.isShortDay(session))
            put("plan", p.toJson().apply {
                val today = p.forDate == UsSession.toInt(session)
                put("current", today)
                put("levels", JSONArray().also { a ->
                    for (lv in p.levels) {
                        if (lv.side < 0 && !s.shorts) continue
                        val stake = StockStake.of(deposit(), s.sizePct, lv.level, lv.atr, p.market.weak, contracts.firstOrNull { it.symbol == lv.symbol }, 0.0, p.dayShare(lv.side))
                        a.put(lv.toJson().apply {
                            put("price", priceOf(lv.symbol)); put("marginUsd", stake.marginUsd); put("sizeUsd", stake.sizeUsd); put("leverage", stake.leverage)
                            put("stop", StockEngine.stop(lv.side, lv.level, lv.atr)); put("take", StockEngine.take(lv.side, lv.level, lv.atr)); put("riskUsd", stake.riskUsd)
                        })
                    }
                })
            })
            put("trades", JSONArray().also { a ->
                for (t in shown) {
                    val px = priceOf(t.symbol)
                    a.put(t.toJson().apply {
                        put("price", px)
                        put("reportNear", ahead in t.reportSessions)
                        put("rulePct", if (t.ruleOpen) (if (px > 0.0) t.rulePct(px) else 0.0) else t.rulePct())
                        put("ownPct", if (!t.own) 0.0 else if (t.ownOpen) (if (px > 0.0) t.ownPct(px) else 0.0) else t.ownPct())
                        put("ownUsd", if (!t.own) 0.0 else if (t.ownOpen) (if (px > 0.0) t.ownUsd(px) else 0.0) else t.ownUsd())
                        val inTime = now < t.validUntil && t.ruleOpen && !t.own
                        put("canEnter", inTime && (px <= 0.0 || t.side * (px - t.validTo) <= 0.0))
                        put("lateEntry", inTime && px > 0.0 && t.side * (px - t.validTo) > 0.0)
                        put("shares", t.shares); put("lots", t.lots); put("entryGapPct", t.entryGapPct)
                        val base = if (t.own) t.ownEntry else t.entry
                        val upkeep = contracts.firstOrNull { it.symbol == t.symbol }?.maintenanceRate ?: 0.02
                        put("liq", if (t.leverage > 1) base * (1.0 - t.side * (1.0 / t.leverage - upkeep)) else 0.0)
                        t.gapPct?.let { put("gapPct", it) }
                        if (t.ownOpen) put("guide", guide(t, px, now).toJson())
                    })
                }
            })
            put("slotsLong", list.count { it.isOpen && it.side > 0 })
            put("slotsShort", list.count { it.isOpen && it.side < 0 })
            put("stats", statsJson())
        }
    }

    companion object {
        /** Yahoo publishes the final daily candle a few minutes after the close. */
        const val PLAN_DELAY_MS = 12L * 60_000L
        const val EVENING_MS = 15L * 60_000L
        const val EVENING_LAST_MS = 5L * 60_000L
        const val LAST_ENTRY_MS = 15L * 60_000L
        const val CATCH_UP_MS = 180_000L
        const val RETRY_MS = 10L * 60_000L
        const val CHART_BARS = 210
        const val NEAR_STOP_ATR = 0.5
        const val NEAR_TAKE_ATR = 0.1
        /** An entry up to this far past the level gave almost the same result in the tests. */
        const val LATE_ATR = 0.25
        const val MAX_SPREAD = 0.003
        const val MAX_FUNDING = 0.001
        const val MAX_BASIS = 0.02
        /** Half of the contracts have about $100k a day (only the market maker trades there), so the limit stands well below that. */
        const val MIN_CONTRACT_TURNOVER = 50_000.0
        const val MAX_TRADES = 600
    }
}
