package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject
import java.util.zip.GZIPInputStream

/**
 * Еталонні дані з Python-сканера (scanner/q2_scanner.py): 4 вікна історичних 1H-свічок MEXC (16 монет) та результати
 * scan_core / signals_coin / btc_regime, пораховані з ТИХ САМИХ (округлених) свічок. Генератор — tools/android_fixtures.py у репозиторії mexc-futures-lab.
 */
object Q2Fixture {
    const val DAYS = 70

    private fun stream(name: String) = Q2Fixture::class.java.getResourceAsStream("/q2/$name") ?: error("немає ресурсу тестів q2/$name")

    fun text(name: String): String = stream(name).bufferedReader(Charsets.UTF_8).use { it.readText() }

    val expected: JSONObject by lazy { JSONObject(text("expected.json")) }

    /** Символи у порядку Python (SYMS): від нього залежить лише порядок вставки в мапу даних. */
    val symbols: List<String> by lazy { strings(expected.getJSONArray("symbols")) }

    fun strings(a: JSONArray): List<String> = List(a.length()) { a.getString(it) }

    /** кластер → (символ → серія 1H); у кожному кластері ~78 діб історії + 8 діб моментів «зараз». */
    val series: Map<String, Map<String, Q2Series>> by lazy {
        class Acc { val t = ArrayList<Long>(); val v = ArrayList<DoubleArray>() }
        val acc = LinkedHashMap<String, LinkedHashMap<String, Acc>>()
        GZIPInputStream(stream("candles.csv.gz")).bufferedReader(Charsets.UTF_8).use { r ->
            r.readLine() // заголовок
            while (true) {
                val line = r.readLine() ?: break
                val p = line.split(',')
                val a = acc.getOrPut(p[0]) { LinkedHashMap() }.getOrPut(p[1]) { Acc() }
                a.t.add(p[2].toLong())
                a.v.add(doubleArrayOf(p[3].toDouble(), p[4].toDouble(), p[5].toDouble(), p[6].toDouble(), p[7].toDouble()))
            }
        }
        val out = LinkedHashMap<String, Map<String, Q2Series>>()
        for ((cl, m) in acc) {
            val ordered = LinkedHashMap<String, Q2Series>()
            for (sym in symbols) {
                val a = m[sym] ?: continue
                val n = a.t.size
                for (i in 1 until n) require(a.t[i] > a.t[i - 1]) { "фікстура: час не зростає ($cl/$sym, рядок $i)" }
                ordered[sym] = Q2Series(
                    LongArray(n) { a.t[it] },
                    DoubleArray(n) { a.v[it][0] }, DoubleArray(n) { a.v[it][1] },
                    DoubleArray(n) { a.v[it][2] }, DoubleArray(n) { a.v[it][3] }, DoubleArray(n) { a.v[it][4] }
                )
            }
            out[cl] = ordered
        }
        out
    }

    /** Дані на момент now так, як їх бачить живий скан: вікно [година(now) − 70 діб, година(now) + 1 год). */
    fun dataAt(cluster: String, nowSec: Long): LinkedHashMap<String, Q2Series> {
        val hn = Math.floorDiv(nowSec, 3600L) * 3600L
        val out = LinkedHashMap<String, Q2Series>()
        for ((s, a) in series.getValue(cluster)) out[s] = a.window(hn - DAYS * 86400L, hn + 3600L)
        return out
    }

    /** Відносна похибка: |a − b| ≤ rel · max(|a|, |b|) (малі ціни PEPE тощо не маскуються абсолютним допуском). */
    fun close(expected: Double, actual: Double, rel: Double = 1e-9): Boolean {
        if (expected.isNaN() || actual.isNaN()) return expected.isNaN() && actual.isNaN()
        if (expected == actual) return true
        return Math.abs(expected - actual) <= rel * Math.max(Math.abs(expected), Math.abs(actual))
    }
}
