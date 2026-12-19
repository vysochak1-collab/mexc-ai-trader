package com.mexcai.trader

import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Q2* — довгий пробій 4H на найліквідніших монетах.
 *
 * Порт `scanner/q2_scanner.py` з репозиторію mexc-futures-lab: ті самі формули, ті самі пороги.
 * Файл не залежить від Android, тому ядро перевіряється на JVM проти Python-сканера на історичних даних.
 *
 * Правила (усі умови — на ЗАКРИТІЙ 4H-свічці, що складена з рівно чотирьох поспіль 1H-свічок, межі 00/04/08… UTC):
 *   1) монета в топ-10 за 30-денним середнім добовим оборотом (UTC-доби [D-30, D-1], відоме на початок доби D);
 *   2) close(4H) > max(high) попередніх 42 4H-свічок;  close(4H) > EMA50(4H);
 *   3) z-оцінка обороту 4H-свічки ≥ 1.0 (середнє та σ попередніх 42 свічок, σ з ddof=0);  потрібно ≥ 211 4H-свічок історії;
 *   4) оборот за 24 години ≥ $2 млн;  5) BTC НЕ «ведмежий» (1H: close < EMA200 і close < EMA50, вікно 209 свічок).
 * Вхід — ринковий одразу після закриття 4H. Початковий стоп = ціна × 0.9992 × (1 − d), d = clip(1.45 × ATR14(4H) / close, 1.3 %, 3.6 %).
 * Супровід і вихід за часом виконує існуючий трейлінг застосунку (2.6 × ATR14 на 1H, лише вгору, 240 год).
 *
 * Це результат історичного тесту, а не прогноз прибутку.
 */

/** Закриті 1H-свічки одного контракту MEXC. Час — секунди epoch UTC (початок свічки), amt — оборот у USDT (поле `amount`). */
class Q2Series(
    val t: LongArray,
    val o: DoubleArray,
    val h: DoubleArray,
    val l: DoubleArray,
    val c: DoubleArray,
    val amt: DoubleArray
) {
    init {
        require(o.size == t.size && h.size == t.size && l.size == t.size && c.size == t.size && amt.size == t.size) {
            "Q2Series: масиви різної довжини"
        }
    }

    val size: Int get() = t.size

    /** Лише закриті свічки (t + 3600 ≤ now), як closed_only у Python-сканері. */
    fun closedOnly(nowSec: Long): Q2Series {
        var keep = 0
        for (x in t) if (x + 3600L <= nowSec) keep++
        if (keep == t.size) return this
        val idx = IntArray(keep)
        var j = 0
        for (i in t.indices) if (t[i] + 3600L <= nowSec) idx[j++] = i
        return pick(idx)
    }

    /** Свічки з часом у [fromSec, toSec). */
    fun window(fromSec: Long, toSec: Long): Q2Series {
        var keep = 0
        for (x in t) if (x >= fromSec && x < toSec) keep++
        if (keep == t.size) return this
        val idx = IntArray(keep)
        var j = 0
        for (i in t.indices) if (t[i] >= fromSec && t[i] < toSec) idx[j++] = i
        return pick(idx)
    }

    private fun pick(idx: IntArray): Q2Series = Q2Series(
        LongArray(idx.size) { t[idx[it]] },
        DoubleArray(idx.size) { o[idx[it]] },
        DoubleArray(idx.size) { h[idx[it]] },
        DoubleArray(idx.size) { l[idx[it]] },
        DoubleArray(idx.size) { c[idx[it]] },
        DoubleArray(idx.size) { amt[idx[it]] }
    )

    companion object {
        val EMPTY = Q2Series(LongArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0), DoubleArray(0))

        /** rows: час → [open, high, low, close, amount], вже впорядковано за часом. */
        fun fromRows(rows: java.util.SortedMap<Long, DoubleArray>): Q2Series {
            val n = rows.size
            val t = LongArray(n); val o = DoubleArray(n); val h = DoubleArray(n)
            val l = DoubleArray(n); val c = DoubleArray(n); val a = DoubleArray(n)
            var i = 0
            for ((k, v) in rows) {
                t[i] = k; o[i] = v[0]; h[i] = v[1]; l[i] = v[2]; c[i] = v[3]; a[i] = v[4]; i++
            }
            return Q2Series(t, o, h, l, c, a)
        }
    }
}

