package com.mexcai.trader

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Збіг Kotlin-порту Q2* із Python-сканером (scanner/q2_scanner.py) на реальних історичних свічках MEXC.
 * Очікувані значення порахував Python (scan_core, signals_coin, btc_regime) з тих самих округлених свічок, що лежать у ресурсах.
 */
class Q2ParityTest {
    private val exp = Q2Fixture.expected

    // ------------------------------------------------------------------ порівняння одного моменту
    private fun compareScan(e: JSONObject, res: Q2ScanResult, maxAgeH: Double, label: String) {
        assertEquals("$label: статус", Q2Status.OK, res.status)
        assertEquals("$label: ведмежий BTC", e.getBoolean("bear"), res.btcBear)
        assertEquals("$label: топ-10", Q2Fixture.strings(e.getJSONArray("top")), res.top)
        val found = e.getJSONArray("found")
        val ok = ArrayList<JSONObject>()
        val late = ArrayList<String>()
        for (i in 0 until found.length()) {
            val f = found.getJSONObject(i)
            if (f.getDouble("age_h") > maxAgeH) late.add(f.getString("sym")) else ok.add(f)
        }
        assertEquals("$label: кількість сигналів", ok.map { it.getString("sym") }, res.signals.map { it.mexcSymbol })
        assertEquals("$label: запізнілі", late, res.lateSkipped)
        for (i in ok.indices) {
            val f = ok[i]
            val g = res.signals[i]
            val w = "$label ${g.mexcSymbol}"
            assertEquals("$w: час 4H", f.getLong("t4"), g.bar4hOpenSec)
            assertEquals("$w: ранг", f.getInt("rank"), g.rank)
            assertTrue("$w: вік ${f.getDouble("age_h")} vs ${g.ageHours}", Q2Fixture.close(f.getDouble("age_h"), g.ageHours, 1e-9))
            assertTrue("$w: ref ${f.getDouble("ref")} vs ${g.refPrice}", Q2Fixture.close(f.getDouble("ref"), g.refPrice))
            assertTrue("$w: dist ${f.getDouble("dist")} vs ${g.dist}", Q2Fixture.close(f.getDouble("dist"), g.dist))
            assertTrue("$w: стоп ${f.getDouble("stop")} vs ${g.stopPrice}", Q2Fixture.close(f.getDouble("stop"), g.stopPrice))
            assertTrue("$w: vz ${f.getDouble("vz")} vs ${g.vz}", Q2Fixture.close(f.getDouble("vz"), g.vz))
            assertTrue("$w: оборот24 ${f.getDouble("turn24")} vs ${g.turn24}", Q2Fixture.close(f.getDouble("turn24"), g.turn24))
            assertTrue("$w: ATR4 ${f.getDouble("atr4")} vs ${g.atr4}", Q2Fixture.close(f.getDouble("atr4"), g.atr4))
            assertTrue("$w: R30 ${f.getDouble("r30")} vs ${g.r30}", Q2Fixture.close(f.getDouble("r30"), g.r30))
        }
    }

    // ------------------------------------------------------------------ тести
    @Test
    fun universeAndStableListsEqualPython() {
        val py = Q2Fixture.text("universe.txt").split('\n').filter { it.isNotBlank() }.toSet()
        assertEquals(241, py.size)
        assertEquals(py, Q2Engine.UNIVERSE)
        val st = Q2Fixture.text("stable.txt").split('\n').filter { it.isNotBlank() }.toSet()
        assertEquals(st, Q2Engine.STABLE)
    }

    @Test
    fun scanMatchesPythonAtEveryMoment() {
        val scans = exp.getJSONArray("scan")
        var withSignals = 0
        var bearMoments = 0
        var totalSignals = 0
        val clusters = HashSet<String>()
        for (i in 0 until scans.length()) {
            val e = scans.getJSONObject(i)
            val now = e.getLong("now")
            val cl = e.getString("cluster")
            clusters.add(cl)
            val res = Q2Engine.scan(now, Q2Fixture.dataAt(cl, now), maxAgeH = 1.0e9)
            compareScan(e, res, 1.0e9, "[$cl now=$now]")
            if (res.signals.isNotEmpty()) withSignals++
            if (res.btcBear == true) bearMoments++
            totalSignals += res.signals.size
        }
        assertEquals(setOf("A", "B", "C", "D"), clusters)
        assertEquals("кількість моментів у файлі", 384, scans.length())
        assertTrue("моментів із сигналами: $withSignals", withSignals >= 100)
        assertTrue("моментів із ведмежим BTC: $bearMoments", bearMoments >= 50)
        assertTrue("усього сигналів: $totalSignals", totalSignals >= 250)
    }

