package com.mexcai.trader

import java.io.File
import java.time.LocalDate
import java.util.TreeMap

/**
 * An artificial market for the "Акції" tab. Prices of the contracts are a script of points in time; daily candles are given
 * separately. It is the source of data and the receiver of the messages at once.
 */
class StockWorld(start: Long, private val outside: (() -> Long)? = null) : StockData, StockOut {
    private var inner = start
    var now: Long
        get() = outside?.invoke() ?: inner
        set(v) { inner = v }
    val path = HashMap<String, TreeMap<Long, Double>>()
    val daily = HashMap<String, MutableList<DayBar>>()
    val meta = HashMap<String, Pair<String, String>>()
    val spread = HashMap<String, Double>()
    val funding = HashMap<String, Double>()
    var turnover = 5_000_000.0
    /** Stocks whose last candle has not come yet, though they were traded. */
    val late = HashSet<String>()
    var yahooWorks = true
    var streamWorks = true
    var mexcWorks = true
    var yearly = 0.7
    @Volatile var requests = 0
    val log = ArrayList<String>()
    val signals = ArrayList<StockTrade>()
    var reports: HashMap<String, StockReport>? = HashMap()
    val headlines = HashMap<String, List<StockNews>>()
    /** The last message before the open and the positions that stay in the shade. */
    var morning = ""
    var shade: List<StockLive> = emptyList()

    fun add(ticker: String, bars: List<DayBar>, type: String = "EQUITY", name: String = "$ticker Inc.") {
        daily[ticker] = bars.toMutableList(); meta[ticker] = Pair(type, name)
        if (ticker != "SPY") path["${ticker}_USDT"] = TreeMap(mapOf(0L to bars.last().close))
    }
    fun set(ticker: String, atMs: Long, price: Double) { path["${ticker}_USDT"]!![atMs] = price }
    fun priceAt(symbol: String, t: Long): Double = path[symbol]!!.floorEntry(t)!!.value
    fun tickNow(symbol: String): StockTick? = if (path.containsKey(symbol)) StockTick(priceAt(symbol, now), 0.0, 0.0, turnover, funding[symbol] ?: 0.0, now) else null

    override fun contracts(): List<StockContract> { requests++; return if (!mexcWorks) emptyList() else path.keys.sorted().map { StockContract(it, it.removeSuffix("_USDT"), 0.01, 1.0, 50, 0.0002, 0.01, 2) } }
    override fun daily(ticker: String): StockHistory? { requests++; return if (!yahooWorks) null else daily[ticker]?.let { StockHistory(if (ticker in late) it.dropLast(1) else it.toList(), "USD", meta[ticker]!!.first, meta[ticker]!!.second, it.last().date) } }
    override fun ticks(): Map<String, StockTick> { requests++; return if (!mexcWorks) emptyMap() else path.keys.associateWith { tickNow(it)!! } }
    override fun tick(symbol: String): StockTick? { requests++; return if (mexcWorks) tickNow(symbol) else null }
    override fun candles(symbol: String, minutes: Int, fromMs: Long, toMs: Long): List<Candle>? {
        requests++
        if (!mexcWorks) return null
        val step = minutes * 60_000L; val p = path[symbol] ?: return null; val out = ArrayList<Candle>(); val at = now
        var t = fromMs / step * step; if (t < fromMs) t += step
        while (t <= toMs && t <= at) {
            val end = minOf(t + step - 1, at); val open = p.floorEntry(t)!!.value; val inside = p.subMap(t, true, end, true).values
            out.add(Candle(t, open, (inside + open).max(), (inside + open).min(), p.floorEntry(end)!!.value, 1.0)); t += step
        }
        return out
    }
    override fun book(symbol: String): Pair<Double, Double>? { requests++; if (!mexcWorks) return null; val m = priceAt(symbol, now); val s = spread[symbol] ?: 0.0005; return Pair(m * (1 - s / 2), m * (1 + s / 2)) }

    override fun reports(tickers: List<String>): Map<String, StockReport>? { requests++; return reports?.filterKeys { it in tickers } }
    override fun news(ticker: String): List<StockNews> = headlines[ticker].orEmpty()