/** Рядок тікера MEXC: символ у форматі "SOL_USDT", оборот за 24 год у USDT (amount24) і остання ціна. */
data class Q2Ticker(val mexcSymbol: String, val amount24: Double, val lastPrice: Double = 0.0)

/** 4H-свічки, складені з 1H (лише повні групи з чотирьох поспіль годин). `end` — індекс останньої 1H-свічки групи. */
class Q2Agg4(
    val t: LongArray, val o: DoubleArray, val h: DoubleArray, val l: DoubleArray, val c: DoubleArray,
    val tv: DoubleArray, val end: IntArray
)

/** Результат розрахунку по монеті: булеві сигнали та допоміжні масиви по кожній 4H-свічці. */
class Q2CoinSignals(
    val agg: Q2Agg4,
    val sig: BooleanArray,
    val dist: DoubleArray,
    val vz: DoubleArray,
    val atr4: DoubleArray,
    val e50: DoubleArray,
    val hiN: DoubleArray
)

/** Знайдений сигнал Q2* (ціни ще не прив'язані до живої ціни; ref = закриття останньої закритої 1H-свічки). */
data class Q2Signal(
    val mexcSymbol: String,
    val bar4hOpenSec: Long,
    val ageHours: Double,
    val refPrice: Double,
    val dist: Double,
    val stopPrice: Double,
    val vz: Double,
    val turn24: Double,
    val atr4: Double,
    val r30: Double,
    val rank: Int
)

enum class Q2Status { OK, NO_BTC, INCOMPLETE, LATE, GAVE_UP }

class Q2ScanResult(
    val nowSec: Long,
    val status: Q2Status,
    /** Час відкриття 4H-свічки, для якої запускали скан (UTC, сек); 0 — невідомо. */
    val barOpenSec: Long,
    /** null — недостатньо історії BTC для режиму. */
    val btcBear: Boolean?,
    val top: List<String>,
    val signals: List<Q2Signal>,
    /** Монети, у яких сигнал був, але свічка закрилась давніше за MAX_AGE_H (не торгуємо). */
    val lateSkipped: List<String>,
    /** Коротка нотатка українською для рядка статусу. */
    val note: String,
    /** Час відкриття останньої повної 4H-свічки BTC (0 — немає). Скан вважається повним, лише коли він дорівнює barOpenSec. */
    val btcLast4hOpenSec: Long = 0L
)

object Q2Engine {
    const val ENGINE_ID = "Q2_LONG_BO"
    const val K_TOP = 10
    const val N_DON = 42
    const val VZ_MIN = 1.0
    const val MIN_TURN24_USD = 2_000_000.0
    const val W1 = 209
    const val CAND_LIMIT = 60
    /** Монету відкидаємо, якщо закритих 1H-свічок за вікно не більше 300 (як у Python: len > 300). */
    const val MIN_BARS = 300
    const val DAYS = 70
    const val ATR_MULT = 1.45
    const val DIST_MIN = 0.013
    const val DIST_MAX = 0.036
    const val STOP_SLIP = 0.9992
    /** Сигнал старший за стільки годин після закриття 4H не торгуємо: у тесті вхід був у перші хвилини. */
    const val MAX_AGE_H = 1.5
    /** Не раніше ніж через стільки секунд після закриття 4H: дочекатися остаточних даних останньої 1H-свічки. */
    const val SCAN_DELAY_SEC = 45L
    const val RETRY_SEC = 240L
    const val MAX_ATTEMPTS = 8
    const val BTC = "BTC_USDT"

    /** Історичні показники (logs/04_q2_new_data.txt, сценарії market_normal / market_stress). */
    const val HIST_WIN_RATE = 0.38
    const val HIST_AVG_R = 0.22