    @Test
    fun lateSignalsAreSplitByAgeAtOneAndHalfHours() {
        val scans = exp.getJSONArray("scan")
        var late = 0
        var fresh = 0
        for (i in 0 until scans.length()) {
            val e = scans.getJSONObject(i)
            val now = e.getLong("now")
            val cl = e.getString("cluster")
            val res = Q2Engine.scan(now, Q2Fixture.dataAt(cl, now))   // MAX_AGE_H = 1.5
            compareScan(e, res, Q2Engine.MAX_AGE_H, "[$cl now=$now]")
            late += res.lateSkipped.size
            fresh += res.signals.size
            for (s in res.signals) assertTrue("свіжий сигнал не може бути старшим за 1.5 год: ${s.ageHours}", s.ageHours <= Q2Engine.MAX_AGE_H)
        }
        assertTrue("свіжих сигналів: $fresh", fresh >= 60)
        assertTrue("запізнілих сигналів: $late", late >= 30)
    }

    @Test
    fun signalSeriesMatchPythonOnWholeHistory() {
        val chk = exp.getJSONObject("series_checks")
        var points = 0
        var signals = 0
        for (key in chk.keys()) {
            val (cl, sym) = key.split('/')
            val s = Q2Fixture.series.getValue(cl).getValue(sym)
            val r = Q2Engine.signalsCoin(s)
            val e = chk.getJSONObject(key)
            assertEquals("$key: кількість 4H-свічок", e.getInt("m"), r.agg.t.size)
            val sigT = r.agg.t.indices.filter { r.sig[it] }.map { r.agg.t[it] }
            val wantT = e.getJSONArray("sig_t4").let { a -> List(a.length()) { a.getLong(it) } }
            assertEquals("$key: час сигнальних 4H-свічок", wantT, sigT)
            signals += sigT.size
            val t24 = Q2Engine.turn24Series(s.t, s.amt)
            val pts = e.getJSONArray("pts")
            for (j in 0 until pts.length()) {
                val p = pts.getJSONObject(j)
                val i = p.getInt("i")
                val w = "$key[4H #$i]"
                assertEquals("$w: час", p.getLong("t4"), r.agg.t[i])
                assertEquals("$w: індекс останньої 1H", p.getInt("end"), r.agg.end[i])
                assertTrue("$w: close", Q2Fixture.close(p.getDouble("c"), r.agg.c[i]))
                assertTrue("$w: оборот 4H", Q2Fixture.close(p.getDouble("tv"), r.agg.tv[i]))
                assertTrue("$w: dist", Q2Fixture.close(p.getDouble("dist"), r.dist[i]))
                assertTrue("$w: ATR", Q2Fixture.close(p.getDouble("atr4"), r.atr4[i]))
                assertTrue("$w: оборот 24 год", Q2Fixture.close(p.getDouble("t24"), t24[r.agg.end[i]]))
                if (p.isNull("vz")) assertTrue("$w: vz має бути NaN", r.vz[i].isNaN())
                else assertTrue("$w: vz ${p.getDouble("vz")} vs ${r.vz[i]}", Q2Fixture.close(p.getDouble("vz"), r.vz[i]))
                if (p.isNull("hiN")) assertTrue("$w: hiN має бути NaN", r.hiN[i].isNaN())
                else assertTrue("$w: hiN", Q2Fixture.close(p.getDouble("hiN"), r.hiN[i]))
                points++
            }
            assertTrue("$key: EMA50 на останній 4H", Q2Fixture.close(e.getDouble("e50_last"), r.e50[r.e50.size - 1]))
        }
        assertEquals(61, chk.length())
        assertTrue("контрольних точок: $points", points >= 600)
        assertTrue("сигнальних свічок у серіях: $signals", signals >= 400)
    }

