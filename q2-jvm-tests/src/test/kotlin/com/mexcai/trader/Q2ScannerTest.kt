package com.mexcai.trader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** Планувальник «раз на закриту 4H-свічку»: затримка, повторні спроби, відмова, запізнення, діра в даних BTC, кеш. */
class Q2ScannerTest {
    companion object {
        /** Початок синтетичних даних, кратний 4 годинам. */
        const val T0 = 14400L * 100_000L
        const val HOURS = 24 * 100
        val SYMS = listOf("BTC_USDT", "ETH_USDT", "SOL_USDT", "XRP_USDT", "DOGE_USDT", "ADA_USDT", "LINK_USDT", "AVAX_USDT", "SUI_USDT", "LTC_USDT", "DOT_USDT", "BCH_USDT")

        /** 4H-кордон через 90 діб від початку даних: історії за 70 діб достатньо, а після кордону ще лишаються свічки. */
        const val B = T0 + 14400L * 540
        const val EXP = B - 14400L

        private fun gen(idx: Int): Q2Series {
            val rnd = Random(1000L + idx)
            val t = LongArray(HOURS) { T0 + 3600L * it }
            val o = DoubleArray(HOURS); val h = DoubleArray(HOURS); val l = DoubleArray(HOURS); val c = DoubleArray(HOURS); val a = DoubleArray(HOURS)
            var p = 100.0
            for (k in 0 until HOURS) {
                o[k] = p
                p *= 1.0 + (rnd.nextDouble() - 0.5) * 0.01
                c[k] = p
                h[k] = maxOf(o[k], c[k]) * 1.001
                l[k] = minOf(o[k], c[k]) * 0.999
                a[k] = (1e6 + idx * 1e5) * (0.5 + rnd.nextDouble())
            }
            return Q2Series(t, o, h, l, c, a)
        }

        val STORE: Map<String, Q2Series> by lazy { SYMS.mapIndexed { i, s -> s to gen(i) }.toMap() }
    }

    private class FakeSource : Q2DataSource {
        val requested = ArrayList<String>()
        val windows = ArrayList<Pair<Long, Long>>()
        val failing = HashSet<String>()
        /** Якщо задано, BTC віддається лише до цього часу (виключно): «дані ще не опубліковані». */
        var btcCutSec: Long? = null

        override fun hourly(mexcSymbol: String, startSec: Long, endSec: Long): Q2Series? {
            requested.add(mexcSymbol)
            windows.add(startSec to endSec)
            if (mexcSymbol in failing) return null
            val a = STORE[mexcSymbol] ?: return Q2Series.EMPTY
            val cut = btcCutSec
            return if (mexcSymbol == "BTC_USDT" && cut != null) a.window(startSec, minOf(cut, endSec + 1L)) else a.window(startSec, endSec + 1L)
        }
    }

    private fun tickers(): List<Q2Ticker> = SYMS.mapIndexed { i, s -> Q2Ticker(s, 1e9 - i * 1e6) }

    @Test
    fun expectedBarIsTheJustClosedFourHourCandle() {
        val sch = Q2Scanner(FakeSource())
        assertEquals(EXP, sch.expectedBar(B))
        assertEquals(EXP, sch.expectedBar(B + 14399))
        assertEquals(B, sch.expectedBar(B + 14400))
    }

    @Test
    fun notDueBeforeBoundaryPlusDelay() {
        val src = FakeSource()
        val sch = Q2Scanner(src)
        // застосунок запущено посеред свічки: попередню 4H (закрилась 4 год тому) пропущено — це єдиний «вердикт» до кордону
        val early = sch.scanIfDue(B - 1, tickers())
        assertNotNull(early)
        assertEquals(Q2Status.LATE, early!!.status)
        assertEquals(B - 28800L, early.barOpenSec)
        assertNull(sch.scanIfDue(B, tickers()))
        assertNull(sch.scanIfDue(B + Q2Engine.SCAN_DELAY_SEC - 1, tickers()))
        assertEquals("жодного запиту до затримки", 0, src.requested.size)
        val res = sch.scanIfDue(B + Q2Engine.SCAN_DELAY_SEC, tickers())
        assertNotNull(res)
        assertEquals(Q2Status.OK, res!!.status)
    }