    /** 241 монета тестового набору: ранжування топ-10 ведеться лише серед них. */
    val UNIVERSE: Set<String> = (
        "1INCH AAVE ACH ADA AEVO AGLD AIXBT AKT ALGO ALICE ALPHA ANKR APE API3 APT ARB ARKM ARK ARPA AR " +
        "ASR ASTER ASTR ATA ATOM AVAX AXS BAND BARD BAR BASED BAT BCH BEL BIGTIME BLESS BLUR BNB BNT BOME " +
        "BRETT BR BSW BTC BTW C98 CAKE CELO CELR CFG CFX CHR CHZ CITY CKB CLO COMP COTI CRO CRV CTSI CVC " +
        "CVX CYBER DENT DODO DOGE DOT DUSK DYDX DYM EDEN EDGE EDU EGLD EIGEN ENA ENJ ENS EOS ETC ETHFI " +
        "ETH EVAA FARTCOIN FET FF FIGHT FILECOIN FIS FLOKI FLOW FRAX GALA GHST GMT GMX GRASS GRT GTC HBAR " +
        "HNT HOOK HOT HYPE ICNT ICP ID IMX INIT INJ IOST IOTA IOTX IO JASMY JELLYJELLY JOE JTO JUP KAS " +
        "KAVA KNC KSM LDO LINK LIT LPT LQTY LSK LTC LUNC MAGIC MANA MANTA MASK MAV MEW MINA MOVR MTL " +
        "MUBARAK NEAR NEO NKN NMR NOT OGN OG OMG ONDO ONE ONT OP ORDI O PENDLE PEOPLE PEPE PHB PIEVERSE " +
        "PI POLYX PONS POPCAT POWER PUMPFUN PYTH QNT QTUM RARE RAY RDNT RENDER RIVER RLC ROSE RSR RUNE " +
        "RVN SAND SC SEI SFP SHIB SKL SKY SLP SNX SOL SPELL SPX SSV STEEM STRK STX SUI SUN SUPER SUSHI " +
        "SXP SYS S TAO THETA TIA TLM TRB TRUMPOFFICIAL TRU TRX TURBO TWT UMA UNI USELESS USTC VET VIRTUAL " +
        "VTHO VVV WIF WLD WLFI WOO W XCH XLM XPL XRP XTZ XVG XVS YFI YGG ZEC ZEN ZIL ZKSYNC ZRO ZRX"
        ).split(' ').filter { it.isNotEmpty() }.toHashSet()

    /** Стейблкоїни та золото: у дослідження не входили. */
    val STABLE: Set<String> = setOf("USDC_USDT", "USD1_USDT", "USDE_USDT", "USDGO_USDT", "FDUSD_USDT", "TUSD_USDT", "DAI_USDT", "USDD_USDT", "USDP_USDT", "PAXG_USDT")

    // ------------------------------------------------------------------ індикатори

    fun emaGlobal(c: DoubleArray, k: Double): DoubleArray {
        val e = DoubleArray(c.size)
        if (c.isEmpty()) return e
        e[0] = c[0]
        for (i in 1 until c.size) e[i] = k * c[i] + (1 - k) * e[i - 1]
        return e
    }

    fun wilder(x: DoubleArray, n: Int = 14): DoubleArray {
        val a = 1.0 / n
        val y = DoubleArray(x.size)
        if (x.isEmpty()) return y
        y[0] = x[0]
        for (i in 1 until x.size) y[i] = a * x[i] + (1 - a) * y[i - 1]
        return y
    }

    fun atrWilder(h: DoubleArray, l: DoubleArray, c: DoubleArray, n: Int = 14): DoubleArray {
        val tr = DoubleArray(c.size)
        for (i in c.indices) {
            val pc = if (i == 0) c[0] else c[i - 1]
            tr[i] = max(h[i] - l[i], max(abs(h[i] - pc), abs(l[i] - pc)))
        }
        return wilder(tr, n)
    }

