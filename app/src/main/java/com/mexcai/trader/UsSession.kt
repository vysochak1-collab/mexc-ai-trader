package com.mexcai.trader

import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.TemporalAdjusters

/**
 * v28.18: the regular session of the US stock exchanges, 9:30–16:00 New York time (16:30–23:00 in Kyiv, an hour earlier in the
 * weeks when only one of the two countries has changed its clocks). Holidays and short days follow the published NYSE rules.
 */
object UsSession {
    val NY: ZoneId = ZoneId.of("America/New_York")
    private val OPEN: LocalTime = LocalTime.of(9, 30)
    private val CLOSE: LocalTime = LocalTime.of(16, 0)
    private val SHORT_CLOSE: LocalTime = LocalTime.of(13, 0)

    /** Easter Sunday (Gregorian calendar), needed for Good Friday. */
    private fun easter(y: Int): LocalDate {
        val a = y % 19; val b = y / 100; val c = y % 100
        val d = b / 4; val e = b % 4; val f = (b + 8) / 25; val g = (b - f + 1) / 3
        val h = (19 * a + b - d - g + 15) % 30
        val i = c / 4; val k = c % 4
        val l = (32 + 2 * e + 2 * i - h - k) % 7
        val m = (a + 11 * h + 22 * l) / 451
        val month = (h + l - 7 * m + 114) / 31
        val day = (h + l - 7 * m + 114) % 31 + 1
        return LocalDate.of(y, month, day)
    }

    private fun observed(d: LocalDate): LocalDate = when (d.dayOfWeek) {
        DayOfWeek.SATURDAY -> d.minusDays(1)
        DayOfWeek.SUNDAY -> d.plusDays(1)
        else -> d
    }

    private fun nth(y: Int, m: Int, dow: DayOfWeek, n: Int): LocalDate =
        LocalDate.of(y, m, 1).with(TemporalAdjusters.dayOfWeekInMonth(n, dow))

    private fun thanksgiving(y: Int): LocalDate = nth(y, 11, DayOfWeek.THURSDAY, 4)

    fun isHoliday(d: LocalDate): Boolean {
        val y = d.year
        // New Year's Day on a Saturday is not moved to the Friday before it
        val ny = LocalDate.of(y, 1, 1)
        if (d == (if (ny.dayOfWeek == DayOfWeek.SUNDAY) ny.plusDays(1) else ny)) return true
        return d == nth(y, 1, DayOfWeek.MONDAY, 3) ||
            d == nth(y, 2, DayOfWeek.MONDAY, 3) ||
            d == easter(y).minusDays(2) ||
            d == LocalDate.of(y, 5, 31).with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)) ||
            (y >= 2022 && d == observed(LocalDate.of(y, 6, 19))) ||
            d == observed(LocalDate.of(y, 7, 4)) ||
            d == nth(y, 9, DayOfWeek.MONDAY, 1) ||
            d == thanksgiving(y) ||
            d == observed(LocalDate.of(y, 12, 25))
    }

    fun isTradingDay(d: LocalDate): Boolean =
        d.dayOfWeek != DayOfWeek.SATURDAY && d.dayOfWeek != DayOfWeek.SUNDAY && !isHoliday(d)

    /** The day after Thanksgiving, 24 December and 3 July end at 13:00 (20:00 in Kyiv). */
    fun isShortDay(d: LocalDate): Boolean {
        if (!isTradingDay(d)) return false
        return d == thanksgiving(d.year).plusDays(1) ||
            (d.monthValue == 12 && d.dayOfMonth == 24) ||
            (d.monthValue == 7 && d.dayOfMonth == 3 && d.dayOfWeek != DayOfWeek.FRIDAY)
    }

    private fun ms(d: LocalDate, t: LocalTime): Long = LocalDateTime.of(d, t).atZone(NY).toInstant().toEpochMilli()
    fun openMs(d: LocalDate): Long = ms(d, OPEN)
    fun closeMs(d: LocalDate): Long = ms(d, if (isShortDay(d)) SHORT_CLOSE else CLOSE)

    fun dateOf(epochMs: Long): LocalDate = Instant.ofEpochMilli(epochMs).atZone(NY).toLocalDate()

    fun nextDay(d: LocalDate): LocalDate {
        var x = d.plusDays(1)
        while (!isTradingDay(x)) x = x.plusDays(1)
        return x
    }

    fun prevDay(d: LocalDate): LocalDate {
        var x = d.minusDays(1)
        while (!isTradingDay(x)) x = x.minusDays(1)
        return x
    }

    /** The last session that ended at least [delayMs] ago. */
    fun lastClosed(nowMs: Long, delayMs: Long = 0L): LocalDate {
        val today = dateOf(nowMs)
        return if (isTradingDay(today) && nowMs >= closeMs(today) + delayMs) today else prevDay(today)
    }

    /** The session that is open now, or null. */
    fun openNow(nowMs: Long): LocalDate? {
        val today = dateOf(nowMs)
        return today.takeIf { isTradingDay(it) && nowMs >= openMs(it) && nowMs < closeMs(it) }
    }

    /** The session that is open now or opens next. */
    fun currentOrNext(nowMs: Long): LocalDate {
        val today = dateOf(nowMs)
        return if (isTradingDay(today) && nowMs < closeMs(today)) today else nextDay(today)
    }

    /** How many sessions there are after [from] up to and including [to]. */
    fun sessionsBetween(from: LocalDate, to: LocalDate): Int {
        var n = 0
        var d = from
        while (d.isBefore(to) && n < 400) {
            d = nextDay(d)
            if (!d.isAfter(to)) n++
        }
        return n
    }

    fun toInt(d: LocalDate): Int = d.year * 10_000 + d.monthValue * 100 + d.dayOfMonth
    fun fromInt(v: Int): LocalDate = LocalDate.of(v / 10_000, v / 100 % 100, v % 100)
}