    @Test
    fun scansOncePerClosedBarAndAgainOnTheNext() {
        val src = FakeSource()
        val sch = Q2Scanner(src)
        val res = sch.scanIfDue(B + 45, tickers())!!
        assertEquals(Q2Status.OK, res.status)
        assertEquals(EXP, res.barOpenSec)
        assertEquals(EXP, res.btcLast4hOpenSec)
        assertEquals(EXP, sch.lastDoneBar())
        assertEquals(SYMS.size, src.requested.size)
        assertEquals(SYMS.toSet(), src.requested.toSet())
        assertTrue("топ-10 заповнений", res.top.size == 10)
        assertNull(sch.scanIfDue(B + 400, tickers()))
        assertNull(sch.scanIfDue(B + 3000, tickers()))
        assertEquals("повторних запитів немає", SYMS.size, src.requested.size)
        val next = sch.scanIfDue(B + 14400 + 45, tickers())!!
        assertEquals(Q2Status.OK, next.status)
        assertEquals(B, next.barOpenSec)
        assertEquals(2 * SYMS.size, src.requested.size)
    }

    @Test
    fun requestWindowIsSeventyDaysUpToTheNextHour() {
        val src = FakeSource()
        Q2Scanner(src).scanIfDue(B + 45, tickers())
        val hourNow = B   // B + 45 с — це година B
        for ((start, end) in src.windows) {
            assertEquals(hourNow - 70 * 86400L, start)
            assertEquals(hourNow + 3600L, end)
        }
    }

    @Test
    fun scanStartedMoreThanNinetyMinutesLateIsSkippedWithoutRequests() {
        val src = FakeSource()
        val sch = Q2Scanner(src)
        val res = sch.scanIfDue(B + 5401, tickers())
        assertNotNull(res)
        assertEquals(Q2Status.LATE, res!!.status)
        assertEquals(EXP, sch.lastDoneBar())
        assertEquals(0, src.requested.size)
        assertNull(sch.scanIfDue(B + 5500, tickers()))
    }

    @Test
    fun exactlyNinetyMinutesIsStillOnTime() {
        val src = FakeSource()
        val res = Q2Scanner(src).scanIfDue(B + 5400, tickers())
        assertEquals(Q2Status.OK, res!!.status)
        assertTrue(src.requested.isNotEmpty())
    }

    @Test
    fun failedFetchRetriesNoSoonerThanFourMinutesAndReusesCache() {
        val src = FakeSource()
        val sch = Q2Scanner(src)
        src.failing.add("SOL_USDT")
        val first = sch.scanIfDue(B + 45, tickers())!!
        assertEquals(Q2Status.INCOMPLETE, first.status)
        assertTrue(first.signals.isEmpty())
        assertEquals(0L, sch.lastDoneBar())
        assertEquals(SYMS.size, src.requested.size)
        assertNull(sch.scanIfDue(B + 46, tickers()))
        assertNull(sch.scanIfDue(B + 45 + Q2Engine.RETRY_SEC - 1, tickers()))
        assertEquals("до спливу 240 с запитів немає", SYMS.size, src.requested.size)
        src.failing.clear()
        val again = sch.scanIfDue(B + 45 + Q2Engine.RETRY_SEC, tickers())!!
        assertEquals(Q2Status.OK, again.status)
        assertEquals("перезавантажено лише невдалу монету", SYMS.size + 1, src.requested.size)
        assertEquals("SOL_USDT", src.requested.last())
        assertEquals(EXP, sch.lastDoneBar())
    }

    @Test
    fun givesUpAfterEightFailedAttemptsAndStopsRequesting() {
        val src = FakeSource()
        val sch = Q2Scanner(src)
        src.failing.add("SOL_USDT")
        for (i in 0 until Q2Engine.MAX_ATTEMPTS) {
            val r = sch.scanIfDue(B + 45 + Q2Engine.RETRY_SEC * i, tickers())
            assertNotNull("спроба ${i + 1}", r)
            assertEquals("спроба ${i + 1}", Q2Status.INCOMPLETE, r!!.status)
        }
        val before = src.requested.size
        val last = sch.scanIfDue(B + 45 + Q2Engine.RETRY_SEC * Q2Engine.MAX_ATTEMPTS, tickers())!!
        assertEquals(Q2Status.GAVE_UP, last.status)
        assertEquals(EXP, sch.lastDoneBar())
        assertEquals("після відмови запитів немає", before, src.requested.size)
        assertNull(sch.scanIfDue(B + 3000, tickers()))
    }