    /** EMA, засіяна закриттям closes[from], до останньої свічки включно (як calcEma у застосунку на вікні). */
    fun emaFrom(closes: DoubleArray, from: Int, period: Int): Double {
        val k = 2.0 / (period + 1).toDouble()
        var ema = closes[from]
        for (i in from + 1 until closes.size) ema = closes[i] * k + ema * (1.0 - k)
        return ema
    }

    /**
     * BTC «ведмежий»: закриття нижче EMA200 і EMA50 на останній закритій 1H-свічці; EMA засіяні першим закриттям
     * вікна з W1 = 209 свічок — те саме, що `detectBtcContext(...).bear` у застосунку на 209 закритих барах.
     * null — історії менше 209 закритих свічок (режим невідомий).
     */
    fun btcBear(closes: DoubleArray): Boolean? {
        val n = closes.size
        if (n < W1) return null
        val from = n - W1
        val c = closes[n - 1]
        val e50 = emaFrom(closes, from, 50)
        val e200 = emaFrom(closes, from, 200)
        return c < e200 && c < e50
    }

    // ------------------------------------------------------------------ 4H з 1H та сигнали

    fun agg4(s: Q2Series): Q2Agg4 {
        val n = s.size
        val ts = ArrayList<Long>(); val os = ArrayList<Double>(); val hs = ArrayList<Double>(); val ls = ArrayList<Double>()
        val cs = ArrayList<Double>(); val tvs = ArrayList<Double>(); val ends = ArrayList<Int>()
        var st = 0
        while (st < n) {
            val g = Math.floorDiv(s.t[st], 14400L)
            var en = st
            while (en + 1 < n && Math.floorDiv(s.t[en + 1], 14400L) == g) en++
            if (en - st + 1 == 4 && s.t[en] - s.t[st] == 3L * 3600L) {
                var hi = s.h[st]; var lo = s.l[st]; var tv = 0.0
                for (i in st..en) { hi = max(hi, s.h[i]); lo = min(lo, s.l[i]); tv += s.amt[i] }
                ts.add(s.t[st]); os.add(s.o[st]); hs.add(hi); ls.add(lo); cs.add(s.c[en]); tvs.add(tv); ends.add(en)
            }
            st = en + 1
        }
        return Q2Agg4(
            ts.toLongArray(), os.toDoubleArray(), hs.toDoubleArray(), ls.toDoubleArray(), cs.toDoubleArray(),
            tvs.toDoubleArray(), ends.toIntArray()
        )
    }

    /** Сигнали по всіх 4H-свічках монети (як signals_coin у Python). */
    fun signalsCoin(s: Q2Series, n: Int = N_DON, vzMin: Double = VZ_MIN): Q2CoinSignals {
        val r = agg4(s)
        val m = r.t.size
        val atr = atrWilder(r.h, r.l, r.c, 14)
        val e50 = emaGlobal(r.c, 2.0 / 51)
        val hiN = DoubleArray(m) { Double.NaN }
        val vz = DoubleArray(m) { Double.NaN }
        for (i in n until m) {
            var mx = Double.NEGATIVE_INFINITY
            var sum = 0.0
            for (j in i - n until i) { mx = max(mx, r.h[j]); sum += r.tv[j] }
            val mean = sum / n
            var ss = 0.0
            for (j in i - n until i) { val d = r.tv[j] - mean; ss += d * d }
            val sd = sqrt(ss / n)
            hiN[i] = mx
            vz[i] = (r.tv[i] - mean) / max(sd, 1e-9)
        }
        val sig = BooleanArray(m)
        val dist = DoubleArray(m)
        for (i in 0 until m) {
            sig[i] = i >= 210 && !hiN[i].isNaN() && r.c[i] > hiN[i] && r.c[i] > e50[i] && vz[i] >= vzMin
            dist[i] = (ATR_MULT * atr[i] / r.c[i]).coerceIn(DIST_MIN, DIST_MAX)
        }
        return Q2CoinSignals(r, sig, dist, vz, atr, e50, hiN)
    }

