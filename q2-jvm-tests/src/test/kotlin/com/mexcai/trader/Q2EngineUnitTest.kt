package com.mexcai.trader

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

/** Юніт-тести ядра Q2*: числа в очікуваннях пораховані Python-функціями scanner/q2_scanner.py (див. коментарі). */
class Q2EngineUnitTest {
    private val c10 = doubleArrayOf(10.0, 11.0, 12.0, 11.0, 13.0, 12.5, 14.0, 13.2, 15.0, 14.1)

    // ------------------------------------------------------------------ константи специфікації
    @Test
    fun specificationConstantsArePinnedToTheDocumentedValues() {
        // Значення з docs/skaner-ua.md і scanner/q2_scanner.py; зміна будь-якого з них має бути свідомою (і супроводжуватись оновленням документації).
        assertEquals("Q2_LONG_BO", Q2Engine.ENGINE_ID)
        assertEquals("BTC_USDT", Q2Engine.BTC)
        assertEquals(10, Q2Engine.K_TOP)
        assertEquals(42, Q2Engine.N_DON)
        assertEquals(1.0, Q2Engine.VZ_MIN, 0.0)
        assertEquals(2_000_000.0, Q2Engine.MIN_TURN24_USD, 0.0)
        assertEquals(209, Q2Engine.W1)
        assertEquals(60, Q2Engine.CAND_LIMIT)
        assertEquals(300, Q2Engine.MIN_BARS)
        assertEquals(70, Q2Engine.DAYS)
        assertEquals(1.45, Q2Engine.ATR_MULT, 0.0)
        assertEquals(0.013, Q2Engine.DIST_MIN, 0.0)
        assertEquals(0.036, Q2Engine.DIST_MAX, 0.0)
        assertEquals(0.9992, Q2Engine.STOP_SLIP, 0.0)
        assertEquals(1.5, Q2Engine.MAX_AGE_H, 0.0)
        assertEquals(45L, Q2Engine.SCAN_DELAY_SEC)
        assertEquals(240L, Q2Engine.RETRY_SEC)
        assertEquals(8, Q2Engine.MAX_ATTEMPTS)
        assertEquals(0.38, Q2Engine.HIST_WIN_RATE, 0.0)
        assertEquals(0.22, Q2Engine.HIST_AVG_R, 0.0)
        assertEquals(241, Q2Engine.UNIVERSE.size)
        assertEquals(10, Q2Engine.STABLE.size)
    }

    // ------------------------------------------------------------------ індикатори
    @Test
    fun emaGlobalMatchesPython() {
        // Python: ema_global(c10, 2/51)
        val k51 = doubleArrayOf(
            10.0, 10.03921568627451, 10.11610918877355, 10.150771573527528, 10.262506021624489,
            10.350250883521568, 10.493378299854056, 10.59952032731076, 10.772088157612298, 10.902594504372601
        )
        assertArrayEquals(k51, Q2Engine.emaGlobal(c10, 2.0 / 51), 1e-12)
        // Python: ema_global(c10, 0.5)
        val half = doubleArrayOf(10.0, 10.5, 11.25, 11.125, 12.0625, 12.28125, 13.140625, 13.1703125, 14.08515625, 14.092578125)
        assertArrayEquals(half, Q2Engine.emaGlobal(c10, 0.5), 1e-12)
        assertEquals(0, Q2Engine.emaGlobal(DoubleArray(0), 0.5).size)
    }

