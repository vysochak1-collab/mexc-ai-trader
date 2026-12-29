package com.mexcai.trader

import java.time.LocalDate
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/** One day of the US session, prices adjusted for splits. [date] is yyyymmdd. */
class DayBar(val date: Int, val open: Double, val high: Double, val low: Double, val close: Double, val volume: Double)

/** What the rules need to know about a stock (or SPY) after the close of [date]. */
class StockFacts(
    val date: Int,
    val close: Double,
    val high: Double,
    val low: Double,
    val sma200: Double,
    val atr: Double,
    val rsi2: Double,
    val turnover20: Double,
    /** Mean of the last four closes. The next close above it is a close above the 5-day average. */
    val mean4: Double,
    /** The highest and the lowest close of the five days before [date]. */
    val top5: Double,
    val bottom5: Double
) {
    val atrPct: Double get() = atr / close
    val distance: Double get() = close / sma200 - 1.0
}

/** The whole market by SPY (S&P 500): below its 200-day average longs take half the size and shorts are allowed. */
class StockMarket(val spy: Double, val spySma200: Double, val spyRsi2: Double) {
    val weak: Boolean get() = !(spy > spySma200)
    val shortsAllowed: Boolean get() = weak && spyRsi2 >= StockEngine.SPY_RSI_FOR_SHORT
    val distance: Double get() = if (spySma200 > 0.0) spy / spySma200 - 1.0 else 0.0
}

/** How a trade was closed by the rules. */
class StockExit(val price: Double, val atMs: Long, val why: String)

/**
 * v28.18: the rules of the "Акції" tab, separate from the crypto strategies. They were chosen and tested on daily candles of
 * US stocks for 2005–2026 and checked on hourly candles and on the candles of the MEXC contracts (backtest/stocks.c, звіти v28.18 і v28.19).
 *
 * LONG "відкуп просідання": a strong, lively stock (close at least 5 % above its 200-day average, ATR14 at least 2.5 % of the
 * price) fell hard for two days (RSI2 at most 15). On the next day it is bought 1 ATR below that close.
 * SHORT "продаж відскоку": the mirror image, only while SPY is below its 200-day average and SPY itself has just risen.
 * Exit: take 0.75 ATR, stop 4 ATR, or in the evening when the price is above the 5-day average or above yesterday's high.
 */
object StockEngine {
    const val TREND_DAYS = 200
    const val MIN_DISTANCE = 0.05
    const val MIN_ATR = 0.025
    const val RSI_LIMIT = 15.0
    const val LEVEL_ATR = 1.0
    const val GAP_ATR = 1.0
    const val TAKE_ATR = 0.75
    const val STOP_ATR = 4.0
    const val MAX_SESSIONS = 10
    const val ARMED = 20
    const val SLOTS = 8
    const val NEW_PER_DAY = 4
    const val WEAK_MARKET_SHARE = 0.5
    /** v28.19: many stocks on their levels at once are a fall of the whole market, and such falls bounce best. */
    const val MANY = 20
    const val FEW = 6
    const val MANY_SHARE = 4.0 / 3.0
    const val FEW_SHARE = 2.0 / 3.0
    /** The loss at the stop is at most this part of the position share: 3 % of the deposit for a position of 15 %. */
    const val STOP_LOSS_PART = 0.2
    const val MIN_PRICE = 5.0
    const val MIN_STOCK_TURNOVER = 20_000_000.0
    const val SPY_RSI_FOR_SHORT = 50.0

    /** null when the history is too short. Uses only [bars] up to and including the last one. */
    fun facts(bars: List<DayBar>): StockFacts? {
        val n = bars.size
        if (n < TREND_DAYS) return null
        var atr = 0.0
        var up = 0.0
        var dn = 0.0
        var prev = 0.0
        for (i in 0 until n) {
            val b = bars[i]
            var tr = b.high - b.low
            if (i > 0) tr = max(tr, max(abs(b.high - prev), abs(b.low - prev)))
            atr = if (i == 0) tr else atr + (tr - atr) / 14.0
            if (i > 0) {
                val d = b.close - prev
                val u = if (d > 0.0) d else 0.0
                val w = if (d < 0.0) -d else 0.0
                if (i == 1) { up = u; dn = w } else { up += (u - up) / 2.0; dn += (w - dn) / 2.0 }
            }
            prev = b.close
        }
        val last = bars[n - 1]
        var sma = 0.0
        for (i in n - TREND_DAYS until n) sma += bars[i].close
        var turn = 0.0
        for (i in n - 20 until n) turn += bars[i].close * bars[i].volume
        var top = last.close
        var bottom = last.close
        for (i in n - 6 until n - 1) { top = max(top, bars[i].close); bottom = min(bottom, bars[i].close) }
        return StockFacts(
            date = last.date, close = last.close, high = last.high, low = last.low,
            sma200 = sma / TREND_DAYS, atr = atr, rsi2 = 100.0 * up / (up + dn + 1e-12), turnover20 = turn / 20.0,
            mean4 = (bars[n - 1].close + bars[n - 2].close + bars[n - 3].close + bars[n - 4].close) / 4.0,
            top5 = top, bottom5 = bottom
        )
    }

    fun market(spy: StockFacts): StockMarket = StockMarket(spy.close, spy.sma200, spy.rsi2)

    /** [side] is +1 for a long and -1 for a short. */
    fun isCandidate(side: Int, f: StockFacts, m: StockMarket): Boolean {
        if (side < 0 && !m.shortsAllowed) return false
        if (f.close < MIN_PRICE || f.turnover20 < MIN_STOCK_TURNOVER || f.atrPct < MIN_ATR) return false
        if (side * f.distance < MIN_DISTANCE) return false
        return (if (side > 0) f.rsi2 else 100.0 - f.rsi2) <= RSI_LIMIT
    }