    /** 24-годинний оборот на кожній 1H-свічці (години без даних = 0), як turn24_series у Python. */
    fun turn24Series(t: LongArray, amt: DoubleArray): DoubleArray {
        val n = t.size
        if (n == 0) return DoubleArray(0)
        val idx = IntArray(n) { ((t[it] - t[0]) / 3600L).toInt() }
        val len = idx[n - 1] + 1
        val dense = DoubleArray(len)
        for (i in 0 until n) dense[idx[i]] = amt[i]
        val cs = DoubleArray(len + 1)
        for (i in 0 until len) cs[i + 1] = cs[i] + dense[i]
        return DoubleArray(n) { i -> cs[idx[i] + 1] - cs[max(idx[i] - 23, 0)] }
    }

    // ------------------------------------------------------------------ ранжування за оборотом

    fun dailyTurnover(t: LongArray, amt: DoubleArray, day0: Long, nd: Int): DoubleArray {
        val out = DoubleArray(nd)
        for (i in t.indices) {
            val d = Math.floorDiv(t[i], 86400L) - day0
            if (d >= 0 && d < nd) out[d.toInt()] += amt[i]
        }
        return out
    }

    /** Колонка `today` матриці r30_matrix: 30-денне середнє (мін. 20 діб), відоме на початок доби `today`. */
    fun r30At(tvd: DoubleArray, today: Int): Double {
        val d = today - 1
        if (d < 0 || today > tvd.size - 1) return 0.0
        val cs = DoubleArray(tvd.size + 1)
        for (i in tvd.indices) cs[i + 1] = cs[i] + tvd[i]
        val lo = max(d - 29, 0)
        return if (d + 1 >= 20) (cs[d + 1] - cs[lo]) / min(30, d + 1) else 0.0
    }

    /** Кандидати: топ-60 за amount24 серед UNIVERSE (без стейблів), BTC додається примусово. Порядок = порядок Python. */
    fun selectCandidates(tickers: List<Q2Ticker>, extraExclude: (String) -> Boolean = { false }): List<String> {
        val ok = tickers.filter { x ->
            x.mexcSymbol.endsWith("_USDT") && x.mexcSymbol !in STABLE &&
                x.mexcSymbol.removeSuffix("_USDT") in UNIVERSE && !extraExclude(x.mexcSymbol)
        }
        val syms = ok.sortedByDescending { if (it.amount24.isNaN()) 0.0 else it.amount24 }
            .take(CAND_LIMIT).map { it.mexcSymbol }.toMutableList()
        if (BTC !in syms) syms.add(BTC)
        return syms
    }

    // ------------------------------------------------------------------ повний скан (як scan_live без мережі)

