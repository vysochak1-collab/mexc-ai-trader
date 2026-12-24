package com.mexcai.trader

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** v28.15: S1 after 3 calm 4H candles and breakdowns on 2 coins; coins cheaper than 0.000001 USDT are judged like all others. */
class CoreV2815Test {
    private val ctx = TestPhone.ctx
    private val hour = 3_600_000L
    private val close = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { clear(); set(2026, 11, 24, 12, 0) }.timeInMillis
    private val now = close + 60_000L
    private val n = 700

    @Before fun reset() {
        AppRuntime.ensureInit(ctx)
        ctx.stored.map.clear()
        AppRuntime.journal.clearJournalPreserveSettings()
        AppRuntime.recentS1Breakouts.clear()
    }

    private fun hours(range: Double, vol: (Int) -> Double, path: (Int) -> Double): List<Candle> = (0..n).map { i ->
        val o = path(max(0, i - 1)); val c = path(i)
        Candle(close - (n - i) * hour, o, max(o, c) * (1 + range / 2), min(o, c) * (1 - range / 2), c, vol(i))
    }

    private fun group(h1: List<Candle>): List<Candle> = h1.groupBy { it.time / (4 * hour) }.toSortedMap().map { (k, v) ->
        Candle(k * 4 * hour, v.first().open, v.maxOf { it.high }, v.minOf { it.low }, v.last().close, v.sumOf { it.volume })
    }

    private val btc = hours(0.004, { 1.0 }) { i -> 50_000.0 - i * 5 }

    private fun s1(h1: List<Candle>): SignalRecord? = AppRuntime.brain.evaluateSymbol(
        symbol = "PEPEUSDT", mexcSymbol = "PEPE_USDT", candles1h = h1.takeLast(210), candles4h = group(h1).takeLast(120), btc1h = btc,
        ticker = TickerSnapshot("PEPEUSDT", "PEPE_USDT", h1.last().close, 0.0, 0L, 0.0, 9e8, 0.0, 8, now), settings = AppSettings(depositUsdt = 1_000.0),
        ddBrake = DdBrakeStatus(), engineStates = emptyMap(), activeBaton = "S1_SHORT", dynamicTop10Ranks = emptyMap(), nowMs = now
    )

    /** Wide waves, then [calm] quiet 4H candles, then one 4H candle down on volume. */
    private fun waveCalmFall(calm: Int, scale: Double = 1.0): List<Candle> {
        val fall = n - 4; val quiet = fall - 4 * calm
        return hours(0.004, { if (it in fall until n) 9_000.0 else 1_000.0 }) { i ->
            scale * when {
                i < quiet -> 100.0 + 5.0 * sin((i - quiet) / 26.0)
                i < fall -> 100.0 + 0.25 * (if (i % 8 < 4) i % 8 else 8 - i % 8) - 0.5
                else -> 99.0 - min(3, i - fall) * 0.7
            }
        }
    }

    /** How many 4H candles in a row before the last closed one had Bollinger bands narrower than 1.55 ATR14. */
    private fun calmRun(h1: List<Candle>): Int {
        val b = group(h1).takeLast(120).dropLast(1); var atr = max(b[0].high - b[0].low, b[0].close * 0.008); var run = 0; var before = 0
        for (i in b.indices) {
            if (i > 0) { val p = b[i - 1].close; atr = (atr * 13 + maxOf(b[i].high - b[i].low, abs(b[i].high - p), abs(b[i].low - p))) / 14 }
            if (i >= 15 && i < b.size - 1) {
                val w = b.subList(max(0, i - 19), i + 1).map { it.close }; val m = w.average(); val sd = sqrt(w.sumOf { (it - m) * (it - m) } / w.size)
                run = if (2 * sd < 1.55 * atr) run + 1 else 0
                if (i == b.size - 2) before = run
            }
        }
        return before
    }

    @Test fun s1NeedsThreeCalmCandles() {
        val seen = HashMap<Int, Boolean>()
        for (calm in 8..40) { val h1 = waveCalmFall(calm); seen.putIfAbsent(calmRun(h1), s1(h1) != null) }
        for (k in 0..5) assertTrue("the test market has $k calm candles: ${seen.keys.sorted()}", seen.containsKey(k))
        for (k in 0..2) assertEquals("$k calm candles are not enough", false, seen[k])
        for (k in 3..5) assertEquals("$k calm candles are enough", true, seen[k])
        assertEquals(3, AiBrainEngine.S1_MIN_SQUEEZE_BARS)
    }

    @Test fun coinsBelowOneMillionthAreNotSkipped() {
        val usual = s1(waveCalmFall(30)); assertNotNull(usual); usual!!
        for (price in listOf(3.9e-6, 1.6e-7, 6.1e-9)) { // PEPE today, PEPE after a fall of 96%, SATS today
            val sig = s1(waveCalmFall(30, price / 100.0)); assertNotNull("price $price", sig); sig!!
            assertEquals(usual.slPrice / usual.entryPrice, sig.slPrice / sig.entryPrice, 1e-9)
            assertEquals(usual.activeSlPrice / usual.entryPrice, sig.activeSlPrice / sig.entryPrice, 1e-9)
            assertEquals(usual.tpPrice / usual.entryPrice, sig.tpPrice / sig.entryPrice, 1e-9)
            assertEquals(usual.riskUsdt, sig.riskUsdt, 1e-6); assertEquals(usual.positionSizeUsdt, sig.positionSizeUsdt, 0.02)
            assertEquals("five digits are left for the exchange", sig.slPrice, PriceFmt.fmt(sig.slPrice).toDouble(), sig.slPrice * 1e-4)
        }
    }

    @Test fun twoCoinsAreEnoughAlsoAfterAnOldBackup() {
        assertEquals(2, AppSettings().minS1Breadth4h)
        ctx.stored.edit().putBoolean("migratedV289Pro3Autonomous", true).putBoolean("migratedV289SpotFix22_60_70", true).putInt("minS1Breadth4h", 3).apply() // from v28.14
        assertEquals(2, AppRuntime.prefs.load().minS1Breadth4h)
        assertEquals(2, AppRuntime.saveSettingsFromJson("""{"minS1Breadth4h":3,"depositUsdt":700}""").minS1Breadth4h)
        assertEquals(2, AppRuntime.prefs.restoreState(JSONObject().put("settings", JSONObject().put("minS1Breadth4h", 3))).minS1Breadth4h)
        assertEquals(700.0, AppRuntime.prefs.load().depositUsdt, 1e-6)

        val sig = s1(waveCalmFall(30))!!; val s = AppRuntime.prefs.load().copy(macroNewsGuardEnabled = false)
        AppRuntime.recentS1Breakouts.clear(); AppRuntime.recordS1Breakout("PEPEUSDT", now)
        assertEquals("вниз пробила лише 1 монета, потрібно 2", AppRuntime.entryBlockReason(sig, s, now))
        AppRuntime.recordS1Breakout("ETHUSDT", now)
        assertNull(AppRuntime.entryBlockReason(sig, s, now))
    }
}
