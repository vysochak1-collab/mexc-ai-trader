package com.mexcai.trader

import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class MacroGuardStatus(
    val inBlackout: Boolean,
    val preWarning: Boolean,
    val activeEventName: String,
    val minutesToNext: Long,
    val nextEventName: String,
    val nextEventTsMs: Long
) {
    fun toJson(enabled: Boolean): JSONObject = JSONObject().apply {
        put("enabled", enabled)
        put("inBlackout", enabled && inBlackout)
        put("preWarning", enabled && preWarning)
        put("activeEventName", activeEventName)
        put("minutesToNext", minutesToNext)
        put("nextEventName", nextEventName)
        put("nextEventTsMs", nextEventTsMs)
    }
}

object MacroNewsGuard {

    private data class MacroEvent(val name: String, val tsMs: Long)

    private val cachedEvents: List<MacroEvent> by lazy { buildCalendar2026To2027() }

    private fun utcMs(year: Int, month1Based: Int, day: Int, hour: Int, minute: Int): Long {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month1Based - 1, day, hour, minute, 0)
        }
        return cal.timeInMillis
    }

    private fun isUsDst(year: Int, month1Based: Int, day: Int): Boolean {
        if (month1Based in 4..10) return true
        if (month1Based < 3 || month1Based > 11) return false
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month1Based - 1, 1, 12, 0, 0)
        }
        val firstDow = cal.get(Calendar.DAY_OF_WEEK)
        val firstSun = if (firstDow == Calendar.SUNDAY) 1 else (1 + (8 - firstDow))
        return if (month1Based == 3) day >= (firstSun + 7) else day < firstSun
    }

    private fun firstFridayOfMonth(year: Int, month1Based: Int): Int {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(year, month1Based - 1, 1, 12, 0, 0)
        }
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val delta = (Calendar.FRIDAY - dow + 7) % 7
        return 1 + delta
    }

    private fun buildCalendar2026To2027(): List<MacroEvent> {
        val list = ArrayList<MacroEvent>(80)

        val fomcDates = listOf(
            Triple(2026, 1, 28), Triple(2026, 3, 18), Triple(2026, 4, 29), Triple(2026, 6, 17),
            Triple(2026, 7, 29), Triple(2026, 9, 16), Triple(2026, 10, 28), Triple(2026, 12, 16),
            // 2027: Fed calendar as revised on 12 Nov 2026 (no rate decision in October, last one 17 Nov)
            Triple(2027, 1, 27), Triple(2027, 3, 17), Triple(2027, 4, 28), Triple(2027, 6, 9),
            Triple(2027, 7, 28), Triple(2027, 9, 15), Triple(2027, 11, 17)
        )
        for ((y, m, d) in fomcDates) {
            val h = if (isUsDst(y, m, d)) 18 else 19
            list.add(MacroEvent("🏛 FOMC Rate Decision", utcMs(y, m, d, h, 0)))
        }

        val cpiDates = listOf(
            Triple(2026, 1, 13), Triple(2026, 2, 11), Triple(2026, 3, 11), Triple(2026, 4, 10),
            Triple(2026, 5, 12), Triple(2026, 6, 10), Triple(2026, 7, 14), Triple(2026, 8, 12),
            Triple(2026, 9, 11), Triple(2026, 10, 14), Triple(2026, 11, 12), Triple(2026, 12, 10),
            Triple(2027, 1, 13), Triple(2027, 2, 11), Triple(2027, 3, 10), Triple(2027, 4, 13),
            Triple(2027, 5, 12), Triple(2027, 6, 10), Triple(2027, 7, 14), Triple(2027, 8, 11),
            Triple(2027, 9, 14), Triple(2027, 10, 14), Triple(2027, 11, 10), Triple(2027, 12, 10)
        )
        for ((y, m, d) in cpiDates) {
            val h = if (isUsDst(y, m, d)) 12 else 13
            list.add(MacroEvent("📊 US CPI Inflation", utcMs(y, m, d, h, 30)))
        }

        // BLS Employment Situation 2027 (January and October are NOT the first Friday)
        val nfp2027 = intArrayOf(8, 5, 5, 2, 7, 4, 2, 6, 3, 8, 5, 3)
        for (y in 2026..2027) {
            for (m in 1..12) {
                val d = if (y == 2027) nfp2027[m - 1] else firstFridayOfMonth(y, m)
                val h = if (isUsDst(y, m, d)) 12 else 13
                list.add(MacroEvent("💼 US NFP Payrolls", utcMs(y, m, d, h, 30)))
            }
        }

        list.sortBy { it.tsMs }
        return list
    }

    fun evaluate(
        nowMs: Long = System.currentTimeMillis(),
        beforeMin: Long = 30L,
        afterMin: Long = 15L
    ): MacroGuardStatus {
        val beforeMs = beforeMin * 60_000L
        val afterMs = afterMin * 60_000L
        val warnMs = 60L * 60_000L

        var activeEvt: MacroEvent? = null
        var nextEvt: MacroEvent? = null

        for (ev in cachedEvents) {
            if (nowMs >= ev.tsMs - beforeMs && nowMs <= ev.tsMs + afterMs) {
                activeEvt = ev
                nextEvt = ev
                break
            }
            if (ev.tsMs > nowMs && nextEvt == null) {
                nextEvt = ev
            }
        }

        if (activeEvt != null) {
            val mins = (activeEvt.tsMs - nowMs) / 60_000L
            return MacroGuardStatus(
                inBlackout = true,
                preWarning = true,
                activeEventName = activeEvt.name,
                minutesToNext = mins,
                nextEventName = activeEvt.name,
                nextEventTsMs = activeEvt.tsMs
            )
        }

        val upcoming = nextEvt
        if (upcoming != null) {
            val diffMs = upcoming.tsMs - nowMs
            val mins = diffMs / 60_000L
            val sdf = SimpleDateFormat("dd.MM HH:mm", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            val label = "${upcoming.name} (${sdf.format(Date(upcoming.tsMs))} UTC)"
            return MacroGuardStatus(
                inBlackout = false,
                preWarning = diffMs in 0L..warnMs,
                activeEventName = "",
                minutesToNext = mins,
                nextEventName = label,
                nextEventTsMs = upcoming.tsMs
            )
        }

        return MacroGuardStatus(false, false, "", 99999L, "Немає найближчих подій", 0L)
    }
}