    /** Livelier stocks, a deeper move of the last days and a longer distance from the 200-day average go first. */
    fun score(side: Int, f: StockFacts): Double {
        val move = (if (side > 0) f.top5 - f.close else f.close - f.bottom5) / f.atr
        return min(f.atrPct / 0.04, 2.0) + min(move / 2.0, 2.0) + min(side * f.distance / 0.2, 3.0)
    }

    fun level(side: Int, close: Double, atr: Double): Double = close - side * LEVEL_ATR * atr
    fun stop(side: Int, entry: Double, atr: Double): Double = entry - side * STOP_ATR * atr
    fun take(side: Int, entry: Double, atr: Double): Double = entry + side * TAKE_ATR * atr

    /** The stock opened so far beyond the level that there must be news: such trades lost money in the tests. */
    fun isNewsGap(side: Int, level: Double, openPrice: Double, atr: Double): Boolean = side * (level - openPrice) > GAP_ATR * atr

    /** The price that ends the trade in the evening of the next session: above it for a long, below it for a short. */
    fun exitLevel(side: Int, f: StockFacts): Double = if (side > 0) min(f.mean4, f.high) else max(f.mean4, f.low)

    fun endsTonight(side: Int, price: Double, exitLevel: Double): Boolean = exitLevel > 0.0 && side * (price - exitLevel) > 0.0

    /** [candidates]: how many stocks passed the evening rules on this side. */
    fun dayShare(candidates: Int): Double = when {
        candidates >= MANY -> MANY_SHARE
        candidates <= FEW -> FEW_SHARE
        else -> 1.0
    }

    /** Position size as a part of the deposit. [sizePart] is 0.15 for the setting "15 %". */
    fun positionPart(sizePart: Double, atr: Double, entry: Double, weakMarket: Boolean, dayShare: Double = 1.0): Double {
        val stopPart = STOP_ATR * atr / entry
        return min(sizePart, sizePart * STOP_LOSS_PART / stopPart) * (if (weakMarket) WEAK_MARKET_SHARE else 1.0) * dayShare
    }

    /**
     * v28.19: no entry when the quarterly report is first traded in the session of the entry or in the next one. Trades with a
     * report inside earned nothing on average and lost the most in the worst cases. Other news did not hurt.
     */
    fun reportBlocks(session: LocalDate, report: StockReport?): Boolean {
        val days = report?.sessions() ?: return false
        return session in days || UsSession.nextDay(session) in days
    }

    /** The highest leverage at which the liquidation of an isolated position stays behind the stop, with a reserve. */
    fun leverage(atr: Double, entry: Double, maintenanceRate: Double, maxLeverage: Int): Int {
        val stopPart = STOP_ATR * atr / entry
        val lev = floor(1.0 / (stopPart * 1.15 + maintenanceRate.coerceIn(0.0, 0.2) + 0.005)).toInt()
        return lev.coerceIn(1, maxLeverage.coerceIn(1, 20))
    }

    /** Exit levels of every session of [bars], in the price of the MEXC contract ([ratio] = MEXC price / exchange price). */
    fun exitLevels(side: Int, bars: List<DayBar>, ratio: Double): Map<Int, Double> {
        val out = HashMap<Int, Double>()
        for (i in 4 until bars.size) {
            val mean = (bars[i - 1].close + bars[i - 2].close + bars[i - 3].close + bars[i - 4].close) / 4.0
            out[bars[i].date] = (if (side > 0) min(mean, bars[i - 1].high) else max(mean, bars[i - 1].low)) * ratio
        }
        return out
    }

    /**
     * What happened to an open trade while the app was not watching. [candles] of the contract come in the order of time, each
     * [stepMs] long; [levels] are the exit levels by session date. The stop goes before the take inside one candle.
     * Without [evenings] only the stop and the take count.
     */
    fun replay(
        side: Int, stop: Double, take: Double, entryDay: LocalDate, fromMs: Long,
        candles: List<Candle>, stepMs: Long, levels: Map<Int, Double>, evenings: Boolean = true
    ): StockExit? {
        for (c in candles) {
            // A candle that began before [fromMs] also holds older prices, so it is left out
            if (c.time < fromMs) continue
            val end = c.time + stepMs
            if (side * ((if (side > 0) c.low else c.high) - stop) <= 0.0) {
                val px = if (side * (c.open - stop) < 0.0) c.open else stop
                return StockExit(px, end, WHY_STOP)
            }
            if (side * ((if (side > 0) c.high else c.low) - take) >= 0.0) {
                val px = if (side * (c.open - take) > 0.0) c.open else take
                return StockExit(px, end, WHY_TAKE)
            }
            if (!evenings) continue
            val day = UsSession.dateOf(c.time)
            if (!day.isAfter(entryDay) || !UsSession.isTradingDay(day)) continue
            val close = UsSession.closeMs(day)
            if (c.time < close && end >= close) {
                val lv = levels[UsSession.toInt(day)] ?: 0.0
                if (endsTonight(side, c.close, lv)) return StockExit(c.close, end, WHY_EVENING)
                if (UsSession.sessionsBetween(entryDay, day) >= MAX_SESSIONS) return StockExit(c.close, end, WHY_TIME)
            }
        }
        return null
    }

    const val WHY_STOP = "стоп"
    const val WHY_TAKE = "тейк"
    const val WHY_EVENING = "вечірнє закриття"
    const val WHY_TIME = "10 сесій минуло"
    const val WHY_SPLIT = "спліт акції"
}