    override fun reportAhead(t: StockTrade) { log.add("report ${t.ticker}") }
    override fun moneyMoved(text: String) { log.add("money $text") }
    override fun signal(t: StockTrade) { signals.add(t); log.add("signal ${t.ticker} ${StockTexts.dir(t.side)}") }
    override fun closeTonight(t: StockTrade, price: Double, closeMs: Long, reminder: Boolean) { log.add("close ${t.ticker}${if (reminder) " again" else ""}") }
    override fun ownClosed(t: StockTrade) { log.add("own ${t.ticker} ${t.ownWhy}") }
    override fun beforeOpen(plan: StockPlan, own: List<StockLive>, openMs: Long, closeMs: Long) { log.add("open in 15 min, levels ${plan.levels.size}" + if (own.isEmpty()) "" else ", own ${own.size}"); morning = StockTexts.openText(plan, own, closeMs) }
    override fun entered(t: StockTrade) { log.add("entered ${t.ticker}") }
    override fun holdTonight(x: StockLive, known: Boolean) { log.add((if (known) "hold" else "no level") + " ${x.trade.ticker} ${StockFmt.px(x.price, 2)}") }
    override fun nearStop(x: StockLive) { log.add("near stop ${x.trade.ticker}") }
    override fun bigMove(t: StockTrade, price: Double) { log.add("big move ${t.ticker} ${StockTexts.away(t, price, t.ownEntry)}") }
    override fun live(list: List<StockLive>) { shade = list }
    override fun changed() = Unit

    fun desk(file: File? = null, deposit: Double = 1_000.0, messages: StockOut = this) =
        StockDesk(file, this, messages, { deposit }, { yearly }, { s -> if (streamWorks) tickNow(s) else null }, { now })

    /** Runs the loop every [every] ms until [until]. */
    fun run(d: StockDesk, until: Long, every: Long = 30_000L) { while (now < until) { now += every; d.step() } }
}

/** Ready-made stocks: a strong one that fell for two days, a weak one that rose for two days, a calm one, and SPY. */
abstract class StockWorldCases {
    protected val base: LocalDate = LocalDate.of(2026, 12, 15)            // Tuesday
    protected val next: LocalDate = LocalDate.of(2026, 12, 16)

    /** [n] sessions that end on [last]. [f] gives the close of session k. */
    protected fun bars(last: LocalDate, n: Int, range: Double, volume: Double, f: (Int) -> Double): List<DayBar> {
        val days = ArrayList<LocalDate>(); var d = last; repeat(n) { days.add(d); d = UsSession.prevDay(d) }; days.reverse()
        return days.mapIndexed { k, day -> val c = f(k); DayBar(UsSession.toInt(day), c * 0.999, c * (1 + range / 2), c * (1 - range / 2), c, volume) }
    }

    protected fun strongDip(depth: Double = 0.03) = bars(base, 251, 0.03, 2_000_000.0) { k -> val top = 60.0 + 40.0 * minOf(k, 248) / 248.0; val w = if (k % 2 == 0) 1.004 else 1.0; when (k) { 249 -> 100.0 * (1 - depth); 250 -> 100.0 * (1 - 2 * depth); else -> top * w } }
    protected fun weakRally() = bars(base, 251, 0.03, 2_000_000.0) { k -> val v = 100.0 - 40.0 * minOf(k, 248) / 248.0; val w = if (k % 2 == 0) 1.004 else 1.0; when (k) { 249 -> 60.0 * 1.03; 250 -> 60.0 * 1.06; else -> v * w } }
    protected fun calm() = bars(base, 251, 0.01, 2_000_000.0) { k -> 80.0 + 20.0 * k / 250.0 }
    protected fun spyUp() = bars(base, 251, 0.01, 5e7) { k -> 600.0 + 100.0 * k / 250.0 }
    protected fun spyDown(lastDays: Double) = bars(base, 251, 0.01, 5e7) { k -> val v = 700.0 - 100.0 * k / 250.0; if (k >= 249) v * (1 + lastDays * (k - 248)) else v }

    protected fun world(spy: List<DayBar> = spyUp(), stocks: Int = 1, clock: (() -> Long)? = null): StockWorld {
        val w = StockWorld(UsSession.closeMs(base) + 60_000L, clock); w.add("SPY", spy)
        repeat(stocks) { w.add("AA${'A' + it}", strongDip(0.03 + it * 0.0005)) }
        w.add("CALM", calm())
        return w
    }
}