    @Test
    fun wilderAndAtrMatchPython() {
        val x = doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0, 3.0, 2.0)
        assertArrayEquals(
            doubleArrayOf(1.0, 1.0714285714285714, 1.2091836734693877, 1.4085276967930027, 1.6650614327363598, 1.7604141875409054, 1.7775274598594122),
            Q2Engine.wilder(x, 14), 1e-12
        )
        assertArrayEquals(
            doubleArrayOf(1.0, 1.3333333333333335, 1.888888888888889, 2.5925925925925926, 3.3950617283950617, 3.263374485596708, 2.842249657064472),
            Q2Engine.wilder(x, 3), 1e-12
        )
        val h = doubleArrayOf(11.0, 12.5, 13.0, 12.2, 14.0, 13.5, 15.1, 14.0)
        val l = doubleArrayOf(9.5, 10.5, 11.2, 10.8, 12.0, 12.1, 13.0, 12.4)
        val c = doubleArrayOf(10.0, 12.0, 12.0, 11.0, 13.5, 13.0, 14.5, 13.0)
        assertArrayEquals(
            doubleArrayOf(1.5, 1.5714285714285714, 1.5877551020408163, 1.574344023323615, 1.6761765930862138, 1.656449693580056, 1.6881318583243377, 1.7175510113011707),
            Q2Engine.atrWilder(h, l, c, 14), 1e-12
        )
        assertArrayEquals(
            doubleArrayOf(1.5, 1.8333333333333333, 1.8222222222222224, 1.6814814814814811, 2.1209876543209876, 1.880658436213992, 1.953772290809328, 2.002514860539552),
            Q2Engine.atrWilder(h, l, c, 3), 1e-12
        )
    }

    @Test
    fun emaFromIsSeededAtWindowStartLikeAppCalcEma() {
        // Python: ema_win(c10, 5, L)[-1] — EMA, засіяна першим закриттям вікна довжиною L
        assertEquals(14.13703703703704, Q2Engine.emaFrom(c10, c10.size - 4, 5), 1e-12)
        assertEquals(13.90658436213992, Q2Engine.emaFrom(c10, c10.size - 6, 5), 1e-12)
        assertEquals(13.724498298023677, Q2Engine.emaFrom(c10, c10.size - 10, 5), 1e-12)
        // одна свічка: EMA = її закриття
        assertEquals(14.1, Q2Engine.emaFrom(c10, c10.size - 1, 50), 0.0)
    }

    @Test
    fun btcBearNeedsWindowAndSeparatesTrends() {
        assertNull("менше 209 свічок — режим невідомий", Q2Engine.btcBear(DoubleArray(208) { 100.0 }))
        val falling = DoubleArray(400) { 100.0 * Math.pow(0.999, it.toDouble()) }
        val rising = DoubleArray(400) { 100.0 * Math.pow(1.001, it.toDouble()) }
        val flat = DoubleArray(400) { 100.0 }
        assertEquals(true, Q2Engine.btcBear(falling))
        assertEquals(false, Q2Engine.btcBear(rising))
        assertEquals("рівна ціна: close < EMA хибне", false, Q2Engine.btcBear(flat))
        // лише остання свічка падає нижче обох EMA після бічника
        val dip = DoubleArray(300) { 100.0 }.also { it[299] = 90.0 }
        assertEquals(true, Q2Engine.btcBear(dip))
    }

    // ------------------------------------------------------------------ агрегація 4H
    @Test
    fun agg4KeepsOnlyCompleteContiguousGroups() {
        val base = 14400L * 1000L
        val hours = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 12, 13, 14, 15, 16, 17, 19)   // група 8–11 неповна, 16–19 з дірою
        val n = hours.size
        val t = LongArray(n) { base + 3600L * hours[it] }
        val o = DoubleArray(n) { 100.0 + it }
        val c = DoubleArray(n) { 200.0 + it }
        val h = DoubleArray(n) { c[it] + 5 }
        val l = DoubleArray(n) { o[it] - 5 }
        val r = Q2Engine.agg4(Q2Series(t, o, h, l, c, DoubleArray(n) { 1.0 }))
        assertArrayEquals(longArrayOf(base, base + 4 * 3600L, base + 12 * 3600L), r.t)
        assertEquals(o[0], r.o[0], 0.0)
        assertEquals(c[3], r.c[0], 0.0)
        assertEquals(h[3], r.h[0], 0.0)
        assertEquals(l[0], r.l[0], 0.0)
        assertArrayEquals(doubleArrayOf(4.0, 4.0, 4.0), r.tv, 0.0)
        assertArrayEquals(intArrayOf(3, 7, 13), r.end)
    }

    @Test
    fun agg4OfEmptyAndShortSeriesIsEmpty() {
        assertEquals(0, Q2Engine.agg4(Q2Series.EMPTY).t.size)
        val t = longArrayOf(0, 3600, 7200)
        val z = DoubleArray(3) { 1.0 }
        assertEquals(0, Q2Engine.agg4(Q2Series(t, z, z, z, z, z)).t.size)
    }

    @Test
    fun turn24SeriesCountsMissingHoursAsZero() {
        val t = LongArray(30) { 3600L * it }
        assertArrayEquals(DoubleArray(30) { minOf(it + 1, 24).toDouble() }, Q2Engine.turn24Series(t, DoubleArray(30) { 1.0 }), 0.0)
        val t2 = longArrayOf(0, 3600, 7200, 4 * 3600L, 5 * 3600L)
        assertArrayEquals(doubleArrayOf(1.0, 3.0, 6.0, 10.0, 15.0), Q2Engine.turn24Series(t2, doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0)), 0.0)
        val t3 = longArrayOf(0, 30 * 3600L)
        assertArrayEquals(doubleArrayOf(7.0, 1.0), Q2Engine.turn24Series(t3, doubleArrayOf(7.0, 1.0)), 0.0)
        assertEquals(0, Q2Engine.turn24Series(LongArray(0), DoubleArray(0)).size)
    }

    // ------------------------------------------------------------------ ранжування за оборотом
    @Test
    fun dailyTurnoverBucketsByUtcDay() {
        val t = longArrayOf(0, 3600, 86400, 86400 + 3600, 5 * 86400L)
        assertArrayEquals(doubleArrayOf(3.0, 7.0, 0.0), Q2Engine.dailyTurnover(t, doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0), 0, 3), 0.0)
        // доба раніше за day0 і після вікна — поза рахунком
        assertArrayEquals(doubleArrayOf(2.0, 0.0), Q2Engine.dailyTurnover(longArrayOf(-3600, 86400 * 10, 86400 * 100), doubleArrayOf(9.0, 2.0, 1.0), 10, 2), 0.0)
    }

    @Test
    fun r30IsKnownOnlyFromNextDayAndNeedsTwentyDays() {
        val flat = DoubleArray(60) { 10.0 }
        for (today in 0 until 20) assertEquals("today=$today", 0.0, Q2Engine.r30At(flat, today), 0.0)
        for (today in 20 until 60) assertEquals("today=$today", 10.0, Q2Engine.r30At(flat, today), 1e-12)
        val ramp = DoubleArray(60) { it.toDouble() }
        assertEquals((10 until 40).average(), Q2Engine.r30At(ramp, 40), 1e-12)   // доби 10..39 — повні 30
        assertEquals((0 until 25).average(), Q2Engine.r30At(ramp, 25), 1e-12)    // менше 30 діб: середнє за наявні
        assertEquals("сьогоднішня доба не враховується", Q2Engine.r30At(ramp, 40), Q2Engine.r30At(DoubleArray(60) { if (it >= 40) 9999.0 else ramp[it] }, 40), 0.0)
    }

    // ------------------------------------------------------------------ сигнал на синтетичній монеті
    /** 1H-серія з n4 4H-свічок: повільний тренд з шумом, 4 однакові години на 4H. */
    private fun coin(
        n4: Int = 260,
        lastClose: Double? = null,
        lastVolMult: Double = 1.0,
        wick: Double = 0.05,
        spikeAt: Int = n4 - 1,
        pathOf: ((Int) -> Double)? = null
    ): Q2Series {
        val rnd = Random(7)
        val t0 = 14400L * 1_000_000L
        val close4 = DoubleArray(n4) { i -> pathOf?.invoke(i) ?: (100.0 + 0.01 * i + (rnd.nextDouble() - 0.5) * 0.4) }
        if (lastClose != null) close4[spikeAt] = lastClose
        val n = n4 * 4
        val t = LongArray(n); val o = DoubleArray(n); val h = DoubleArray(n); val l = DoubleArray(n); val c = DoubleArray(n); val a = DoubleArray(n)
        for (i in 0 until n4) {
            val open4 = if (i == 0) close4[0] else close4[i - 1]
            for (j in 0 until 4) {
                val k = i * 4 + j
                t[k] = t0 + 3600L * k
                o[k] = open4 + (close4[i] - open4) * j / 4.0
                c[k] = open4 + (close4[i] - open4) * (j + 1) / 4.0
                h[k] = maxOf(o[k], c[k]) + wick
                l[k] = minOf(o[k], c[k]) - wick
                a[k] = (1000.0 + (k * 13 % 7) * 10.0) * (if (i == spikeAt) lastVolMult else 1.0)
            }
        }
        return Q2Series(t, o, h, l, c, a)
    }

    @Test
    fun breakoutWithVolumeSpikeGivesSignalAndStopDistanceIsClipped() {
        val r = Q2Engine.signalsCoin(coin(lastClose = 106.0, lastVolMult = 6.0))
        val k = r.agg.t.size - 1
        assertEquals(260, r.agg.t.size)
        assertTrue("сигнал на останній свічці", r.sig[k])
        assertFalse("перед ним сигналу немає", r.sig[k - 1])
        assertTrue("пробій вище максимуму 42 свічок", r.agg.c[k] > r.hiN[k])
        assertTrue("вище EMA50", r.agg.c[k] > r.e50[k])
        assertTrue("z-оцінка обороту ≥ 1", r.vz[k] >= Q2Engine.VZ_MIN)
        assertEquals("мала волатильність → нижня межа відстані 1.3 %", Q2Engine.DIST_MIN, r.dist[k], 0.0)
        for (i in 0 until 210) assertFalse("прогрів: перші 210 4H-свічок сигналів не дають (i=$i)", r.sig[i])
    }

    @Test
    fun hugeRangeClipsStopDistanceAtUpperBound() {
        val r = Q2Engine.signalsCoin(coin(lastClose = 106.0, lastVolMult = 6.0, wick = 8.0))
        val k = r.agg.t.size - 1
        assertEquals(Q2Engine.DIST_MAX, r.dist[k], 0.0)
        val raw = Q2Engine.ATR_MULT * r.atr4[k] / r.agg.c[k]
        assertTrue("без обмеження відстань була б ${raw}", raw > Q2Engine.DIST_MAX)
    }

    @Test
    fun middleOfRangeDistanceIsNotClipped() {
        // ATR ≈ 1.1–1.5 при ціні ≈ 100 → 1.45·ATR/close між 1.3 % і 3.6 %
        val r = Q2Engine.signalsCoin(coin(lastClose = 106.0, lastVolMult = 6.0, wick = 0.55))
        val k = r.agg.t.size - 1
        val raw = Q2Engine.ATR_MULT * r.atr4[k] / r.agg.c[k]
        assertTrue("raw=$raw", raw > Q2Engine.DIST_MIN && raw < Q2Engine.DIST_MAX)
        assertEquals(raw, r.dist[k], 1e-15)
    }

    @Test
    fun noSignalWithoutBreakoutOrWithoutVolume() {
        val noBreak = Q2Engine.signalsCoin(coin(lastClose = 100.0 + 0.01 * 259, lastVolMult = 6.0))
        assertFalse("ціна не вийшла за максимум 42 свічок", noBreak.sig[noBreak.sig.size - 1])
        val noVol = Q2Engine.signalsCoin(coin(lastClose = 106.0, lastVolMult = 1.0))
        val k = noVol.sig.size - 1
        assertTrue("пробій є", noVol.agg.c[k] > noVol.hiN[k])
        assertTrue("але обіг звичайний: vz=${noVol.vz[k]}", noVol.vz[k] < Q2Engine.VZ_MIN)
        assertFalse(noVol.sig[k])
    }

    @Test
    fun noSignalWhenCloseIsBelowEma50() {
        // довго 100, потім обвал до 60 і бічник; на останній свічці — слабкий пробій бічника, але ціна ще під EMA50
        val rnd = Random(3)
        val r = Q2Engine.signalsCoin(coin(lastClose = 61.5, lastVolMult = 6.0) { i -> (if (i < 190) 100.0 else 60.0) + (rnd.nextDouble() - 0.5) * 0.3 })
        val k = r.agg.t.size - 1
        assertTrue("пробій максимуму 42 свічок є: close=${r.agg.c[k]} hiN=${r.hiN[k]}", r.agg.c[k] > r.hiN[k])
        assertTrue("оборот піднятий: vz=${r.vz[k]}", r.vz[k] >= Q2Engine.VZ_MIN)
        assertTrue("EMA50 ще вище ціни: e50=${r.e50[k]}", r.agg.c[k] < r.e50[k])
        assertFalse(r.sig[k])
    }

    @Test
    fun seriesShorterThanWarmupNeverSignals() {
        val r = Q2Engine.signalsCoin(coin(n4 = 200, lastClose = 106.0, lastVolMult = 6.0))
        assertTrue(r.sig.none { it })
        val tiny = Q2Engine.signalsCoin(coin(n4 = 30, lastClose = 106.0, lastVolMult = 6.0))
        assertTrue(tiny.sig.none { it })
    }

    @Test
    fun warmupEndsExactlyAtFourHourBarNumber210() {
        // пробій із оборотом, що виконує всі три умови, але стоїть на 4H-свічці з індексом 209 (210-та за ліком) — ще прогрів
        val early = Q2Engine.signalsCoin(coin(n4 = 220, lastClose = 106.0, lastVolMult = 6.0, spikeAt = 209))
        assertEquals(220, early.agg.t.size)
        assertTrue("пробій максимуму 42 свічок: c=${early.agg.c[209]} hi=${early.hiN[209]}", early.agg.c[209] > early.hiN[209])
        assertTrue("вище EMA50", early.agg.c[209] > early.e50[209])
        assertTrue("оборот: vz=${early.vz[209]}", early.vz[209] >= Q2Engine.VZ_MIN)
        assertFalse("індекс 209 — ще прогрів", early.sig[209])
        assertTrue("сигналів немає взагалі", early.sig.none { it })
        // той самий пробій на наступній свічці (індекс 210) — уже сигнал
        val first = Q2Engine.signalsCoin(coin(n4 = 220, lastClose = 106.0, lastVolMult = 6.0, spikeAt = 210))
        assertTrue("індекс 210 — перший дозволений", first.sig[210])
        assertEquals("лише цей один", 1, first.sig.count { it })
    }

    /** BTC з повільним зростанням (пробою на кожній свічці немає) та монета X з пробоєм на останній 4H-свічці; обіг X за 24 год = [turn24]. */
    private fun scanWithTurn24(turn24: Double): Q2ScanResult {
        val btc = coin(n4 = 260) { i -> 100.0 + 0.04 * i }
        val x = coin(n4 = 260, lastClose = 106.0, lastVolMult = 6.0)
        val last24 = (x.size - 24 until x.size).sumOf { x.amt[it] }
        val k = turn24 / last24
        val xs = Q2Series(x.t, x.o, x.h, x.l, x.c, DoubleArray(x.size) { x.amt[it] * k })
        val nowSec = x.t[x.size - 1] + 3600L + 60L          // 4H-свічка закрилась хвилину тому
        return Q2Engine.scan(nowSec, linkedMapOf("BTC_USDT" to btc, "X_USDT" to xs))
    }

    @Test
    fun turnoverFloorOfTwoMillionOverLast24HoursIsApplied() {
        for (low in doubleArrayOf(1_900_000.0, 1_950_000.0, 1_999_000.0)) {
            val r = scanWithTurn24(low)
            assertEquals(Q2Status.OK, r.status)
            assertEquals("BTC не ведмежий: $low", false, r.btcBear)
            assertTrue("X у топі за оборотом", "X_USDT" in r.top)
            assertTrue("оборот $low нижче 2 млн$ — сигналу немає: ${r.signals}", r.signals.isEmpty())
            assertTrue("це не «запізнілий» сигнал", r.lateSkipped.isEmpty())
        }
        for (ok in doubleArrayOf(2_001_000.0, 2_050_000.0, 5_000_000.0)) {
            val r = scanWithTurn24(ok)
            assertEquals("лише X: $ok", listOf("X_USDT"), r.signals.map { it.mexcSymbol })
            assertEquals(ok, r.signals[0].turn24, ok * 1e-9)
        }
    }

    // ------------------------------------------------------------------ відбір кандидатів
    private fun tk(sym: String, amt: Double) = Q2Ticker(sym, amt)

    @Test
    fun candidatesAreTopSixtyByTurnoverFromUniverseWithBtcForced() {
        val universe = Q2Engine.UNIVERSE.filter { it != "BTC" }.sorted()
        val list = ArrayList<Q2Ticker>()
        for ((i, u) in universe.withIndex()) list.add(tk("${u}_USDT", 1_000_000.0 + i * 1000.0))
        list.add(tk("USDC_USDT", 9e12))                 // стейбл — відкидаємо
        list.add(tk("PAXG_USDT", 9e12))                 // золото — відкидаємо
        list.add(tk("NOTINUNIVERSE_USDT", 9e12))        // поза списком — відкидаємо
        list.add(tk("ETH_USDC", 9e12))                  // не USDT
        list.add(tk("BTC_USDT", 1.0))                   // найменший оборот, але BTC додається примусово
        val c = Q2Engine.selectCandidates(list)
        assertEquals(61, c.size)
        assertEquals("BTC_USDT", c.last())
        assertEquals(universe.last() + "_USDT", c.first())          // найбільший оборот серед допустимих
        assertTrue(c.take(60).none { it == "BTC_USDT" || it == "USDC_USDT" || it == "PAXG_USDT" || it == "NOTINUNIVERSE_USDT" || it == "ETH_USDC" })
        assertEquals(60, c.take(60).toSet().size)
    }

    @Test
    fun btcIsNotDuplicatedWhenAmongTopSixty() {
        val list = listOf(tk("BTC_USDT", 5e9), tk("ETH_USDT", 4e9), tk("SOL_USDT", 3e9))
        assertEquals(listOf("BTC_USDT", "ETH_USDT", "SOL_USDT"), Q2Engine.selectCandidates(list))
    }

    @Test
    fun extraExcludeRemovesSymbolsButNotBtcByDefault() {
        val list = listOf(tk("SPX_USDT", 9e9), tk("ETH_USDT", 4e9), tk("SOL_USDT", 3e9))
        assertEquals(listOf("SPX_USDT", "ETH_USDT", "SOL_USDT", "BTC_USDT"), Q2Engine.selectCandidates(list))
        assertEquals(listOf("ETH_USDT", "SOL_USDT", "BTC_USDT"), Q2Engine.selectCandidates(list) { it == "SPX_USDT" })
    }

    @Test
    fun nanTurnoverSortsLast() {
        val list = listOf(tk("ETH_USDT", Double.NaN), tk("SOL_USDT", 3e9), tk("XRP_USDT", 1e9))
        assertEquals(listOf("SOL_USDT", "XRP_USDT", "ETH_USDT", "BTC_USDT"), Q2Engine.selectCandidates(list))
    }

    // ------------------------------------------------------------------ скан на синтетичних даних
    @Test
    fun scanWithoutBtcReportsNoBtc() {
        val res = Q2Engine.scan(1_700_000_000L, mapOf("ETH_USDT" to coin()))
        assertEquals(Q2Status.NO_BTC, res.status)
        assertTrue(res.signals.isEmpty())
    }

    @Test
    fun scanDropsSymbolsWithTooFewBarsAndRanksByTurnover() {
        val big = coin(n4 = 200)                     // 800 1H-свічок
        val nowSec = big.t[big.size - 1] + 3600L + 60L
        val small = Q2Series(big.t.copyOfRange(big.size - 300, big.size), big.o.copyOfRange(big.size - 300, big.size), big.h.copyOfRange(big.size - 300, big.size),
            big.l.copyOfRange(big.size - 300, big.size), big.c.copyOfRange(big.size - 300, big.size), DoubleArray(300) { 1e12 })    // рівно 300 — відкидається (потрібно > 300)
        val ok = Q2Series(big.t.copyOfRange(big.size - 301, big.size), big.o.copyOfRange(big.size - 301, big.size), big.h.copyOfRange(big.size - 301, big.size),
            big.l.copyOfRange(big.size - 301, big.size), big.c.copyOfRange(big.size - 301, big.size), DoubleArray(301) { 5e5 })       // 301 — залишається
        val data = linkedMapOf("BTC_USDT" to big, "SMALL_USDT" to small, "OK_USDT" to ok)
        val res = Q2Engine.scan(nowSec, data)
        assertEquals(Q2Status.OK, res.status)
        assertFalse("300 свічок — замало", "SMALL_USDT" in res.top)
        assertTrue("301 свічка — достатньо", "OK_USDT" in res.top)
        assertTrue("BTC у списку", "BTC_USDT" in res.top)
    }

    // ------------------------------------------------------------------ Q2Series
    @Test
    fun closedOnlyAndWindow() {
        val s = Q2Series(LongArray(5) { it * 3600L }, DoubleArray(5) { it.toDouble() }, DoubleArray(5), DoubleArray(5), DoubleArray(5), DoubleArray(5))
        assertEquals("рівно 4 години по тому закрита", 4, s.closedOnly(4 * 3600L).size)       // свічка 3 закривається о 4·3600
        assertEquals(3, s.closedOnly(4 * 3600L - 1).size)
        assertSame("нічого не відкидаємо — той самий об'єкт", s, s.closedOnly(10 * 3600L))
        val w = s.window(3600L, 4 * 3600L)
        assertArrayEquals(longArrayOf(3600L, 7200L, 10800L), w.t)
        assertSame(s, s.window(0, 99 * 3600L))
        assertEquals(0, s.window(100 * 3600L, 200 * 3600L).size)
    }

    @Test
    fun seriesRejectsMismatchedArrays() {
        var failed = false
        try { Q2Series(LongArray(2), DoubleArray(2), DoubleArray(2), DoubleArray(2), DoubleArray(2), DoubleArray(3)) } catch (_: IllegalArgumentException) { failed = true }
        assertTrue(failed)
    }

    // ------------------------------------------------------------------ розбір JSON біржі
    @Test
    fun parserHandlesFailureModes() {
        assertNull(Q2Json.parseHourly(""))
        assertNull(Q2Json.parseHourly("не json"))
        assertNull(Q2Json.parseHourly("{\"success\":false,\"code\":510}"))
        assertNull("масив нижчої довжини", Q2Json.parseHourly("{\"success\":true,\"data\":{\"time\":[1,2],\"open\":[1],\"high\":[1,2],\"low\":[1,2],\"close\":[1,2]}}"))
        assertNull("немає поля close", Q2Json.parseHourly("{\"success\":true,\"data\":{\"time\":[1],\"open\":[1],\"high\":[1],\"low\":[1]}}"))
        assertEquals(0, Q2Json.parseHourly("{\"success\":true,\"data\":{}}")!!.size)
        assertEquals(0, Q2Json.parseHourly("{\"success\":true}")!!.size)
    }

    @Test
    fun parserSortsDeduplicatesNormalizesMillisecondsAndDefaultsMissingAmount() {
        val raw = "{\"success\":true,\"data\":{\"time\":[7200,3600,3600,1797580800000],\"open\":[2,1,1.5,9],\"high\":[3,2,2.5,9],\"low\":[1,0.5,0.6,9],\"close\":[2.5,1.5,1.6,9]}}"
        val s = Q2Json.parseHourly(raw)
        assertNotNull(s)
        // мілісекунди (1797580800000) переводимо в секунди; дубль часу 3600 — залишається останній рядок
        assertArrayEquals(longArrayOf(3600L, 7200L, 1797580800L), s!!.t)
        assertEquals(1.5, s.o[0], 0.0)
        assertEquals(1.6, s.c[0], 0.0)
        assertTrue(s.amt.all { it == 0.0 })
    }

    @Test
    fun parserReadsScientificNotationOfTinyPrices() {
        val raw = "{\"success\":true,\"data\":{\"time\":[3600],\"open\":[3.4E-6],\"high\":[3.5e-06],\"low\":[0.0000033],\"close\":[3.45E-6],\"amount\":[1.25E7]}}"
        val s = Q2Json.parseHourly(raw)!!
        assertEquals(3.4e-6, s.o[0], 0.0)
        assertEquals(3.5e-6, s.h[0], 0.0)
        assertEquals(3.3e-6, s.l[0], 0.0)
        assertEquals(1.25e7, s.amt[0], 0.0)
    }
}
