package com.mexcai.trader

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var pendingImportMerge = true
    private lateinit var updater: GitHubUpdater

    private val stateListener: () -> Unit = {
        runOnUiThread { pushStateToJs() }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val importPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        Thread {
            try {
                val raw = contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                if (!raw.isNullOrBlank()) {
                    val msg = AppRuntime.brain.importExperienceBundle(raw, pendingImportMerge, AppRuntime.journal)
                    runOnUiThread {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        pushStateToJs()
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    Toast.makeText(this, "Помилка імпорту: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }.start()
    }

    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppRuntime.ensureInit(this)
        updater = GitHubUpdater(this)

        requestInitialPermissions()

        webView = WebView(this).apply {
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
                    // Strictly allow only local bundled assets inside privileged WebView
                    return !u.startsWith("file:///android_asset/")
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    pushStateToJs()
                }
            }
            addJavascriptInterface(AndroidBridge(), "AndroidBridge")
        }
        setContentView(webView)
        webView.loadUrl("file:///android_asset/chart_ui.html")

        AppRuntime.listeners.add(stateListener)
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
        if (!::webView.isInitialized) return
        val json = AppRuntime.buildFullStateJson().toString()
        val escaped = JSONObject.quote(json)
        webView.evaluateJavascript("if(window.onAndroidState){window.onAndroidState($escaped);}", null)
    }

    private fun sendJsEvent(fnName: String, payloadJson: String) {
        runOnUiThread {
            if (!::webView.isInitialized) return@runOnUiThread
            val escaped = JSONObject.quote(payloadJson)
            webView.evaluateJavascript("if(window.$fnName){window.$fnName($escaped);}", null)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        AppRuntime.listeners.remove(stateListener)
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
        fun loadChartData(symbol: String, interval: String) {
            Thread {
                try {
                    val norm = symbol.uppercase(Locale.US).replace("_", "")
                    val candles = AppRuntime.api.fetchKlines(norm, interval, 160)
                    val c1h = if (interval == "1h") candles else AppRuntime.api.fetchKlines(norm, "1h", 120)
                    val c4h = if (interval == "4h") candles else AppRuntime.api.fetchKlines(norm, "4h", 60)
                    val btc1h = if (norm == "BTCUSDT") c1h else AppRuntime.api.fetchKlines("BTCUSDT", "1h", 200)
                    val tickers = if (AppRuntime.latestTickers.isEmpty()) {
                        AppRuntime.api.fetchAllTickers().also { AppRuntime.latestTickers.putAll(it) }
                    } else AppRuntime.latestTickers
                    val freshTick = AppRuntime.api.fetchLiveTicker(norm)
                    if (freshTick != null) {
                        AppRuntime.latestTickers[norm] = freshTick
                    }
                    val tick = freshTick ?: tickers[norm]
                    val obImb = AppRuntime.api.fetchOrderBookImbalance(norm)
                    val green = tickers.values.count { it.change24hPct > 0.0 }
                    val breadth = if (tickers.isNotEmpty()) green.toDouble() / tickers.size else 0.5

                    val settings = AppRuntime.prefs.load()
                    val (ddActive, _, _) = AppRuntime.journal.getDrawdownShieldState()
                    val evalSig = AppRuntime.brain.evaluateSymbol(
                        symbol = norm,
                        mexcSymbol = tick?.mexcSymbol ?: AppRuntime.api.toMexcSymbol(norm),
                        candles1h = c1h,
                        candles4h = c4h,
                        btc1h = btc1h,
                        ticker = tick,
                        obImbalance = obImb,
                        altBreadth = breadth,
                        settings = settings
                    )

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
                        put("openInterest", tick?.openInterest ?: 0.0)
                        put("obImbalance", obImb)
                        put("currentSession", AppRuntime.brain.detectCurrentSession())
                        put("effectiveThreshold", AppRuntime.brain.effectiveThreshold(AppRuntime.brain.detectCurrentSession(), settings, ddActive))
                        if (evalSig != null) {
                            put("evaluatedSignal", evalSig.toJson())
                            put("passesAllFilters", AppRuntime.brain.passesThreshold(evalSig, settings, ddActive))
                        }
                        if (activeUserSig != null) put("activeTrade", activeUserSig.toJson())
                    }
                    sendJsEvent("onChartData", payload.toString())
                } catch (e: Exception) {
                    val err = JSONObject().put("ok", false).put("error", e.message ?: "API Error")
                    sendJsEvent("onChartData", err.toString())
                }
            }.start()
        }

        @JavascriptInterface
        fun fetchLivePrice(symbol: String) {
            Thread {
                try {
                    val norm = symbol.uppercase(Locale.US).replace("_", "")
                    val fresh = AppRuntime.api.fetchLiveTicker(norm)
                    if (fresh != null) {
                        AppRuntime.latestTickers[norm] = fresh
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
            }.start()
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
            Thread {
                try {
                    val obj = JSONObject(signalJson)
                    val existing = AppRuntime.journal.findById(obj.optString("id", ""))
                    val sig = existing ?: SignalRecord.fromJson(obj)
                    val price = obj.optDouble("actualEntryPrice", sig.entryPrice)
                    val saved = AppRuntime.confirmUserEntry(sig, price)
                    sendJsEvent("onTradeActionResult", JSONObject().apply {
                        put("ok", true)
                        put("action", "enter")
                        put("signal", saved.toJson())
                    }.toString())
                } catch (e: Exception) {
                    sendJsEvent("onTradeActionResult", JSONObject().put("ok", false).put("error", e.message).toString())
                }
            }.start()
        }

        @JavascriptInterface
        fun confirmTradeExit(signalId: String, exitPrice: Double) {
            Thread {
                val res = AppRuntime.confirmUserExit(signalId, exitPrice)
                val out = JSONObject().apply {
                    put("ok", res != null)
                    put("action", "exit")
                    if (res != null) put("signal", res.toJson())
                }
                sendJsEvent("onTradeActionResult", out.toString())
            }.start()
        }

        @JavascriptInterface
        fun openMexcWithOverlay(signalId: String) {
            runOnUiThread {
                if (signalId.isNotBlank()) {
                    AppRuntime.selectedOverlaySignalId = signalId
                }
                if (!Settings.canDrawOverlays(this@MainActivity)) {
                    Toast.makeText(
                        this@MainActivity,
                        "Увімкніть «Поверх інших додатків» для MEXC AI Trader",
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

                val sym = AppRuntime.getTopSignalForOverlay()?.mexcSymbol ?: "BTC_USDT"
                var launched = false

                val knownPackages = listOf(
                    "com.mexcpro.client",
                    "com.mexc.global",
                    "com.mexc.exchange",
                    "com.mexc.pro",
                    "com.mxc.global",
                    "com.mxc.exchange",
                    "com.mexc.client",
                    "com.mexc.app",
                    "com.mexcglobal.client"
                )
                for (pkg in knownPackages) {
                    val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
                    if (launchIntent != null) {
                        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                        startActivity(launchIntent)
                        Toast.makeText(this@MainActivity, "🚀 Відкрито MEXC App ($sym)", Toast.LENGTH_SHORT).show()
                        launched = true
                        break
                    }
                }

                if (!launched) {
                    try {
                        val deepIntent = Intent(Intent.ACTION_VIEW, Uri.parse("mexc://")).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        }
                        if (deepIntent.resolveActivity(packageManager) != null) {
                            startActivity(deepIntent)
                            launched = true
                        }
                    } catch (_: Exception) {
                    }
                }

                if (!launched) {
                    Toast.makeText(
                        this@MainActivity,
                        "Додаток MEXC не знайдено на телефоні — відкриваю веб-версію",
                        Toast.LENGTH_LONG
                    ).show()
                    val webIntent = Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse("https://futures.mexc.com/exchange/$sym")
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
            Thread {
                try {
                    val bundleJson = AppRuntime.brain.exportExperienceBundle(AppRuntime.journal)
                    val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
                    val expDir = File(cacheDir, "exports").apply { mkdirs() }
                    val outFile = File(expDir, "mexc_ai_experience_bundle_$stamp.json")
                    outFile.writeText(bundleJson)
                    shareFile(outFile, "Експорт досвіду ШІ (Передача на інший телефон)")
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Помилка експорту: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
        }

        @JavascriptInterface
        fun exportBrainForGithub() {
            Thread {
                try {
                    val brainJson = AppRuntime.brain.toBrainJson().toString(2)
                    val expDir = File(cacheDir, "exports").apply { mkdirs() }
                    val outFile = File(expDir, "v22_android_core_brain.json")
                    outFile.writeText(brainJson)
                    shareFile(outFile, "v22_android_core_brain.json (Для GitHub assets/)")
                } catch (e: Exception) {
                    runOnUiThread {
                        Toast.makeText(this@MainActivity, "Помилка експорту: ${e.message}", Toast.LENGTH_LONG).show()
                    }
                }
            }.start()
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
            AppRuntime.prefs.saveFromJson(jsonStr)
            runOnUiThread {
                Toast.makeText(this@MainActivity, "✅ Налаштування збережено", Toast.LENGTH_SHORT).show()
                pushStateToJs()
            }
            if (AppRuntime.scannerRunning.get()) {
                startScanner()
            }
        }

        @JavascriptInterface
        fun testTelegram() {
            Thread {
                val settings = AppRuntime.prefs.load()
                val ok = AppRuntime.telegram.sendHtml(
                    settings,
                    "<b>✅ MEXC AI Trader v${BuildConfig.VERSION_NAME} підключено!</b>\n🕒 Сесія: ${AppRuntime.brain.detectCurrentSession()}\n💻 PC Bridge: ${AppRuntime.pcServerUrl.ifBlank { "Запустіть сканер" }}",
                    force = true
                )
                runOnUiThread {
                    val msg = if (ok) "✅ Повідомлення надіслано в Telegram!" else "❌ Помилка Telegram (перевірте Bot Token і Chat ID)"
                    Toast.makeText(this@MainActivity, msg, Toast.LENGTH_LONG).show()
                }
            }.start()
        }

        @JavascriptInterface
        fun checkOtaUpdate() {
            Thread {
                val s = AppRuntime.prefs.load()
                val info = updater.checkLatestRelease(s.githubOwner, s.githubRepo, s.githubToken)
                val out = JSONObject().apply {
                    put("hasUpdate", info.hasUpdate)
                    put("currentVersion", info.currentVersion)
                    put("latestVersion", info.latestVersion)
                    put("downloadUrl", info.downloadUrl)
                    put("releaseNotes", info.releaseNotes)
                }
                sendJsEvent("onOtaResult", out.toString())
            }.start()
        }

        @JavascriptInterface
        fun downloadAndInstallUpdate(url: String) {
            Thread {
                val res = updater.downloadAndInstall(url) { pct ->
                    sendJsEvent("onOtaProgress", JSONObject().put("percent", pct).toString())
                }
                if (res != "OK") {
                    runOnUiThread { Toast.makeText(this@MainActivity, res, Toast.LENGTH_LONG).show() }
                }
            }.start()
        }

        @JavascriptInterface
        fun copyToClipboard(text: String) {
            runOnUiThread {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("MEXC_AI", text))
                Toast.makeText(this@MainActivity, "Скопійовано: $text", Toast.LENGTH_SHORT).show()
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

        private fun shareFile(file: File, title: String) {
            val uri = FileProvider.getUriForFile(this@MainActivity, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, title)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runOnUiThread {
                startActivity(Intent.createChooser(intent, title))
            }
        }
    }
}