    @Test
    fun btcRegimeMatchesPythonOnRollingWindows() {
        val pts = exp.getJSONArray("btc_regime")
        var bears = 0
        for (i in 0 until pts.length()) {
            val p = pts.getJSONObject(i)
            val btc = Q2Fixture.series.getValue(p.getString("cluster")).getValue("BTC_USDT")
            val n = p.getInt("n")
            val got = Q2Engine.btcBear(btc.c.copyOf(n))
            assertNotNull(got)
            assertEquals("BTC bear, кластер ${p.getString("cluster")}, n=$n", p.getBoolean("bear"), got)
            if (got == true) bears++
        }
        assertEquals(480, pts.length())
        assertTrue("точок із ведмежим режимом: $bears", bears >= 100)
    }

    /** Режим BTC у порту = `detectBtcContext(...).bear` із AiBrainEngine застосунку на тих самих 209 закритих барах. */
    @Test
    fun btcRegimeEqualsAppDetectBtcContext() {
        val ctx = object : Context() {
            override fun getFilesDir(): java.io.File = java.io.File(".")
            override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = throw UnsupportedOperationException()
        }
        val engine = AiBrainEngine(ctx)
        val m = AiBrainEngine::class.java.getDeclaredMethod("detectBtcContext", List::class.java).also { it.isAccessible = true }
        var checked = 0
        var bears = 0
        var bulls = 0
        for (cl in listOf("A", "B", "C", "D")) {
            val btc = Q2Fixture.series.getValue(cl).getValue("BTC_USDT")
            var end = Q2Engine.W1
            while (end <= btc.size) {
                val candles = (end - Q2Engine.W1 until end).map {
                    Candle(btc.t[it] * 1000L, btc.o[it], btc.h[it], btc.l[it], btc.c[it], btc.amt[it])
                }
                val ctxObj = m.invoke(engine, candles)!!
                val appBear = ctxObj.javaClass.getDeclaredMethod("getBear").also { it.isAccessible = true }.invoke(ctxObj) as Boolean
                val appBull = ctxObj.javaClass.getDeclaredMethod("getBull").also { it.isAccessible = true }.invoke(ctxObj) as Boolean
                assertEquals("кластер $cl, кінець вікна $end", appBear, Q2Engine.btcBear(btc.c.copyOfRange(end - Q2Engine.W1, end)))
                if (appBear) bears++
                if (appBull) bulls++
                checked++
                end += 37
            }
        }
        assertTrue("перевірено вікон: $checked", checked > 150)
        assertTrue("було й ведмежих ($bears), й бичачих ($bulls) вікон", bears > 20 && bulls > 20)
    }

    // ------------------------------------------------------------------ планувальник на реальних даних
    private class FixtureSource(val cluster: String) : Q2DataSource {
        var calls = 0
        override fun hourly(mexcSymbol: String, startSec: Long, endSec: Long): Q2Series? {
            calls++
            val a = Q2Fixture.series.getValue(cluster)[mexcSymbol] ?: return Q2Series.EMPTY
            return a.window(startSec, endSec + 1L)   // MEXC віддає кінець діапазону включно
        }
    }

    private fun tickersAt(cluster: String, nowSec: Long): List<Q2Ticker> {
        val hn = Math.floorDiv(nowSec, 3600L) * 3600L
        val out = ArrayList<Q2Ticker>()
        for ((sym, a) in Q2Fixture.series.getValue(cluster)) {
            val w = a.window(hn - 24 * 3600L, hn)
            if (w.size > 0) out.add(Q2Ticker(sym, w.amt.sum(), w.c[w.size - 1]))
        }
        return out
    }

