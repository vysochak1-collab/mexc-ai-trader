package com.mexcai.trader

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private var webView: WebView? = null
    private var pendingImportMerge = true
    private var chartLiveStream: ChartLiveStream? = null
    @Volatile private var chartTabVisible: Boolean = false
    @Volatile private var lastChartWsPushMs: Long = 0L
    @Volatile private var chartSymbol: String = ""

    /** The live price of the chart. v28.20: a stock contract exists on MEXC only, whatever exchange is chosen for the coins. */
    private fun streamChart(symbol: String) {
        val norm = symbol.uppercase(Locale.US).replace("_", "")
        val stock = AppRuntime.stocks.chartOf(norm) != null
        chartSymbol = norm
        // Bybit refuses the whole subscription of the scanner when it does not know one name in it
        AppRuntime.activeChartSymbol = if (stock && AppRuntime.activeExchange() != ExchangeConfig.MEXC) "" else norm
        chartLiveStream?.subscribe(norm, if (stock) ExchangeConfig.MEXC else AppRuntime.activeExchange(), onlyThere = stock)
    }

    /** v28.20: candles of a stock contract. The entry, the stop and the take the page draws from the "Акції" tab itself, so they are always the present ones. */
    private fun loadStockChart(stock: StockDesk.StockChart, norm: String, interval: String) {
        val minutes = when (interval) { "15m" -> 15; "4h" -> 240; "1d" -> 1_440; else -> 60 }
        val candles = AppRuntime.stocks.chartCandles(stock.symbol, minutes)
        val tick = AppRuntime.stocks.freshTick(stock.symbol)
        sendJsEvent("onChartData", JSONObject().apply {
            put("ok", candles.isNotEmpty())
            if (candles.isEmpty()) put("error", "MEXC не віддала свічки ${stock.ticker}")
            put("symbol", norm)
            put("interval", interval)
            put("stock", stock.symbol)
            put("ticker", stock.ticker)
            put("scale", stock.scale)
            put("candles", JSONArray().also { a -> candles.forEach { a.put(it.toJson()) } })
            put("livePrice", tick?.price ?: candles.lastOrNull()?.close ?: 0.0)
            put("change24hPct", (tick?.change24h ?: 0.0) * 100.0)
        }.toString())
    }

    private val stateListener: () -> Unit = {
        runOnUiThread { pushStateToJs() }
    }

    private val chartTickListener: (TickerSnapshot) -> Unit = { snap ->
        if (chartTabVisible && chartLiveStream?.isStreaming(snap.symbol) != true) {
            val now = System.currentTimeMillis()
            if (now - lastChartWsPushMs >= 180L) {
                lastChartWsPushMs = now
                pushLiveChartTick(snap.symbol, snap.lastPrice, snap.change24hPct, snap.fundingRate * 10000.0, now, "WS_BG")
            }
        }
    }

    private fun pushLiveChartTick(
        symbol: String,
        price: Double,
        change24hPct: Double?,
        fundingBps: Double?,
        tsMs: Long,
        source: String
    ) {
        val payload = JSONObject().apply {
            put("ok", true)
            put("symbol", symbol)
            put("livePrice", price)
            if (change24hPct != null) put("change24hPct", change24hPct)
            if (fundingBps != null) put("fundingBps", fundingBps)
            put("ts", tsMs)
            put("viaWs", true)
            put("source", source)
        }
        sendJsEvent("onLivePriceTick", payload.toString())
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val importPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        AppRuntime.ioExecutor.execute {
            try {
                val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                if (!raw.isNullOrBlank()) {
                    val msg = AppRuntime.importBackup(raw, pendingImportMerge)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                            pushStateToJs()
                        }
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this, "Помилка імпорту: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppRuntime.ensureInit(this)
        chartLiveStream = ChartLiveStream { sym, px, chg, fb, ts, src ->
            if (chartTabVisible && !isFinishing && !isDestroyed) {
                lastChartWsPushMs = ts
                pushLiveChartTick(sym, px, chg, fb, ts, src)
            }
        }

        requestInitialPermissions()

        val wv = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0E14"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.allowFileAccessFromFileURLs = false
            settings.allowUniversalAccessFromFileURLs = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString() ?: return true
                    return !u.startsWith("file:///android_asset/")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pushStateToJs()
                    openRequestedTab(intent)
                }
            }
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        }
        webView = wv
        setContentView(wv)
        wv.loadUrl("file:///android_asset/chart_ui.html")

        AppRuntime.listeners.add(stateListener)
        AppRuntime.chartTickListeners.add(chartTickListener)
        // v28.12: look for a new version when the app is opened, also when the scanner is off
        AppRuntime.ioExecutor.execute { AppRuntime.checkForUpdate(force = false) }
    }

    /** A notification of the "Акції" tab opens that tab, also when the app is already running. */
    private fun openRequestedTab(from: Intent?) {
        val tab = from?.getStringExtra(EXTRA_TAB) ?: return
        from.removeExtra(EXTRA_TAB)
        if (tab != "stocks") return
        try {
            webView?.evaluateJavascript("if(window.goTab){goTab('stocks');}", null)
        } catch (_: Exception) {
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        openRequestedTab(intent)
    }

    private fun requestInitialPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun pushStateToJs() {
        if (isFinishing || isDestroyed) return
        val wv = webView ?: return
        val json = AppRuntime.buildFullStateJson().toString()
        val escaped = JSONObject.quote(json)
        try {
            wv.evaluateJavascript("if(window.onAndroidState){window.onAndroidState($escaped);}", null)
        } catch (_: Exception) {
        }
    }

    private fun sendJsEvent(fnName: String, payloadJson: String) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            val wv = webView ?: return@runOnUiThread
            val escaped = JSONObject.quote(payloadJson)
            try {
                wv.evaluateJavascript("if(window.$fnName){window.$fnName($escaped);}", null)
            } catch (_: Exception) {
            }
        }
    }

    override fun onResume() {
        super.onResume()
        NightAlarm.stop(this)
        AppRuntime.ioExecutor.execute {
            AppRuntime.checkAndApplyMonthlyHwmCompound()
            AppRuntime.checkAndApplyAnnualVaultTransfer()
            AppRuntime.stocks.settle()
        }
        if (chartTabVisible && chartSymbol.isNotBlank()) streamChart(chartSymbol)
    }

    override fun onPause() {
        chartLiveStream?.stop()
        super.onPause()
    }

    override fun onDestroy() {
        chartTabVisible = false
        chartLiveStream?.shutdown()
        chartLiveStream = null
        AppRuntime.listeners.remove(stateListener)
        AppRuntime.chartTickListeners.remove(chartTickListener)
        webView?.let { wv ->
            try {
                wv.stopLoading()
                wv.removeJavascriptInterface("AndroidBridge")
                (wv.parent as? ViewGroup)?.removeView(wv)
                wv.destroy()
            } catch (_: Exception) {
            }
        }
        webView = null
        super.onDestroy()
    }

    inner class AndroidBridge {

        @JavascriptInterface
        fun getStateJson(): String = AppRuntime.buildFullStateJson().toString()

        @JavascriptInterface
        fun startScanner() {
            val intent = Intent(this@MainActivity, MonitorService::class.java).apply {
                action = MonitorService.ACTION_START
            }
            ContextCompat.startForegroundService(this@MainActivity, intent)
        }

        @JavascriptInterface
        fun stopScanner() {
            val intent = Intent(this@MainActivity, MonitorService::class.java).apply {
                action = MonitorService.ACTION_STOP
            }
            startService(intent)
        }

        @JavascriptInterface
        fun scanNow() {
            if (!AppRuntime.scannerRunning.get()) {
                startScanner()
            } else {
                val intent = Intent(this@MainActivity, MonitorService::class.java).apply {
                    action = MonitorService.ACTION_SCAN_NOW
                }
                startService(intent)
            }
        }

        @JavascriptInterface
        fun setExchange(exchangeCode: String) {
            val prevEx = AppRuntime.activeExchange()
            val updated = AppRuntime.updateExchange(exchangeCode)
            val changed = updated.exchange != prevEx
            val exName = ExchangeConfig.displayName(updated.exchange)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this@MainActivity,
                        "🏛 Біржа: $exName • Монети, WS-потік і віджет перемкнуто",
                        Toast.LENGTH_SHORT
                    ).show()
                    pushStateToJs()
                }
            }
            if (changed) {
                AppRuntime.ioExecutor.execute {
                    if (AppRuntime.scannerRunning.get()) {
                        try {
                            startService(Intent(this@MainActivity, MonitorService::class.java).apply {
                                action = MonitorService.ACTION_SWITCH_EXCHANGE
                            })
                        } catch (_: Exception) {}
                    }
                    if (chartTabVisible) streamChart(chartSymbol.ifBlank { "ETHUSDT" })
                }
            }
        }

        @JavascriptInterface
        fun setDeposit(amountUsdt: Double) {
            AppRuntime.ioExecutor.execute {
                val updated = AppRuntime.updateDeposit(amountUsdt)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val overCeiling = amountUsdt.isFinite() && amountUsdt > updated.depositUsdt + 0.01
                        Toast.makeText(
                            this@MainActivity,
                            "💵 Депозит: $${String.format(Locale.US, "%.2f", updated.depositUsdt)}" +
                                if (overCeiling) " (стеля). Решту перенесено у Сейф" else " • Плечі та позиції перераховано",
                            if (overCeiling) Toast.LENGTH_LONG else Toast.LENGTH_SHORT
                        ).show()
                        pushStateToJs()
                    }
                }
            }
        }

        /** Manual ceiling of the working deposit, 0 = no ceiling. Works at once. */
        @JavascriptInterface
        fun setMaxWorkingDeposit(amountUsdt: Double) {
            AppRuntime.ioExecutor.execute {
                val (updated, moved) = AppRuntime.updateMaxWorkingDeposit(amountUsdt)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val msg = when {
                            updated.maxWorkingDepositUsdt <= 0.0 -> "🧱 Стелю депозиту вимкнено"
                            moved > 0.0 -> "🧱 Стеля $${String.format(Locale.US, "%.0f", updated.maxWorkingDepositUsdt)}: $${String.format(Locale.US, "%.2f", moved)} перенесено у Сейф"
                            else -> "🧱 Стеля депозиту: $${String.format(Locale.US, "%.0f", updated.maxWorkingDepositUsdt)}"
                        }
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun resetMidCapWatchlist() {
            val updated = AppRuntime.prefs.resetToDefaultWatchlist()
            val exName = ExchangeConfig.displayName(updated.exchange)
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "✅ Завантажено 100 базових монет для $exName (+ до 150 топ-обсяг = 250)", Toast.LENGTH_LONG).show()
                    pushStateToJs()
                }
            }
        }

        @JavascriptInterface
        fun clearJournal() {
            AppRuntime.ioExecutor.execute {
                val cnt = AppRuntime.clearJournalPreserveSettings()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this@MainActivity,
                            "🧹 Очищено $cnt записів журналу (Telegram, депозит і Сейф збережено)",
                            Toast.LENGTH_LONG
                        ).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun confirmPyramid(signalId: String, step: Int, fillPrice: Double) {
            AppRuntime.ioExecutor.execute {
                val res = AppRuntime.confirmUserPyramid(signalId, step, fillPrice)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val msg = if (res != null) {
                            if (step >= 2) "🚀 Піраміду 2 (+35%) підтверджено (${res.symbol})"
                            else "🔥 Піраміду 1 (+50%) підтверджено (${res.symbol})"
                        } else "Не вдалося підтвердити піраміду"
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun confirmPartialTp(signalId: String, step: Int, fillPrice: Double) {
            AppRuntime.ioExecutor.execute {
                val res = AppRuntime.confirmPartialTp(signalId, step, fillPrice)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val msg = if (res != null) {
                            if (step >= 2) "💎 TP2 зафіксовано (${res.symbol}) • SL під TP1"
                            else "💰 TP1 зафіксовано (${res.symbol}) • SL переведено в БУ"
                        } else "Не вдалося зафіксувати частковий тейк"
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun resetDailyLossCap() {
            AppRuntime.ioExecutor.execute {
                AppRuntime.resetDailyLossCap()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@MainActivity, "🛑 Денний стоп-ліміт скинуто!", Toast.LENGTH_SHORT).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun setReinvestShare(sharePct: Double) {
            AppRuntime.ioExecutor.execute {
                val updated = AppRuntime.updateReinvestShare(sharePct)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this@MainActivity,
                            "💎 Реінвест HWM: ${updated.weeklyCompoundSharePct.toInt()}% у роботу / ${100 - updated.weeklyCompoundSharePct.toInt()}% у Сейф",
                            Toast.LENGTH_SHORT
                        ).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun setVaultUsdt(amountUsdt: Double) {
            AppRuntime.ioExecutor.execute {
                val updated = AppRuntime.updateVaultUsdt(amountUsdt)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this@MainActivity,
                            "🏦 Сейф оновлено: $${String.format(Locale.US, "%.2f", updated.vaultUsdt)}",
                            Toast.LENGTH_SHORT
                        ).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun setPcBroadcastEnabled(enabled: Boolean) {
            AppRuntime.ioExecutor.execute {
                AppRuntime.setPcBroadcastEnabled(enabled)
                if (AppRuntime.scannerRunning.get()) {
                    try {
                        startService(Intent(this@MainActivity, MonitorService::class.java).apply {
                            action = MonitorService.ACTION_SYNC_PC_BRIDGE
                        })
                    } catch (_: Exception) {}
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        val st = if (enabled) "УВІМКНЕНО (тільки домашній Wi-Fi!)" else "ВИМКНЕНО (безпечний режим)"
                        Toast.makeText(this@MainActivity, "💻 PC Bridge: $st", Toast.LENGTH_SHORT).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun regeneratePcToken() {
            AppRuntime.ioExecutor.execute {
                AppRuntime.regeneratePcAuthToken()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@MainActivity, "🔑 Новий X-Bridge-Token згенеровано! Оновіть його в браузері ПК.", Toast.LENGTH_LONG).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun toggleEngine(@Suppress("UNUSED_PARAMETER") engine: String, @Suppress("UNUSED_PARAMETER") enabled: Boolean) {
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(this@MainActivity, "🤖 Автопілот PRO-3 сам перемикає стратегії за фазою ринку", Toast.LENGTH_SHORT).show()
                }
            }
        }

        @JavascriptInterface
        fun applyWeeklyProfit(amountUsdt: Double, mode: String) {
            AppRuntime.ioExecutor.execute {
                val (_, msg) = AppRuntime.applyEditableMonthlyProfit(amountUsdt, mode)
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun resetDdShield() {
            AppRuntime.ioExecutor.execute {
                AppRuntime.resetDrawdownAndGuards()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        Toast.makeText(
                            this@MainActivity,
                            "🛡 DD-Brake, 3-SL Guard та HWM скинуто!",
                            Toast.LENGTH_SHORT
                        ).show()
                        pushStateToJs()
                    }
                }
            }
        }

        @JavascriptInterface
        fun loadChartData(symbol: String, interval: String) {
            AppRuntime.ioExecutor.execute {
                try {
                    val norm = symbol.uppercase(Locale.US).replace("_", "")
                    chartTabVisible = true
                    streamChart(norm)
                    if (AppRuntime.scannerRunning.get()) {
                        try {
                            startService(Intent(this@MainActivity, MonitorService::class.java).apply {
                                action = MonitorService.ACTION_SYNC_WS
                            })
                        } catch (_: Exception) {}
                    }
                    AppRuntime.stocks.chartOf(norm)?.let { loadStockChart(it, norm, interval); return@execute }
                    val chartEx = AppRuntime.activeExchange()
                    val candles = AppRuntime.api.fetchKlines(norm, interval, 210, bypassCache = true, exchange = chartEx)
                    val c1h = if (interval == "1h" && candles.size >= 200) candles else AppRuntime.api.fetchKlines(norm, "1h", 210, exchange = chartEx)
                    // The same number of candles as in the scanner, otherwise EMA/ATR and the SL could differ slightly
                    val c4h = if (interval == "4h" && candles.size >= 120) candles.takeLast(120) else AppRuntime.api.fetchKlines(norm, "4h", 120, exchange = chartEx)
                    val btc1h = if (norm == "BTCUSDT" && c1h.size >= 400) c1h else AppRuntime.api.fetchKlines("BTCUSDT", "1h", 500, exchange = chartEx)
                    if (AppRuntime.latestTickers.isEmpty()) {
                        AppRuntime.replaceTickersAtomic(AppRuntime.api.fetchAllTickers(chartEx))
                    }
                    val freshTick = AppRuntime.api.fetchLiveTicker(norm, chartEx)
                    if (freshTick != null) {
                        AppRuntime.updateSingleTicker(norm, freshTick)
                    }
                    val tickersSnap = AppRuntime.latestTickers
                    val tick = freshTick ?: tickersSnap[norm]
                    val obSnap = AppRuntime.api.fetchOrderBookSnapshot(norm, chartEx)
                    val obImb = obSnap.imbalance
                    val oiDelta = AppRuntime.api.fetchOiDelta1hPct(norm, chartEx)
                    val green = tickersSnap.values.count { it.change24hPct > 0.0 }
                    val breadth = if (tickersSnap.isNotEmpty()) green.toDouble() / tickersSnap.size else 0.5

                    val settings = AppRuntime.prefs.load()
                    val ddBrake = AppRuntime.journal.getDdBrakeStatus(settings)
                    val engineStates = AppRuntime.journal.getEngineLearningStates()
                    val nowChartMs = System.currentTimeMillis()
                    val closedBtcChart = if (btc1h.size >= 3 && btc1h.last().time + 3_600_000L > nowChartMs - 5_000L) btc1h.dropLast(1) else btc1h
                    val macroRegime = MarketRegimeEngine.detectMacroRegime(closedBtcChart, breadth, 3.0)
                    AppRuntime.currentRegime = macroRegime
                    AppRuntime.m3MarketState = AppRuntime.brain.computeM3MarketState(btc1h, nowChartMs)

                    val evalSig = AppRuntime.brain.evaluateSymbol(
                        symbol = norm,
                        mexcSymbol = tick?.mexcSymbol ?: AppRuntime.api.toExchangePair(norm, settings.exchange),
                        candles1h = c1h,
                        candles4h = c4h,
                        btc1h = btc1h,
                        ticker = tick,
                        settings = settings,
                        ddBrake = ddBrake,
                        engineStates = engineStates,
                        activeBaton = AppRuntime.spotBarbell.activeBaton,
                        macroRegime = macroRegime,
                        btcLivePrice = AppRuntime.getTicker("BTCUSDT")?.lastPrice ?: 0.0,
                        dynamicTop10Ranks = tickersSnap.values.asSequence()
                            .filter { it.symbol.endsWith("USDT") && !AssetFilter.isExcludedForTrading(it.symbol, allowBtc = true) && it.volume24h >= 2_000_000.0 }
                            .sortedByDescending { it.volume24h }
                            .take(10)
                            .mapIndexed { idx, t -> t.symbol to (idx + 1) }
                            .toMap(),
                        btcAtr1dPct = AppRuntime.spotBarbell.btcAtr1dPct,
                        c4TrailBars = AppRuntime.spotBarbell.c4TrailBars,
                        weakCoin = if (settings.declineRulesEnabled) ({
                            AppRuntime.brain.isWeakAgainstBtc(
                                AppRuntime.api.fetchKlines(norm, "1d", 151, exchange = chartEx),
                                AppRuntime.api.fetchKlines("BTCUSDT", "1d", AiBrainEngine.BTC_DAYS_TO_LOAD, exchange = chartEx), nowChartMs
                            ) == true
                        }) else null
                    )?.copy(obImbalance = obImb, spreadPct = obSnap.spreadPct, oiDeltaPct = oiDelta)

                    val activeUserSig = AppRuntime.journal.getActiveUserTrades().firstOrNull { it.symbol == norm }
                    val cArr = JSONArray()
                    for (c in candles) cArr.put(c.toJson())

                    val payload = JSONObject().apply {
                        put("ok", candles.isNotEmpty())
                        put("symbol", norm)
                        put("interval", interval)
                        put("candles", cArr)
                        put("livePrice", tick?.lastPrice ?: candles.lastOrNull()?.close ?: 0.0)
                        put("change24hPct", tick?.change24hPct ?: 0.0)
                        put("fundingBps", (tick?.fundingRate ?: 0.0) * 10000.0)
                        put("nextFundingTime", tick?.nextFundingTime ?: 0L)
                        put("openInterest", tick?.openInterest ?: 0.0)
                        put("obImbalance", obImb)
                        put("assetExclusionTag", AssetFilter.exclusionTag(norm))
                        put("currentSession", AppRuntime.brain.detectCurrentSession())
                        put("effectiveThreshold", 0.62)
                        put("marketRegime", macroRegime.toJson())
                        val closed1hChart = if (c1h.size >= 3 && c1h.last().time + 3_600_000L > nowChartMs - 5_000L) c1h.dropLast(1) else c1h
                        val closed4hChart = if (c4h.size >= 3 && c4h.last().time + 14_400_000L > nowChartMs - 5_000L) c4h.dropLast(1) else c4h
                        if (closed1hChart.size >= 30) {
                            val clPx = closed1hChart.last().close
                            val lb24 = closed1hChart.dropLast(1).takeLast(24)
                            val cPdh = lb24.maxOfOrNull { it.high } ?: clPx * 1.02
                            val cPdl = lb24.minOfOrNull { it.low } ?: clPx * 0.98
                            val trList = (maxOf(1, closed1hChart.size - 14) until closed1hChart.size).map { idx ->
                                val cur = closed1hChart[idx]; val prev = closed1hChart[idx - 1]
                                maxOf(cur.high - cur.low, maxOf(kotlin.math.abs(cur.high - prev.close), kotlin.math.abs(cur.low - prev.close)))
                            }
                            val cAtr = (if (trList.isNotEmpty()) trList.average() else clPx * 0.01).coerceAtLeast(clPx * 0.004)
                            val fBpsChart = (tick?.fundingRate ?: 0.0) * 10_000.0
                            val sLvls = StructuralTargetEngine.extractLevels(closed1hChart, closed4hChart, clPx, cAtr, cPdh, cPdl, fBpsChart)
                            put("structureLevels", sLvls.toChartJson())
                        }
                        val tracked = AppRuntime.journal.getOpenForTracking().firstOrNull { it.symbol == norm && !it.userEntered }
                        if (tracked != null) {
                            // Already in the journal: the chart shows and confirms that very record, not a second copy of it
                            val windowOver = nowChartMs > (tracked.createdAt / 14_400_000L) * 14_400_000L + 5_400_000L
                            put("evaluatedSignal", tracked.toJson().put("rejectReason", if (windowOver) "вікно входу (90 хв) минуло" else ""))
                            put("passesAllFilters", !windowOver)
                        } else if (evalSig != null) {
                            // The setup is judged by the same admission rules as in the scanner (breadth, limits, pauses)
                            val blocked = AppRuntime.entryBlockReason(evalSig, settings, nowChartMs)
                            put("evaluatedSignal", evalSig.toJson().put("rejectReason", blocked ?: ""))
                            put("passesAllFilters", blocked == null)
                        }
                        if (activeUserSig != null) put("activeTrade", activeUserSig.toJson())
                    }
                    sendJsEvent("onChartData", payload.toString())
                } catch (e: Exception) {
                    val err = JSONObject().put("ok", false).put("error", e.message ?: "API Error")
                    sendJsEvent("onChartData", err.toString())
                }
            }
        }

        @JavascriptInterface
        fun setChartStreamActive(symbol: String, active: Boolean) {
            chartTabVisible = active
            if (active && symbol.isNotBlank()) {
                streamChart(symbol)
            } else if (!active) {
                chartLiveStream?.stop()
            }
        }

        @JavascriptInterface
        fun fetchLivePrice(symbol: String) {
            AppRuntime.ioExecutor.execute {
                try {
                    val norm = symbol.uppercase(Locale.US).replace("_", "")
                    val stock = AppRuntime.stocks.chartOf(norm)
                    if (stock != null) {
                        AppRuntime.stocks.freshTick(stock.symbol)?.let {
                            sendJsEvent("onLivePriceTick", JSONObject().put("ok", true).put("symbol", norm).put("livePrice", it.price)
                                .put("change24hPct", it.change24h * 100.0).put("ts", System.currentTimeMillis()).toString())
                        }
                        return@execute
                    }
                    val fresh = AppRuntime.api.fetchLiveTicker(norm)
                    if (fresh != null) {
                        AppRuntime.updateSingleTicker(norm, fresh)
                        val payload = JSONObject().apply {
                            put("ok", true)
                            put("symbol", norm)
                            put("livePrice", fresh.lastPrice)
                            put("change24hPct", fresh.change24hPct)
                            put("fundingBps", fresh.fundingRate * 10000.0)
                            put("ts", System.currentTimeMillis())
                        }
                        sendJsEvent("onLivePriceTick", payload.toString())
                    }
                } catch (_: Exception) {
                }
            }
        }

        @JavascriptInterface
        fun pinSignalForOverlay(signalJson: String) {
            try {
                val sig = SignalRecord.fromJson(JSONObject(signalJson))
                AppRuntime.pinPreviewForOverlay(sig)
            } catch (_: Exception) {
            }
        }

        @JavascriptInterface
        fun confirmTradeEntry(signalJson: String) {
            AppRuntime.ioExecutor.execute {
                try {
                    val obj = JSONObject(signalJson)
                    val existing = AppRuntime.journal.findById(obj.optString("id", ""))
                    val sig = existing ?: SignalRecord.fromJson(obj)
                    val price = obj.optDouble("actualEntryPrice", sig.entryPrice)
                    val entryErr = AppRuntime.validateUserEntry(sig, price)
                    if (entryErr != null) {
                        sendJsEvent("onTradeActionResult", JSONObject().put("ok", false).put("action", "enter").put("error", entryErr).toString())
                    } else {
                        val saved = AppRuntime.confirmUserEntry(sig, price)
                        sendJsEvent("onTradeActionResult", JSONObject().apply {
                            put("ok", true)
                            put("action", "enter")
                            put("signal", saved.toJson())
                        }.toString())
                    }
                } catch (e: Exception) {
                    sendJsEvent("onTradeActionResult", JSONObject().put("ok", false).put("error", e.message).toString())
                }
            }
        }

        @JavascriptInterface
        fun confirmTradeExit(signalId: String, exitPrice: Double) {
            AppRuntime.ioExecutor.execute {
                val res = AppRuntime.confirmUserExit(signalId, exitPrice)
                val out = JSONObject().apply {
                    put("ok", res != null)
                    put("action", "exit")
                    if (res != null) put("signal", res.toJson())
                }
                sendJsEvent("onTradeActionResult", out.toString())
            }
        }

        @JavascriptInterface
        fun openExchangeWithOverlay(signalId: String) = openMexcWithOverlay(signalId)

        @JavascriptInterface
        fun openMexcWithOverlay(signalId: String) {
            runOnUiThread {
                if (signalId.isNotBlank()) {
                    AppRuntime.selectedOverlaySignalId = signalId
                }
                // v28.20: the widget shows stocks as well, and those are traded on MEXC only
                val shown = AppRuntime.getOverlayItem()
                val targetSig = shown?.signal
                val ex = if (shown?.stock != null) ExchangeConfig.MEXC
                    else ExchangeConfig.normalize(if (signalId.isNotBlank() && targetSig != null) targetSig.exchange else AppRuntime.activeExchange())
                val exName = ExchangeConfig.displayName(ex)
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(
                        this@MainActivity,
                        "Увімкніть «Поверх інших додатків» для $exName AI Trader",
                        Toast.LENGTH_LONG
                    ).show()
                    val permIntent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(permIntent)
                    return@runOnUiThread
                }

                val ovIntent = Intent(this@MainActivity, FloatingSignalService::class.java).apply {
                    putExtra(FloatingSignalService.EXTRA_SIGNAL_ID, AppRuntime.selectedOverlaySignalId)
                }
                startService(ovIntent)

                val topSym = shown?.stock?.symbol ?: targetSig?.symbol ?: "BTCUSDT"
                val pairDisplay = shown?.stock?.let { "${it.ticker}: назву ${it.symbol.removeSuffix("_USDT")} скопійовано, встав її в пошук ф'ючерсів" } ?: ExchangeConfig.formatPairSymbol(ex, topSym)
                // MEXC has no link that opens a contract inside its app, so the name goes to the clipboard for the search there
                shown?.stock?.let {
                    (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("MEXC", it.symbol.removeSuffix("_USDT")))
                }
                var launched = false

                for (pkg in ExchangeConfig.androidPackages(ex)) {
                    val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                        startActivity(launchIntent)
                        Toast.makeText(this@MainActivity, "🚀 Відкрито $exName App ($pairDisplay)", Toast.LENGTH_SHORT).show()
                        launched = true
                        break
                    }
                }

                if (!launched) {
                    for (uriStr in ExchangeConfig.deepLinkUris(ex)) {
                        try {
                            val deepIntent = Intent(Intent.ACTION_VIEW, Uri.parse(uriStr)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            if (deepIntent.resolveActivity(packageManager) != null) {
                                startActivity(deepIntent)
                                Toast.makeText(this@MainActivity, "🚀 Відкрито $exName ($pairDisplay)", Toast.LENGTH_SHORT).show()
                                launched = true
                                break
                            }
                        } catch (_: Exception) {
                        }
                    }
                }

                if (!launched) {
                    Toast.makeText(
                        this@MainActivity,
                        "Додаток $exName не знайдено на телефоні — відкриваю веб-версію",
                        Toast.LENGTH_LONG
                    ).show()
                    val webIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse(ExchangeConfig.webFuturesUrl(ex, topSym))
                    )
                    startActivity(webIntent)
                }
            }
        }

        @JavascriptInterface
        fun closeOverlay() {
            val ovIntent = Intent(this@MainActivity, FloatingSignalService::class.java).apply {
                action = FloatingSignalService.ACTION_CLOSE
            }
            startService(ovIntent)
        }

        @JavascriptInterface
        fun exportAiBundle() {
            AppRuntime.ioExecutor.execute {
                try {
                    val bundleJson = AppRuntime.exportBackup()
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                    val expDir = File(cacheDir, "exports").apply { mkdirs() }
                    val outFile = File(expDir, "mexc_ai_journal_$stamp.json")
                    outFile.writeText(bundleJson)
                    shareFile(outFile, "Резервна копія журналу MEXC AI Trader")
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Помилка експорту: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun exportJournalCsv() {
            AppRuntime.ioExecutor.execute {
                try {
                    val csv = AppRuntime.journal.exportToCsv()
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                    val expDir = File(cacheDir, "exports").apply { mkdirs() }
                    val outFile = File(expDir, "ai_trader_journal_$stamp.csv")
                    outFile.writeText(csv, Charsets.UTF_8)
                    shareFile(outFile, "Експорт журналу угод CSV (Excel / Sheets)", "text/csv")
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Помилка CSV експорту: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }
        }

        @JavascriptInterface
        fun compareExchanges(symbol: String) {
            AppRuntime.ioExecutor.execute {
                try {
                    val cmp = AppRuntime.api.fetchCrossExchangeComparison(symbol)
                    sendJsEvent("onCrossExchangeCompare", cmp.toString())
                } catch (e: Exception) {
                    val err = JSONObject().put("ok", false).put("error", e.message ?: "Error")
                    sendJsEvent("onCrossExchangeCompare", err.toString())
                }
            }
        }

        @JavascriptInterface
        fun importAiBundle(merge: Boolean) {
            runOnUiThread {
                pendingImportMerge = merge
                importPickerLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
        }

        @JavascriptInterface
        fun saveSettings(jsonStr: String) {
            val prevEx = AppRuntime.activeExchange()
            val savedSettings = AppRuntime.saveSettingsFromJson(jsonStr)
            val exChanged = savedSettings.exchange != prevEx
            if (exChanged) {
                AppRuntime.api.clearAllCaches()
                AppRuntime.latestTickers.clear()
                AppRuntime.wsTicksCount.set(0L)
            }
            AppRuntime.ioExecutor.execute {
                AppRuntime.journal.recalculateOpenRiskPlans(savedSettings)
                AppRuntime.notifyListeners()
            }
            runOnUiThread {
                Toast.makeText(this@MainActivity, "✅ Налаштування збережено", Toast.LENGTH_SHORT).show()
                pushStateToJs()
            }
            if (AppRuntime.scannerRunning.get()) {
                try {
                    startService(Intent(this@MainActivity, MonitorService::class.java).apply {
                        action = if (exChanged) MonitorService.ACTION_SWITCH_EXCHANGE else MonitorService.ACTION_SYNC_PC_BRIDGE
                    })
                } catch (_: Exception) {}
            }
        }

        /** Rings for ten seconds exactly the way a night signal does and says what could keep it silent. */
        @JavascriptInterface
        fun testNightAlarm() {
            val message = try {
                NightAlarm.test(this@MainActivity)
            } catch (e: Exception) {
                "❌ Будильник не запустився: ${e.message}"
            }
            sendJsEvent("onNightAlarmTest", JSONObject().put("message", message).toString())
        }

        @JavascriptInterface
        fun testTelegram() {
            val cur = AppRuntime.prefs.load()
            testTelegramWithCreds(cur.telegramBotToken, cur.telegramChatId)
        }

        @JavascriptInterface
        fun testTelegramWithCreds(rawToken: String, rawChatId: String) {
            AppRuntime.ioExecutor.execute {
                val saved = AppRuntime.prefs.load()
                val effToken = if (rawToken.isNotBlank()) rawToken.trim() else saved.telegramBotToken
                val effChat = if (rawChatId.isNotBlank()) rawChatId.trim() else saved.telegramChatId
                val testSettings = saved.copy(telegramBotToken = effToken, telegramChatId = effChat)
                val ram = AppRuntime.getRamTelemetry()
                val ramStr = String.format(Locale.US, "%.0f/%.0f MB", ram.optDouble("usedMb", 0.0), ram.optDouble("maxMb", 0.0))
                val (ok, detail) = AppRuntime.telegram.sendHtmlDetailed(
                    testSettings,
                    "<b>✅ ${ExchangeConfig.displayName(testSettings.exchange)} AI Trader v${BuildConfig.VERSION_NAME} підключено!</b>\n🕒 Сесія: ${AppRuntime.brain.detectCurrentSession()}\n🤖 Активна стратегія: ${AppRuntime.spotBarbell.activeBatonUk} | RAM: $ramStr\n💻 PC Bridge: ${AppRuntime.pcServerUrl.ifBlank { "Запустіть сканер" }}",
                    force = true
                )
                if (ok && (effToken != saved.telegramBotToken || effChat != saved.telegramChatId)) {
                    // Auto-save verified Telegram credentials so user does not lose them
                    val updJson = JSONObject().apply {
                        put("telegramBotToken", effToken)
                        put("telegramChatId", effChat)
                        put("telegramEnabled", true)
                    }
                    AppRuntime.prefs.saveFromJson(updJson.toString())
                }
                sendJsEvent("onTelegramTestResult", JSONObject().apply {
                    put("ok", ok)
                    put("message", detail)
                }.toString())
                runOnUiThread {
                    Toast.makeText(this@MainActivity, detail, Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun checkOtaUpdate() {
            AppRuntime.ioExecutor.execute {
                val info = AppRuntime.checkForUpdate(force = true) ?: return@execute
                sendJsEvent("onOtaResult", info.toJson().toString())
            }
        }

        @JavascriptInterface
        fun downloadAndInstallUpdate(url: String) {
            AppRuntime.ioExecutor.execute {
                val res = AppRuntime.updater.downloadAndInstall(url) { pct ->
                    sendJsEvent("onOtaProgress", JSONObject().put("percent", pct).toString())
                }
                if (res != "OK") {
                    runOnUiThread { Toast.makeText(this@MainActivity, res, Toast.LENGTH_LONG).show() }
                }
            }
        }


        @JavascriptInterface
        fun setSystemTheme(isLight: Boolean) {
            runOnUiThread {
                try {
                    val bgColor = Color.parseColor(if (isLight) "#F1F5F9" else "#0B0E14")
                    window.statusBarColor = bgColor
                    window.navigationBarColor = bgColor
                    window.decorView.setBackgroundColor(bgColor)
                    webView?.setBackgroundColor(bgColor)
                    val controller = WindowCompat.getInsetsController(window, window.decorView)
                    controller.isAppearanceLightStatusBars = isLight
                    controller.isAppearanceLightNavigationBars = isLight
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun copyToClipboard(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("MEXC_AI", text))
                Toast.makeText(this@MainActivity, "Скопійовано: $text", Toast.LENGTH_SHORT).show()
            }
        }

        // ---- v28.18: the "Акції" tab ----

        private fun stockAction(action: () -> String) {
            AppRuntime.ioExecutor.execute {
                val msg = try { action() } catch (e: Exception) { "Помилка: ${e.message}" }
                AppRuntime.notifyListeners()
                if (msg.isNotBlank()) runOnUiThread {
                    if (!isFinishing && !isDestroyed) Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun stockSettings(json: String) = stockAction { AppRuntime.stocks.updateSettings(json); "" }

        @JavascriptInterface
        fun stockSafe(usd: Double) = stockAction { AppRuntime.stocks.setSafe(usd); "" }

        /** A headline of the tab opens in the browser. Only links of the news list are let through. */
        @JavascriptInterface
        fun stockNews(url: String) {
            if (AppRuntime.stocks.trades.none { t -> t.news.any { it.url == url } }) return
            runOnUiThread {
                try { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun stockEnter(id: String, price: Double) = stockAction { AppRuntime.stocks.confirmEntry(id, price) }

        @JavascriptInterface
        fun stockExit(id: String, price: Double) = stockAction { AppRuntime.stocks.confirmExit(id, price) }

        @JavascriptInterface
        fun stockUndo(id: String) = stockAction { AppRuntime.stocks.undoEntry(id) }

        @JavascriptInterface
        fun stockRebuild() = stockAction { AppRuntime.stocks.rebuildPlan(); AppRuntime.stocks.errorText }

        /** MEXC has no link that opens a contract inside its app, so the name goes to the clipboard for the search there. */
        @JavascriptInterface
        fun stockOpenMexc(contract: String) {
            val name = contract.uppercase(Locale.US).filter { it.isLetterOrDigit() || it == '_' }
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("MEXC", name.removeSuffix("_USDT")))
                val app = ExchangeConfig.androidPackages(ExchangeConfig.MEXC).firstNotNullOfOrNull { packageManager.getLaunchIntentForPackage(it) }
                try {
                    if (app != null) {
                        startActivity(app.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
                        Toast.makeText(this@MainActivity, "Назву ${name.removeSuffix("_USDT")} скопійовано: встав її в пошук ф'ючерсів", Toast.LENGTH_LONG).show()
                    } else {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://futures.mexc.com/exchange/$name")))
                    }
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Не вдалося відкрити MEXC. Контракт: $name", Toast.LENGTH_LONG).show()
                }
            }
        }

        @JavascriptInterface
        fun openBatterySettings() {
            runOnUiThread {
                try {
                    val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    startActivity(intent)
                } catch (_: Exception) {
                    Toast.makeText(this@MainActivity, "Вимкніть обмеження батареї для MEXC AI Trader у Налаштуваннях", Toast.LENGTH_LONG).show()
                }
            }
        }

        private fun shareFile(file: File, title: String, mimeType: String = "application/json") {
            val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = mimeType
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runOnUiThread {
                if (!isFinishing && !isDestroyed) {
                    startActivity(Intent.createChooser(intent, title))
                }
            }
        }
    }

    companion object {
        const val EXTRA_TAB = "open_tab"
    }
}