    /**
     * data: закриті/незакриті 1H-свічки кандидатів за ~70 діб (ключ — символ MEXC, порядок — порядок кандидатів).
     * Повертає топ-10 за оборотом, режим BTC та сигнали на ОСТАННІЙ повній 4H-свічці кожної монети.
     */
    fun scan(nowSec: Long, data: Map<String, Q2Series>, maxAgeH: Double = MAX_AGE_H, days: Int = DAYS): Q2ScanResult {
        val dayNow = Math.floorDiv(nowSec, 86400L)
        val day0 = dayNow - days - 1
        val nd = (dayNow - day0 + 1).toInt()
        val today = nd - 1
        val closed = LinkedHashMap<String, Q2Series>()
        for ((s, a) in data) {
            val b = a.closedOnly(nowSec)
            if (b.size > MIN_BARS) closed[s] = b
        }
        val btc = closed[BTC]
            ?: return Q2ScanResult(nowSec, Q2Status.NO_BTC, 0L, null, emptyList(), emptyList(), emptyList(), "немає свічок BTC")
        val btcAgg = agg4(btc)
        val btcLast4h = if (btcAgg.t.isNotEmpty()) btcAgg.t[btcAgg.t.size - 1] else 0L

        val names = closed.keys.toList()
        val r30 = DoubleArray(names.size) { i ->
            val s = closed.getValue(names[i])
            r30At(dailyTurnover(s.t, s.amt, day0, nd), today)
        }
        val order = names.indices.sortedByDescending { r30[it] }
        val topIdx = order.take(K_TOP).filter { r30[it] > 0.0 }
        val top = topIdx.map { names[it] }

        val bear = btcBear(btc.c)
            ?: return Q2ScanResult(nowSec, Q2Status.NO_BTC, 0L, null, top, emptyList(), emptyList(), "замало історії BTC для режиму", btcLast4h)
        if (bear) {
            return Q2ScanResult(nowSec, Q2Status.OK, 0L, true, top, emptyList(), emptyList(), "BTC ведмежий — лонги вимкнено", btcLast4h)
        }

        val found = ArrayList<Q2Signal>()
        val late = ArrayList<String>()
        for ((rank, i) in topIdx.withIndex()) {
            val s = names[i]
            val a = closed.getValue(s)
            val r = signalsCoin(a)
            val m = r.agg.t.size
            if (m == 0) continue
            val k = m - 1
            val last4End = r.agg.t[k] + 4L * 3600L
            val ageH = (nowSec - last4End) / 3600.0
            if (!r.sig[k]) continue
            val t24 = turn24Series(a.t, a.amt)[r.agg.end[k]]
            if (t24 < MIN_TURN24_USD) continue
            if (ageH > maxAgeH) { late.add(s); continue }
            val d = r.dist[k]
            val ref = a.c[a.size - 1]
            val stop = ref * STOP_SLIP * (1.0 - d)
            found.add(Q2Signal(s, r.agg.t[k], ageH, ref, d, stop, r.vz[k], t24, r.atr4[k], r30[i], rank + 1))
        }
        return Q2ScanResult(nowSec, Q2Status.OK, 0L, false, top, found, late, "", btcLast4h)
    }
}

/** Джерело 1H-даних: [startSec, endSec) у секундах. null — помилка мережі (спробувати пізніше). */
fun interface Q2DataSource {
    fun hourly(mexcSymbol: String, startSec: Long, endSec: Long): Q2Series?
}

/**
 * Планувальник «раз на закриту 4H-свічку». Безпечний до частих викликів (кожну хвилину): коли скан не потрібен, повертає null
 * без жодного запиту. Невдалі спроби повторює не частіше ніж раз на RETRY_SEC і не довше MAX_AGE_H після закриття 4H.
 */
class Q2Scanner(private val source: Q2DataSource) {
    private val lock = Any()
    private var doneBarSec = 0L
    private var attemptBarSec = 0L
    private var attempts = 0
    private var lastAttemptSec = 0L
    /** Серія та година (UTC, сек), у яку її завантажили: кеш з іншої години містить недозбірну свічку, його не використовуємо. */
    private class Cached(val hourSec: Long, val series: Q2Series)
    private val cache = HashMap<String, Cached>()

    /** Час відкриття 4H-свічки, яка щойно закрилась (її закриття = останній 4H-кордон перед now). */
    fun expectedBar(nowSec: Long): Long = Math.floorDiv(nowSec, 14400L) * 14400L - 14400L

    fun lastDoneBar(): Long = synchronized(lock) { doneBarSec }

    fun scanIfDue(nowSec: Long, tickers: List<Q2Ticker>, extraExclude: (String) -> Boolean = { false }): Q2ScanResult? =
        synchronized(lock) { scanLocked(nowSec, tickers, extraExclude) }

