"""Програма в циклі: справжній код служби (сканер, вхід, трейлінг, вихід, депозит, правило Споту) проходить роки
історії зі штучним годинником. Результат порівнюється з sim.c угода за угодою.

1) python3 prepare.py <папка проєкту> <нова порожня папка>
2) у новій папці (потрібні ANDROID_HOME та інтернет для Robolectric):
   gradle :app:testReleaseUnitTest --tests '*AppInLoopTest*' -Dh0=447072 -Dh1=499656 -Dbin=/шлях/real.bin -Dailout=/папка/для/csv
   (-Ddecl=false: без правил для довгого спаду, тобто v28.15; ще й -Dcalm=false -Dnstop=false: без двох правил v28.14)
3) у файлах ail_trades.csv, ail_spot.csv, ail_eq.csv угоди, цикли Споту та капітал по місяцях."""
import glob, os, shutil, sys
P, N = (os.path.abspath(a) for a in sys.argv[1:3])
shutil.copytree(P, N, dirs_exist_ok=True, ignore=shutil.ignore_patterns('build', '.git', '.gradle', 'backtest'))
shutil.copy(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'AppInLoopTest.kt'), N + '/app/src/test/java/com/mexcai/trader/')
D = N + '/app/src/main/java/com/mexcai/trader/'
for f in glob.glob(D + '*.kt'):
    s = open(f, encoding='utf-8').read().replace('System.currentTimeMillis()', 'E2eClock.now()')
    open(f, 'w', encoding='utf-8').write(s)
open(D+'E2eClock.kt','w').write('''package com.mexcai.trader
object E2eClock {
    @Volatile var ms = 0L
    @Volatile var klines: ((String, String, Int) -> List<Candle>)? = null
    @Volatile var tickers: Map<String, TickerSnapshot> = emptyMap()
    @Volatile var funding: ((String, Long, Long) -> List<Pair<Long, Double>>)? = null
    val inline: java.util.concurrent.ExecutorService = object : java.util.concurrent.AbstractExecutorService() {
        override fun execute(r: Runnable) = r.run()
        override fun shutdown() = Unit
        override fun shutdownNow(): MutableList<Runnable> = mutableListOf()
        override fun isShutdown() = false
        override fun isTerminated() = false
        override fun awaitTermination(t: Long, u: java.util.concurrent.TimeUnit) = true
    }
    fun now(): Long = if (ms > 0L) ms else java.lang.System.currentTimeMillis()
}
''')
def edit(n, pairs):
    p=D+n; s=open(p).read()
    for a,b,k in pairs:
        assert s.count(a)==k,(n,s.count(a),a[:100]); s=s.replace(a,b)
    open(p,'w').write(s)
edit('PrefsManager.kt',[('Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(Calendar.YEAR)','Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = E2eClock.now() }.get(Calendar.YEAR)',1)])
edit('AppRuntime.kt',[('val ioExecutor: ExecutorService = Executors.newFixedThreadPool(4)','val ioExecutor: ExecutorService = E2eClock.inline',1),('java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).get(java.util.Calendar.YEAR)','java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply { timeInMillis = E2eClock.now() }.get(java.util.Calendar.YEAR)',1)])
edit('MarketApiClient.kt',[
('''        val cacheKey = "${ex}_${normSym}_${interval}_${limit}"
''','''        E2eClock.klines?.let { return it(normSym, interval, limit) }
        val cacheKey = "${ex}_${normSym}_${interval}_${limit}"
''',1),
('''    fun fetchAllTickers(exchange: String = AppRuntime.activeExchange()): Map<String, TickerSnapshot> {
''','''    fun fetchAllTickers(exchange: String = AppRuntime.activeExchange()): Map<String, TickerSnapshot> {
        if (E2eClock.ms > 0L) return E2eClock.tickers
''',1),
('''    fun fetchOiDelta1hPct(symbol: String, exchange: String = AppRuntime.activeExchange()): Double {
''','''    fun fetchOiDelta1hPct(symbol: String, exchange: String = AppRuntime.activeExchange()): Double {
        if (E2eClock.ms > 0L) return 0.0
''',1),
('''        if (toMs <= fromMs) return emptyList()
''','''        if (toMs <= fromMs) return emptyList()
        E2eClock.funding?.let { return it(symbol, fromMs, toMs) }
''',1),
('''    fun syncMexcTradFiCatalog(force: Boolean = false): Int {
''','''    fun syncMexcTradFiCatalog(force: Boolean = false): Int {
        if (E2eClock.ms > 0L) return 0
''',1),
('''allowFallback: Boolean = true): OrderBookSnapshot {
''','''allowFallback: Boolean = true): OrderBookSnapshot {
        if (E2eClock.ms > 0L) return OrderBookSnapshot()
''',1),
('''allowFallback: Boolean = true): TickerSnapshot? {
''','''allowFallback: Boolean = true): TickerSnapshot? {
        if (E2eClock.ms > 0L) return null
''',1)])
edit('SignalJournal.kt',[('''    private fun persistAllLocked() {
''','''    private fun persistAllLocked() {
        if (E2eClock.ms > 0L) return
''',1)])
edit('MonitorService.kt',[('                                delay(10L)\n','                                if (E2eClock.ms == 0L) delay(10L)\n',1),
('''    override fun onBind(intent: Intent?): IBinder? = null
''','''    override fun onBind(intent: Intent?): IBinder? = null
    fun e2eScan() = kotlinx.coroutines.runBlocking { runSingleMarketScan() }
    fun e2eHouse() = runLowPowerHousekeeping(false)
    fun e2eTicks(b: List<TickerSnapshot>) = handleWsTickers(b)
''',1)])

g = N + '/app/build.gradle.kts'
s = open(g, encoding='utf-8').read()
s = s.replace('        unitTests.isReturnDefaultValues = true\n', """        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        unitTests.all {
            it.testLogging.showStandardStreams = true
            it.maxHeapSize = "3500m"
            for (k in listOf("h0", "h1", "ailout", "bin", "skip", "dbg", "dsym", "fund", "calm", "nstop", "decl")) System.getProperty(k)?.let { v -> it.systemProperty(k, v) }
        }
""")
s = s.replace('    testImplementation("junit:junit:4.13.2")', '    testImplementation("junit:junit:4.13.2")\n    testImplementation("org.robolectric:robolectric:4.13")')
open(g, 'w', encoding='utf-8').write(s)
print('Готово:', N)
