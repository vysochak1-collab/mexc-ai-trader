package com.mexcai.trader

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var trackerJob: Job? = null
    private var scanJob: Job? = null
    private var pcServer: PcBridgeServer? = null
    private val scanInProgress = AtomicBoolean(false)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppRuntime.ensureInit(this)
        createNotificationChannels()
        pcServer = PcBridgeServer(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopEverything()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SCAN_NOW -> {
                scope.launch { runSingleMarketScan() }
                return START_STICKY
            }
        }

        val settings = AppRuntime.prefs.load()
        if (settings.pcBroadcastEnabled) {
            pcServer?.start(settings.pcPort)
        } else {
            pcServer?.stop()
        }

        val notif = buildForegroundNotification("Сканування 1H/4H 3-Core AI • ${AppRuntime.brain.detectCurrentSession()}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(FG_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(FG_NOTIF_ID, notif)
        }

        if (AppRuntime.scannerRunning.compareAndSet(false, true)) {
            startLoops()
        }
        AppRuntime.notifyListeners()
        return START_STICKY
    }

    private fun startLoops() {
        trackerJob?.cancel()
        trackerJob = scope.launch {
            while (isActive && AppRuntime.scannerRunning.get()) {
                try {
                    refreshTickersAndEvaluateOpenSignals()
                } catch (_: Exception) {
                }
                delay(15_000L)
            }
        }

        scanJob?.cancel()
        scanJob = scope.launch {
            while (isActive && AppRuntime.scannerRunning.get()) {
                try {
                    runSingleMarketScan()
                } catch (e: Exception) {
                    AppRuntime.lastScanStatus = "Помилка скану: ${e.message}"
                }
                val intervalSec = AppRuntime.prefs.load().scanIntervalSec.coerceAtLeast(25)
                delay(intervalSec * 1000L)
            }
        }
    }

    /**
     * Tracks Strict Maker Penetration Fill (0.05%), 15-minute TTL expiration for unfilled signals,
     * and TP / SL / 48h auto-resolution with 3-Core AI online self-learning.
     */
    private fun refreshTickersAndEvaluateOpenSignals() {
        val tickers = AppRuntime.api.fetchAllTickers()
        if (tickers.isEmpty()) return
        AppRuntime.latestTickers.clear()
        AppRuntime.latestTickers.putAll(tickers)

        val openSignals = AppRuntime.journal.getOpenForTracking()
        val now = System.currentTimeMillis()
        val maxHoldMs = 48L * 3600L * 1000L
        val settings = AppRuntime.prefs.load()
        val strictPen = if (settings.strictMakerFill) 0.0005 else 0.0

        for (sig in openSignals) {
            val tick = tickers[sig.symbol] ?: continue
            val price = tick.lastPrice
            if (price <= 0.0) continue

            // Step 1: For TRACKING (non-user) signals, enforce Strict Maker Fill + 15m TTL
            var isFilled = sig.userEntered || sig.makerFilled
            if (!isFilled && sig.status == "TRACKING") {
                val fillTrigger = if (sig.direction == "LONG") {
                    price <= sig.makerEntryPrice * (1.0 - strictPen)
                } else {
                    price >= sig.makerEntryPrice * (1.0 + strictPen)
                }
                if (fillTrigger) {
                    AppRuntime.journal.markMakerFilled(sig.id, sig.makerEntryPrice)
                    isFilled = true
                } else if (now >= sig.ttlExpiresAt) {
                    // Unfilled after 15m TTL -> EXPIRED (do NOT corrupt AI with fake WIN/LOSS!)
                    AppRuntime.journal.markOutcome(
                        id = sig.id,
                        newStatus = "EXPIRED",
                        exitPrice = price,
                        pnlPct = 0.0,
                        pnlR = 0.0,
                        markLearned = true,
                        note = "TTL 15m Expired (Maker Unfilled)"
                    )
                    continue
                } else {
                    // Still waiting for Maker limit fill inside 15m TTL window
                    continue
                }
            }

            // Step 2: Filled or ACTIVE_USER -> evaluate TP / SL / 48h Hold Cap
            val baseEntry = if (sig.userEntryPrice > 0.0) sig.userEntryPrice else sig.makerEntryPrice
            val hitTp = if (sig.direction == "LONG") price >= sig.tpPrice else price <= sig.tpPrice
            val hitSl = if (sig.direction == "LONG") price <= sig.slPrice else price >= sig.slPrice
            val holdRefTs = if (sig.makerFilledAt > 0L) sig.makerFilledAt else sig.createdAt
            val expired48h = (now - holdRefTs) >= maxHoldMs

            if (hitTp || hitSl || expired48h) {
                val rawPct = if (sig.direction == "LONG") {
                    ((price - baseEntry) / baseEntry) * 100.0
                } else {
                    ((baseEntry - price) / baseEntry) * 100.0
                }
                val riskDist = abs(baseEntry - sig.slPrice).coerceAtLeast(baseEntry * 0.005)
                val pnlR = if (sig.direction == "LONG") {
                    (price - baseEntry) / riskDist
                } else {
                    (baseEntry - price) / riskDist
                }
                val status = when {
                    hitTp -> "WIN"
                    hitSl -> "LOSS"
                    else -> if (rawPct > 0.0) "WIN" else "LOSS"
                }
                val updated = AppRuntime.journal.markOutcome(
                    id = sig.id,
                    newStatus = status,
                    exitPrice = price,
                    pnlPct = rawPct,
                    pnlR = pnlR,
                    markLearned = true,
                    note = if (expired48h) "48h Auto-Eval" else "Auto $status Hit"
                )
                if (updated != null) {
                    AppRuntime.brain.learnFromOutcome(updated.copy(learned = false))
                    val stats = AppRuntime.journal.getSummaryStats()
                    AppRuntime.telegram.sendOutcome(
                        settings = settings,
                        s = updated,
                        wrPct = stats.optDouble("winrate", 0.0),
                        learnedCount = AppRuntime.brain.toBrainJson().optInt("learnedTrades", 0)
                    )
                }
            }
        }
        AppRuntime.notifyListeners()
    }

    /**
     * Full v22.0 Priority Top-7/Day Scan Pipeline:
     * 1) Collect all valid 3-Core candidates across watchlist
     * 2) Rank by composite EV * AI_Prob score (Priority Ranking)
     * 3) Enforce Max 6 Active Slots, Max 3 Same-Direction Guard, Daily Target Cap, and Drawdown Shield
     */
    private suspend fun runSingleMarketScan() {
        if (!scanInProgress.compareAndSet(false, true)) return
        try {
            val settings = AppRuntime.prefs.load()
            if (settings.pcBroadcastEnabled && AppRuntime.pcServerUrl.isBlank()) {
                pcServer?.start(settings.pcPort)
            } else if (!settings.pcBroadcastEnabled && AppRuntime.pcServerUrl.isNotBlank()) {
                pcServer?.stop()
            }

            AppRuntime.lastScanStatus = "Оновлення тікерів MEXC..."
            AppRuntime.notifyListeners()

            val tickers = AppRuntime.api.fetchAllTickers()
            if (tickers.isNotEmpty()) {
                AppRuntime.latestTickers.clear()
                AppRuntime.latestTickers.putAll(tickers)
            }

            val greenCount = tickers.values.count { it.change24hPct > 0.0 }
            val altBreadth = if (tickers.isNotEmpty()) greenCount.toDouble() / tickers.size.toDouble() else 0.5

            val btc1h = AppRuntime.api.fetchKlines("BTCUSDT", "1h", 210)
            if (btc1h.size < 60) {
                AppRuntime.lastScanStatus = "Немає зв'язку з MEXC/Binance API"
                AppRuntime.notifyListeners()
                return
            }

            val (ddShieldActive, ddR, _) = AppRuntime.journal.getDrawdownShieldState()
            val effMaxSlots = if (ddShieldActive && settings.ddShieldEnabled) minOf(3, settings.maxSlots) else settings.maxSlots
            val effMaxSameDir = if (ddShieldActive && settings.ddShieldEnabled) minOf(2, settings.maxSameDir) else settings.maxSameDir

            val watchlist = settings.watchlistCsv
                .split(",")
                .map { it.trim().uppercase() }
                .filter { it.endsWith("USDT") }
                .distinct()

            val candidates = ArrayList<SignalRecord>()

            for (sym in watchlist) {
                if (!AppRuntime.scannerRunning.get()) break
                if (AppRuntime.journal.hasRecentSignal(sym)) continue

                val c1h = if (sym == "BTCUSDT") btc1h else AppRuntime.api.fetchKlines(sym, "1h", 120)
                if (c1h.size < 60) {
                    delay(100L)
                    continue
                }
                val c4h = AppRuntime.api.fetchKlines(sym, "4h", 60)
                val obImb = AppRuntime.api.fetchOrderBookImbalance(sym)
                val tick = AppRuntime.latestTickers[sym]
                val mexcSym = tick?.mexcSymbol ?: AppRuntime.api.toMexcSymbol(sym)

                val candidate = AppRuntime.brain.evaluateSymbol(
                    symbol = sym,
                    mexcSymbol = mexcSym,
                    candles1h = c1h,
                    candles4h = c4h,
                    btc1h = btc1h,
                    ticker = tick,
                    obImbalance = obImb,
                    altBreadth = altBreadth,
                    settings = settings
                )

                if (candidate != null && AppRuntime.brain.passesThreshold(candidate, settings, ddShieldActive)) {
                    candidates.add(candidate)
                }
                delay(160L)
            }

            // Priority Ranking (best AI Prob * EV first)
            candidates.sortByDescending { AppRuntime.brain.rankScore(it) }

            var openSlots = AppRuntime.journal.countOpenSlots()
            var openLongs = AppRuntime.journal.countOpenByDirection("LONG")
            var openShorts = AppRuntime.journal.countOpenByDirection("SHORT")
            var dailyCount = AppRuntime.journal.countSignalsLast24h()
            var admittedCount = 0

            for (cand in candidates) {
                if (openSlots >= effMaxSlots) break
                if (dailyCount >= settings.dailyTarget) break
                if (cand.direction == "LONG" && openLongs >= effMaxSameDir) continue
                if (cand.direction == "SHORT" && openShorts >= effMaxSameDir) continue

                AppRuntime.journal.addOrUpdateSignal(cand)
                AppRuntime.selectedOverlaySignalId = cand.id
                admittedCount++
                openSlots++
                dailyCount++
                if (cand.direction == "LONG") openLongs++ else openShorts++

                AppRuntime.telegram.sendNewSignal(settings, cand)
                pushSignalNotification(cand)
                AppRuntime.notifyListeners()
            }

            AppRuntime.lastScanTime = System.currentTimeMillis()
            val sess = AppRuntime.brain.detectCurrentSession()
            val shieldTag = if (ddShieldActive && settings.ddShieldEnabled) " • 🛡 DD-Shield(${String.format(Locale.US, "%.1f", ddR)}R)" else ""
            AppRuntime.lastScanStatus = "OK ($sess) • Монет: ${watchlist.size} • Канд: ${candidates.size} • Відібрано: $admittedCount$shieldTag"
            updateForegroundNotification("$sess • Слоти $openSlots/$effMaxSlots • 24h $dailyCount/${settings.dailyTarget}")
            AppRuntime.notifyListeners()
        } finally {
            scanInProgress.set(false)
        }
    }

    private fun stopEverything() {
        AppRuntime.scannerRunning.set(false)
        trackerJob?.cancel()
        scanJob?.cancel()
        pcServer?.stop()
        AppRuntime.lastScanStatus = "Сканер зупинено"
        AppRuntime.notifyListeners()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val fgChan = NotificationChannel(
                CH_FOREGROUND,
                "Фоновий сканер MEXC AI",
                NotificationManager.IMPORTANCE_LOW
            )
            val sigChan = NotificationChannel(
                CH_SIGNALS,
                "Торгові сигнали MEXC AI",
                NotificationManager.IMPORTANCE_HIGH
            )
            nm.createNotificationChannel(fgChan)
            nm.createNotificationChannel(sigChan)
        }
    }

    private fun buildForegroundNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH_FOREGROUND)
            .setContentTitle("MEXC AI Trader v24 • Фоновий режим")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .setContentIntent(pi)
            .build()
    }

    private fun updateForegroundNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(FG_NOTIF_ID, buildForegroundNotification(text))
    }

    private fun pushSignalNotification(s: SignalRecord) {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, s.id.hashCode(), openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val probStr = String.format(Locale.US, "%.1f%%", s.aiProb * 100.0)
        val evStr = String.format(Locale.US, "+%.2fR", s.expectedEvR)
        val notif = NotificationCompat.Builder(this, CH_SIGNALS)
            .setContentTitle("⚡ ${s.symbol} ${s.direction} • AI $probStr ($evStr)")
            .setContentText("${s.strategy} | ${s.session} | Maker: ${s.makerEntryPrice}")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(s.id.hashCode(), notif)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopEverything()
        scope.cancel()
    }

    companion object {
        const val CH_FOREGROUND = "mexc_ai_fg"
        const val CH_SIGNALS = "mexc_ai_signals"
        const val FG_NOTIF_ID = 1001
        const val ACTION_START = "com.mexcai.trader.START"
        const val ACTION_STOP = "com.mexcai.trader.STOP"
        const val ACTION_SCAN_NOW = "com.mexcai.trader.SCAN_NOW"
    }
}
