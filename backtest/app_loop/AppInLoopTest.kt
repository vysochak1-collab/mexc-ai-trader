package com.mexcai.trader
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteOrder
import java.nio.DoubleBuffer
import java.nio.channels.FileChannel
import java.util.Locale

/**
 * The real MonitorService, journal and capital code run through years of 1H history with a simulated clock.
 * Started by prepare.py in a copy of the project (needs Robolectric), never part of the app or of its CI tests.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AppInLoopTest {
    class Y(val name: String, val t0: Int, val n: Int, val b: DoubleBuffer, val fee: Double, val ft: DoubleArray, val fr: DoubleArray, val fc: DoubleArray) {
        val c1 = ArrayList<Candle>(); val c4 = ArrayList<Candle>(); val d1 = ArrayList<Candle>(); val tv = DoubleArray(n)
        fun v(k: Int, i: Int) = b.get(k * n + i)
    }
    private val H = 3_600_000L

    private fun load(path: String): List<Y> {
        val m = RandomAccessFile(path, "r").channel.let { it.map(FileChannel.MapMode.READ_ONLY, 0, it.size()) }.order(ByteOrder.LITTLE_ENDIAN)
        return (0 until m.getInt()).map {
            val nm = ByteArray(24); m.get(nm); val t0 = m.getInt(); val n = m.getInt(); val fm = m.getInt(); val fee = m.getDouble()
            val z = m.slice().order(ByteOrder.LITTLE_ENDIAN); z.limit(48 * n); m.position(m.position() + 48 * n)
            val y = Y(String(nm).trim { it <= ' ' }, t0, n, z.asDoubleBuffer(), fee, DoubleArray(fm) { m.getDouble() }, DoubleArray(fm) { m.getDouble() }, DoubleArray(fm) { m.getDouble() })
            var sum = 0.0
            for (i in 0 until n) { val q = y.v(5, i); if (!q.isNaN()) sum += q; if (i >= 24 && !y.v(5, i - 24).isNaN()) sum -= y.v(5, i - 24); y.tv[i] = sum }
            for ((st, l) in listOf(1 to y.c1, 4 to y.c4, 24 to y.d1)) {
                var cur = Int.MIN_VALUE; var o = 0.0; var h = 0.0; var lo = 0.0; var c = 0.0; var v = 0.0
                for (i in 0 until n) { if (y.v(3, i).isNaN()) continue; val k = (t0 + i) / st
                    if (k != cur) { if (cur != Int.MIN_VALUE) l.add(Candle(cur.toLong() * st * H, o, h, lo, c, v)); cur = k; o = y.v(0, i); h = -1e99; lo = 1e99; v = 0.0 }
                    h = maxOf(h, y.v(1, i)); lo = minOf(lo, y.v(2, i)); c = y.v(3, i); v += y.v(4, i) }
                if (cur != Int.MIN_VALUE) l.add(Candle(cur.toLong() * st * H, o, h, lo, c, v))
            }
            y
        }
    }

    @Test fun run() {
        val h0 = System.getProperty("h0")!!.toInt(); val h1 = System.getProperty("h1")!!.toInt(); val out = File(System.getProperty("ailout")!!)
        val ys = load(System.getProperty("bin")!!); val by = ys.associateBy { it.name }; println("AIL loaded ${ys.size}")
        var hNow = h0; val dbg = (System.getProperty("dbg") ?: "").split(",").mapNotNull { it.toIntOrNull() }.toSet()
        fun lower(l: List<Candle>, t: Long): Int { var a = 0; var b = l.size; while (a < b) { val m = (a + b) ushr 1; if (l[m].time < t) a = m + 1 else b = m }; return a }
        E2eClock.ms = h0 * H
        E2eClock.klines = { s, iv, lim ->
            val y = by[s]; val st = when (iv) { "1h" -> 1; "4h" -> 4; "1d" -> 24; else -> 0 }
            if (y == null || st == 0) emptyList() else {
                val l = if (st == 1) y.c1 else if (st == 4) y.c4 else y.d1; val start = (hNow / st).toLong() * st * H; val e = lower(l, start)
                val px = E2eClock.tickers[s]?.lastPrice
                if (px == null) l.subList(maxOf(0, e - lim), e).toList() else ArrayList<Candle>(lim).apply { addAll(l.subList(maxOf(0, e - lim + 1), e)); add(Candle(start, px, px, px, px, 0.0)) } // the last bar is still forming
            }
        }
        if (System.getProperty("fund") != "0") E2eClock.funding = { s, from, to -> val y = by[s]!!; y.ft.indices.filter { y.ft[it] * H > from && y.ft[it] * H <= to }.map { Pair((y.ft[it] * H).toLong(), y.fr[it]) } }
        val app = RuntimeEnvironment.getApplication(); AppRuntime.ensureInit(app)
        ExchangeConfig.updateMexcContractFees(ys.associate { it.name to 0.0 }, ys.associate { it.name to 0.0002 })
        AppRuntime.prefs.saveFromJson("""{"macroNewsGuardEnabled":false,"depositUsdt":1000,"spotSkipC4Count":${System.getProperty("skip") ?: "3"},"telegramEnabled":false,"nightAlarmEnabled":false,"c4CalmRiskEnabled":${System.getProperty("calm") ?: "true"},"nightStopsFrozen":${System.getProperty("nstop") ?: "true"},"declineRulesEnabled":${System.getProperty("decl") ?: "true"}}"""); AppRuntime.prefs.resetHwmToCurrentDeposit()
        AppRuntime.scannerRunning.set(true)
        val svc = Robolectric.buildService(MonitorService::class.java).create().get()
        val fi = IntArray(ys.size)
        fun tick(h: Int) {
            val now = E2eClock.ms; val m = HashMap<String, TickerSnapshot>(ys.size * 2)
            for ((k, y) in ys.withIndex()) { val i = h - y.t0; if (i < 1 || i >= y.n) continue; val o = y.v(0, i); if (o.isNaN()) continue
                while (fi[k] + 1 < y.ft.size && y.ft[fi[k] + 1] <= h) fi[k]++
                val has = y.ft.isNotEmpty() && y.ft[fi[k]] <= h; val p = if (i >= 24) y.v(0, i - 24) else Double.NaN
                m[y.name] = TickerSnapshot(y.name, y.name, o, if (has) y.fr[fi[k]] else 0.0, 0L, 0.0, y.tv[i - 1], if (p.isNaN()) 0.0 else (o / p - 1) * 100, if (has) y.fc[fi[k]].toInt().coerceIn(1, 24) else 8, now) }
            E2eClock.tickers = m; AppRuntime.replaceTickersAtomic(m)
        }
        val eq = out.resolve("ail_eq.csv").printWriter(); val cyc = out.resolve("ail_spot.csv").printWriter(); var lastMonth = ""; var spotOn = false; val t0 = java.lang.System.nanoTime()
        for (h in h0 until h1) {
            hNow = h; E2eClock.ms = h * H + 5_000L; tick(h)
            svc.e2eHouse()
            if (h % 4 == 0 || h % 4 == 1 || h % 6 == 0) {
                E2eClock.ms = h * H + 15_000L; val before = AppRuntime.journal.getOpenForTracking().map { it.id }.toSet()
                val cd0 = if (h in dbg) AppRuntime.journal.getOpenForTracking().joinToString(" ") { "${it.symbol}/${it.canonicalEngine().take(2)}/${it.createdAt / H}/be=${it.isInBreakeven()}" } else ""
                svc.e2eScan()
                if (h in dbg) { println("AILD $h ${AppRuntime.lastScanStatus}"); println("AILD    open: $cd0"); println("AILD    new: " + AppRuntime.journal.getOpenForTracking().filter { it.id !in before }.map { it.symbol }); println("AILD    cooldown: " + (System.getProperty("dsym") ?: "").split(",").filter { it.isNotBlank() && AppRuntime.journal.hasRecentSignal(it) } + " 24h=" + AppRuntime.journal.countFilledOrConfirmedLast24h(E2eClock.ms) + " dl=" + AppRuntime.journal.getDailyLossState(AppRuntime.prefs.load().depositUsdt, 4.0, 10.0, E2eClock.ms)) }
                for (s in AppRuntime.journal.getOpenForTracking()) if (s.id !in before) { val e = AppRuntime.validateUserEntry(s, s.makerEntryPrice); if (e != null) println("AIL refused ${s.symbol} $h $e") else AppRuntime.confirmUserEntry(s, s.makerEntryPrice) }
                val sb = AppRuntime.spotBarbell; if (sb.spotTriggerOn != spotOn) { spotOn = sb.spotTriggerOn; cyc.println("$h,${if (spotOn) 1 else 0},${sb.spotSkippedC4},${AppRuntime.prefs.getSpotHeld().joinToString("/")}") }
                E2eClock.ms = h * H + 80_000L; svc.e2eHouse()
            }
            E2eClock.ms = h * H + 1_800_000L
            for (s in AppRuntime.journal.getOpenForTracking()) {
                val y = by[s.symbol]!!; val i = h - y.t0
                if (i >= y.n - 1) { AppRuntime.confirmUserExit(s.id, y.v(3, y.n - 1)); continue }
                val o = y.v(0, i); if (o.isNaN()) continue; val hi = y.v(1, i); val lo = y.v(2, i); val c = y.v(3, i); val base = AppRuntime.getTicker(s.symbol)!!
                fun px(p: Double) { svc.e2eTicks(listOf(base.copy(lastPrice = p, priceTsMs = E2eClock.ms))) }
                val sl = s.effectiveSlPrice()
                if (s.direction == "LONG") { if (o <= sl) px(o) else if (lo <= sl) px(sl * (1 - 1e-10)) else { px(lo); px(hi); px(c) } }
                else if (o >= sl) px(o) else if (hi >= sl) px(sl * (1 + 1e-10)) else if (s.tpPrice > 0 && lo < s.tpPrice) px(if (o < s.tpPrice) o else s.tpPrice * (1 - 1e-10)) else { px(hi); px(lo); px(c) }
            }
            if (h % 24 == 0) { ShadowLooper.idleMainLooper(); val mk = AppRuntime.journal.getMonthlyProfitSummary().currentMonthKey
                if (mk != lastMonth) { lastMonth = mk; val s = AppRuntime.prefs.load(); eq.println(String.format(Locale.US, "%d,%s,%.2f,%.2f,%.2f", h, mk, s.depositUsdt, s.vaultUsdt, s.hwmDepositUsdt)); eq.flush()
                    println("AIL $mk dep=%.0f safe=%.0f trades=${AppRuntime.journal.size()} open=${AppRuntime.journal.getOpenForTracking().size} baton=${AppRuntime.spotBarbell.activeBaton} %.0fs".format(s.depositUsdt, s.vaultUsdt, (java.lang.System.nanoTime() - t0) / 1e9)) } }
        }
        out.resolve("ail_trades.csv").printWriter().use { w ->
            w.println("sym,eng,h0,h1,entry,exit,R,usd,sl,riskpct,status,note,fund,exact")
            for (r in AppRuntime.journal.getRecentSignals(100000).reversed()) w.println(String.format(Locale.US, "%s,%s,%d,%.3f,%.10g,%.10g,%.5f,%.4f,%.10g,%.4f,%s,%s,%.5f,%s", r.symbol, if (r.canonicalEngine() == "S1_SHORT") "S1" else "C4", r.createdAt / H, r.exitAt / H.toDouble(), r.userEntryPrice, r.exitPrice, r.pnlR, r.pnlUsdt, r.slPrice, r.riskPct, r.status, r.note.replace(',', ';'), r.accruedFundingPct, r.fundingExact))
        }
        val s = AppRuntime.prefs.load(); println("AIL END dep=${s.depositUsdt} safe=${s.vaultUsdt} trades=${AppRuntime.journal.size()} sec=${(java.lang.System.nanoTime() - t0) / 1e9}"); eq.close(); cyc.close(); E2eClock.ms = 0L
    }
}