    @Test
    fun schedulerReproducesPythonScanOnRealData() {
        val scans = exp.getJSONArray("scan")
        var full = 0
        var incomplete = 0
        var tooEarly = 0
        var tooLate = 0
        for (i in 0 until scans.length()) {
            val e = scans.getJSONObject(i)
            val now = e.getLong("now")
            val cl = e.getString("cluster")
            val boundary = Math.floorDiv(now, 14400L) * 14400L
            val off = now - boundary
            val src = FixtureSource(cl)
            val sch = Q2Scanner(src)
            val res = sch.scanIfDue(now, tickersAt(cl, now))
            val label = "[$cl now=$now +${off}s]"
            when {
                off < Q2Engine.SCAN_DELAY_SEC -> {
                    assertNull("$label: до затримки скану результату немає", res)
                    assertEquals("$label: жодного запиту", 0, src.calls)
                    tooEarly++
                }
                off > (Q2Engine.MAX_AGE_H * 3600).toLong() -> {
                    assertNotNull(res)
                    assertEquals("$label", Q2Status.LATE, res!!.status)
                    assertEquals("$label: свічку позначено виконаною", boundary - 14400L, sch.lastDoneBar())
                    assertEquals("$label: жодного запиту", 0, src.calls)
                    tooLate++
                }
                else -> {
                    assertNotNull("$label: результат", res)
                    val btcWin = Q2Fixture.dataAt(cl, now).getValue("BTC_USDT").closedOnly(now)
                    val btcAgg = Q2Engine.agg4(btcWin)
                    val btcLast = btcAgg.t[btcAgg.t.size - 1]
                    if (btcLast == boundary - 14400L) {
                        compareScan(e, res!!, Q2Engine.MAX_AGE_H, label)
                        assertEquals("$label: барі", boundary - 14400L, res.barOpenSec)
                        assertEquals("$label: свічку позначено виконаною", boundary - 14400L, sch.lastDoneBar())
                        assertNull("$label: повторний виклик у ту саму 4H нічого не робить", sch.scanIfDue(now + 60, tickersAt(cl, now)))
                        full++
                    } else {
                        // у BTC бракує годин у щойно закритій 4H-свічці (діра в даних) — скан не завершується і не торгує
                        assertEquals("$label", Q2Status.INCOMPLETE, res!!.status)
                        assertTrue("$label: сигналів немає", res.signals.isEmpty())
                        assertEquals("$label: свічку не позначено виконаною", 0L, sch.lastDoneBar())
                        incomplete++
                    }
                }
            }
        }
        assertTrue("повних сканів: $full", full >= 150)
        assertTrue("до затримки: $tooEarly, запізнілих: $tooLate, неповних: $incomplete", tooEarly >= 3 && tooLate >= 50)
        assertTrue("неповних (діра BTC): $incomplete", incomplete in 1..6)
    }

    // ------------------------------------------------------------------ розбір відповіді біржі
    @Test
    fun klineParserMatchesPythonOnRealMexcResponses() {
        for (n in listOf("kline_btc", "kline_pepe")) {
            val raw = Q2Fixture.text("$n.json")
            val e = JSONObject(Q2Fixture.text("${n}_expected.json"))
            val s = Q2Json.parseHourly(raw)
            assertNotNull("$n: розбір", s)
            val t = e.getJSONArray("t")
            assertEquals("$n: кількість свічок", t.length(), s!!.size)
            assertTrue("$n: є свічки", s.size >= 30)
            for (i in 0 until t.length()) {
                assertEquals("$n[$i] час", t.getLong(i), s.t[i])
                assertEquals("$n[$i] open", e.getJSONArray("o").getDouble(i), s.o[i], 0.0)
                assertEquals("$n[$i] high", e.getJSONArray("h").getDouble(i), s.h[i], 0.0)
                assertEquals("$n[$i] low", e.getJSONArray("l").getDouble(i), s.l[i], 0.0)
                assertEquals("$n[$i] close", e.getJSONArray("c").getDouble(i), s.c[i], 0.0)
                assertEquals("$n[$i] amount", e.getJSONArray("amt").getDouble(i), s.amt[i], 0.0)
            }
            for (i in 1 until s.size) assertEquals("$n: крок рівно 1 година", 3600L, s.t[i] - s.t[i - 1])
            // остання свічка у відповіді — поточна, ще не закрита: closedOnly її відкидає
            val last = s.t[s.size - 1]
            assertEquals(s.size - 1, s.closedOnly(last + 10).size)
            assertEquals(s.size, s.closedOnly(last + 3600).size)
        }
    }

    @Test
    fun realKlineResponsesHaveExpectedShape() {
        // сторожовий тест формату біржі: якщо MEXC змінить поля, розбірник має впасти тут, а не в роботі
        val d = JSONObject(Q2Fixture.text("kline_btc.json"))
        assertTrue(d.getBoolean("success"))
        val data = d.getJSONObject("data")
        for (k in listOf("time", "open", "high", "low", "close", "amount")) assertTrue("поле $k", data.has(k))
        assertFalse(Q2Json.parseHourly("{\"success\":false}") != null)
    }
}