    private fun scanLocked(nowSec: Long, tickers: List<Q2Ticker>, extraExclude: (String) -> Boolean): Q2ScanResult? {
        val exp = expectedBar(nowSec)
        val boundary = exp + 14400L
        if (doneBarSec >= exp) return null
        if (nowSec < boundary + Q2Engine.SCAN_DELAY_SEC) return null
        if (nowSec - boundary > (Q2Engine.MAX_AGE_H * 3600.0).toLong()) {
            doneBarSec = exp
            cache.clear()
            return Q2ScanResult(nowSec, Q2Status.LATE, exp, null, emptyList(), emptyList(), emptyList(),
                "4H-свічка закрилась понад ${Q2Engine.MAX_AGE_H} год тому — пропущено")
        }
        if (attemptBarSec != exp) {
            attemptBarSec = exp; attempts = 0; lastAttemptSec = 0L; cache.clear()
        }
        if (attempts >= Q2Engine.MAX_ATTEMPTS) {
            doneBarSec = exp
            cache.clear()
            return Q2ScanResult(nowSec, Q2Status.GAVE_UP, exp, null, emptyList(), emptyList(), emptyList(),
                "забагато невдалих спроб — пропущено")
        }
        if (attempts > 0 && nowSec - lastAttemptSec < Q2Engine.RETRY_SEC) return null
        attempts++
        lastAttemptSec = nowSec

        val cands = Q2Engine.selectCandidates(tickers, extraExclude)
        if (cands.size < Q2Engine.K_TOP) {
            return Q2ScanResult(nowSec, Q2Status.INCOMPLETE, exp, null, emptyList(), emptyList(), emptyList(),
                "мало тікерів (${cands.size}) — повтор")
        }
        val hourNow = Math.floorDiv(nowSec, 3600L) * 3600L
        val startSec = hourNow - Q2Engine.DAYS * 86400L
        val endSec = hourNow + 3600L
        var failed = 0
        for (s in cands) {
            val have = cache[s]
            if (have != null && have.hourSec == hourNow && have.series.size > 0 &&
                have.series.t[have.series.size - 1] >= boundary - 3600L) continue
            val a = source.hourly(s, startSec, endSec)
            if (a == null) failed++ else cache[s] = Cached(hourNow, a)
        }
        if (failed > 0) {
            return Q2ScanResult(nowSec, Q2Status.INCOMPLETE, exp, null, emptyList(), emptyList(), emptyList(),
                "не отримано свічок для $failed монет — повтор")
        }
        val data = LinkedHashMap<String, Q2Series>()
        for (s in cands) cache[s]?.let { data[s] = it.series }
        val res = Q2Engine.scan(nowSec, data)
        if (res.status != Q2Status.OK || res.btcLast4hOpenSec != exp) {
            // BTC ще не має повної свічки, що щойно закрилась — дані запізнюються; повторимо (застарілі серії докачаються)
            return Q2ScanResult(nowSec, Q2Status.INCOMPLETE, exp, res.btcBear, res.top, emptyList(), emptyList(),
                "дані 4H ще не оновились — повтор", res.btcLast4hOpenSec)
        }
        doneBarSec = exp
        cache.clear()
        return Q2ScanResult(res.nowSec, res.status, exp, res.btcBear, res.top, res.signals, res.lateSkipped, res.note, res.btcLast4hOpenSec)
    }
}

/** Розбір відповіді MEXC contract/kline (interval=Min60): масиви time/open/high/low/close/amount. */
object Q2Json {
    /** null — відповідь не success або не розбирається. Порожній результат — даних немає. */
    fun parseHourly(raw: String): Q2Series? {
        try {
            val root = JSONObject(raw)
            if (!root.optBoolean("success", false)) return null
            val data = root.optJSONObject("data") ?: return Q2Series.EMPTY
            val times = data.optJSONArray("time") ?: return Q2Series.EMPTY
            val opens = data.optJSONArray("open") ?: return null
            val highs = data.optJSONArray("high") ?: return null
            val lows = data.optJSONArray("low") ?: return null
            val closes = data.optJSONArray("close") ?: return null
            val amounts = data.optJSONArray("amount")
            val n = times.length()
            if (opens.length() < n || highs.length() < n || lows.length() < n || closes.length() < n) return null
            val rows = java.util.TreeMap<Long, DoubleArray>()
            for (i in 0 until n) {
                var ts = times.getLong(i)
                if (ts > 100_000_000_000L) ts /= 1000L
                val amt = if (amounts != null && i < amounts.length()) amounts.optDouble(i, 0.0) else 0.0
                rows[ts] = doubleArrayOf(opens.getDouble(i), highs.getDouble(i), lows.getDouble(i), closes.getDouble(i), amt)
            }
            return Q2Series.fromRows(rows)
        } catch (_: Exception) {
            return null
        }
    }
}