    @Test
    fun btcDataLagIsIncompleteAndRecoversByRefetchingOnlyBtc() {
        val src = FakeSource()
        val sch = Q2Scanner(src)
        src.btcCutSec = B - 3600L           // остання закрита година BTC ще не опублікована
        val first = sch.scanIfDue(B + 45, tickers())!!
        assertEquals(Q2Status.INCOMPLETE, first.status)
        assertEquals(B - 8 * 3600L, first.btcLast4hOpenSec)
        assertTrue(first.signals.isEmpty())
        assertEquals(0L, sch.lastDoneBar())
        src.btcCutSec = null
        val second = sch.scanIfDue(B + 45 + Q2Engine.RETRY_SEC, tickers())!!
        assertEquals(Q2Status.OK, second.status)
        assertEquals(EXP, second.btcLast4hOpenSec)
        assertEquals("докачано лише BTC", SYMS.size + 1, src.requested.size)
        assertEquals("BTC_USDT", src.requested.last())
    }

    @Test
    fun cacheFromEarlierHourIsNotReused() {
        val src = FakeSource()
        val sch = Q2Scanner(src)
        src.failing.add("SOL_USDT")
        assertEquals(Q2Status.INCOMPLETE, sch.scanIfDue(B + 45, tickers())!!.status)
        src.failing.clear()
        val res = sch.scanIfDue(B + 3700, tickers())!!       // уже наступна година: недозбірна свічка в кеші непридатна
        assertEquals(Q2Status.OK, res.status)
        assertEquals("усі монети завантажено заново", 2 * SYMS.size, src.requested.size)
        val hourNow = B + 3600L
        assertEquals(hourNow + 3600L, src.windows.last().second)
    }

    @Test
    fun timingsMatchTheSpecificationInLiteralSeconds() {
        // затримка після кордону: 44 с — ще рано, 45 с — можна
        val early = FakeSource()
        assertNull(Q2Scanner(early).scanIfDue(B + 44, tickers()))
        assertEquals(0, early.requested.size)
        assertNotNull(Q2Scanner(FakeSource()).scanIfDue(B + 45, tickers()))
        // повтор після невдачі: через 239 с ще ні, через 240 с — так
        val src = FakeSource()
        val sch = Q2Scanner(src)
        src.failing.add("SOL_USDT")
        assertEquals(Q2Status.INCOMPLETE, sch.scanIfDue(B + 45, tickers())!!.status)
        assertNull(sch.scanIfDue(B + 45 + 239, tickers()))
        assertEquals(Q2Status.INCOMPLETE, sch.scanIfDue(B + 45 + 240, tickers())!!.status)
        // усього рівно 8 спроб, на 9-й виклик — відмова
        for (i in 2 until 8) assertEquals("спроба ${i + 1}", Q2Status.INCOMPLETE, sch.scanIfDue(B + 45 + 240L * i, tickers())!!.status)
        assertEquals(Q2Status.GAVE_UP, sch.scanIfDue(B + 45 + 240L * 8, tickers())!!.status)
    }

    @Test
    fun tenCandidatesAreEnoughButNineAreNot() {
        val nine = FakeSource()
        val no = Q2Scanner(nine).scanIfDue(B + 45, tickers().take(9))!!
        assertEquals(Q2Status.INCOMPLETE, no.status)
        assertEquals(0, nine.requested.size)
        val ten = FakeSource()
        val yes = Q2Scanner(ten).scanIfDue(B + 45, tickers().take(10))!!
        assertEquals(Q2Status.OK, yes.status)
        assertEquals(10, ten.requested.size)
    }

    @Test
    fun tooFewTickersIsIncompleteWithoutRequests() {
        val src = FakeSource()
        val sch = Q2Scanner(src)
        val res = sch.scanIfDue(B + 45, tickers().take(5))!!
        assertEquals(Q2Status.INCOMPLETE, res.status)
        assertEquals(0, src.requested.size)
        assertEquals(0L, sch.lastDoneBar())
        val ok = sch.scanIfDue(B + 45 + Q2Engine.RETRY_SEC, tickers())!!
        assertEquals(Q2Status.OK, ok.status)
    }

    @Test
    fun extraExcludeKeepsExcludedSymbolsOutOfRequests() {
        val src = FakeSource()
        val sch = Q2Scanner(src)
        val t = tickers() + Q2Ticker("SPX_USDT", 9e12) + Q2Ticker("USTC_USDT", 9e12)
        sch.scanIfDue(B + 45, t) { it == "SPX_USDT" || it == "USTC_USDT" }
        assertTrue("SPX_USDT" !in src.requested && "USTC_USDT" !in src.requested)
        assertTrue("BTC_USDT" in src.requested)
    }
}
