package com.mexcai.trader

import java.util.Calendar
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * v28.14: stops are not moved between 00:00 and 08:00 Kyiv time: what was set on the exchange in the evening stays valid
 * until the morning. Stop and take-profit hits, new signals and the alarm work as always. In 2021-2026 S1 earned 0.08R
 * more per trade this way, Turtle-C4 about the same.
 */
object NightStops {
    const val FROM_HOUR = 0
    const val TO_HOUR = 8

    fun isFrozen(tsMs: Long): Boolean =
        Calendar.getInstance(kyivTimeZone()).apply { timeInMillis = tsMs }.get(Calendar.HOUR_OF_DAY) in FROM_HOUR until TO_HOUR
}

/** A candle together with its duration, so 1H and 15m history can be replayed in one pass. */
data class ReplayBar(val bar: Candle, val durationMs: Long)

data class ReplayHit(val isTakeProfit: Boolean, val price: Double, val usedTrailedStop: Boolean)

/**
 * v28.10: pure (Android-free, unit-testable) replay of what happened to an open position while the app
 * was offline. Rules:
 *  - a trailed stop is only applied to candles that opened AFTER the stop was moved there;
 *    older candles are checked against the initial stop (the only level that is certain to have existed);
 *  - candles are walked in time order, so an SL that was hit before a later TP is reported as an SL;
 *  - if one candle touches both levels, the stop is assumed to be hit first;
 *  - a candle that opens beyond the stop exits at the open, not at the (better) stop price.
 */
object TradeReplay {

    fun replay(
        bars: List<ReplayBar>,
        isLong: Boolean,
        entryTsMs: Long,
        initialSl: Double,
        activeSl: Double,
        activeSlSinceMs: Long,
        fixedTp: Double
    ): ReplayHit? {
        for (rb in bars) {
            val b = rb.bar
            if (b.time < entryTsMs) continue
            val trailed = activeSl > 0.0 && activeSl != initialSl && activeSlSinceMs > 0L && b.time >= activeSlSinceMs
            val sl = if (trailed) activeSl else initialSl
            if (sl > 0.0) {
                val slHit = if (isLong) b.low <= sl else b.high >= sl
                if (slHit) {
                    val px = if (isLong) min(b.open, sl) else max(b.open, sl)
                    return ReplayHit(false, px, trailed)
                }
            }
            if (fixedTp > 0.0) {
                val tpHit = if (isLong) b.high >= fixedTp else b.low <= fixedTp
                if (tpHit) return ReplayHit(true, fixedTp, false)
            }
        }
        return null
    }

    /** Joins older 1H candles with recent 15m candles without overlap. */
    fun mergeBars(bars1h: List<Candle>, bars15m: List<Candle>): List<ReplayBar> {
        val hourMs = 3_600_000L
        val first15 = bars15m.firstOrNull()?.time ?: Long.MAX_VALUE
        // Cut on a full hour so that no minute is replayed twice or lost.
        val cut = if (first15 == Long.MAX_VALUE) Long.MAX_VALUE else ((first15 + hourMs - 1L) / hourMs) * hourMs
        val out = ArrayList<ReplayBar>(bars1h.size + bars15m.size)
        for (b in bars1h) if (b.time < cut) out.add(ReplayBar(b, hourMs))
        for (b in bars15m) if (b.time >= cut || bars1h.isEmpty()) out.add(ReplayBar(b, 900_000L))
        return out
    }

    /**
     * Tightest "close +/- mult x ATR14(1H)" level over every 1H candle that closed after the entry, i.e. the
     * stop a never-interrupted app would have now. Returns 0.0 when there is not enough history.
     * [skipNight]: candles that closed while the stops are not moved (see [NightStops]) do not count.
     */
    fun ratchetAtrTrail(closed1h: List<Candle>, entryTsMs: Long, isLong: Boolean, mult: Double, skipNight: Boolean = false): Double {
        var best = 0.0
        for (i in closed1h.indices) {
            if (i < 14) continue
            val isLast = i == closed1h.lastIndex
            if (!isLast && closed1h[i].time + 3_600_000L <= entryTsMs) continue
            if (skipNight && NightStops.isFrozen(closed1h[i].time + 3_600_000L)) continue
            var trSum = 0.0
            for (j in (i - 13)..i) {
                val b = closed1h[j]; val pc = closed1h[j - 1].close
                trSum += maxOf(b.high - b.low, abs(b.high - pc), abs(b.low - pc))
            }
            val c = closed1h[i].close
            val atr = max(trSum / 14.0, c * 0.004)
            val cand = if (isLong) c - atr * mult else c + atr * mult
            best = when {
                best == 0.0 -> cand
                isLong -> max(best, cand)
                else -> min(best, cand)
            }
        }
        return best
    }

    /**
     * The trailing level that is already known at the entry (last closed 1H candle), or 0.0 when it is not tighter than
     * the initial stop or too close to the price.
     */
    fun entryAtrTrail(closed1h: List<Candle>, entry: Double, initialSl: Double, isLong: Boolean, mult: Double): Double {
        val n = closed1h.size
        if (n < 15 || entry <= 0.0 || initialSl <= 0.0) return 0.0
        var trSum = 0.0
        for (j in (n - 14) until n) {
            val b = closed1h[j]; val pc = closed1h[j - 1].close
            trSum += maxOf(b.high - b.low, abs(b.high - pc), abs(b.low - pc))
        }
        val atr = max(trSum / 14.0, entry * 0.004)
        val c = closed1h.last().close
        val level = if (isLong) c - atr * mult else c + atr * mult
        val room = if (isLong) entry - level else level - entry
        val tighter = if (isLong) level > initialSl * 1.0005 else level < initialSl * 0.9995
        return if (room >= atr * 0.35 && tighter) level else 0.0
    }

    /**
     * Best closed-candle result in R since the entry (so a +2R close during an outage still arms break-even).
     * [skipNight] as in [ratchetAtrTrail].
     */
    fun bestClosedR(closed1h: List<Candle>, entryTsMs: Long, isLong: Boolean, entry: Double, slDist: Double, skipNight: Boolean = false): Double {
        if (slDist <= 0.0) return 0.0
        var best = Double.NEGATIVE_INFINITY
        for (b in closed1h) {
            if (b.time + 3_600_000L <= entryTsMs) continue
            if (skipNight && NightStops.isFrozen(b.time + 3_600_000L)) continue
            val r = if (isLong) (b.close - entry) / slDist else (entry - b.close) / slDist
            if (r > best) best = r
        }
        return if (best.isFinite()) best else 0.0
    }
}
