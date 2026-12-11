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
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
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

        val notif = buildForegroundNotification("4-Core AI v25 ULTRA • ${AppRuntime.brain.detectCurrentSession()}")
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

    private fun refreshTickersAndEvaluateOpenSignals() {
        val tickers = AppRuntime.api.fetchAllTickers()
        if (tickers.isEmpty()) return
        AppRuntime.replaceTickersAtomic(tickers)

        val openSignals = AppRuntime.journal.getOpenForTracking()
        val now = System.currentTimeMillis()
        val maxHoldMs = 48L * 3600L * 1000L
        val settings = AppRuntime.prefs.load()
        val strictPen = if (settings.strictMakerFill) 0.0005 else 0.0

        for (sig in openSignals) {
            val tick = tickers[sig.symbol] ?: continue
            val price = tick.lastPrice
            if (price <= 0.0) continue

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
                    continue
                }
            }

            val baseEntry = if (sig.userEntryPrice > 0.0) sig.userEntryPrice else sig.makerEntryPrice
            if (!baseEntry.isFinite() || baseEntry <= 0.0) continue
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
                    AppRuntime.brain.learnFromOutcome(updated.copy(learned = false), AppRuntime.journal)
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
     * Parallel 4-Coroutine Priority Top-7/Day Scan Pipeline using In-RAM MTF & Funding30 Cache.
     */
    private suspend fun runSingleMarketScan() {
        if (!scanInProgress.compareAndSet(false, true)) return
        val startMs = System.currentTimeMillis()
        try {
            val settings = AppRuntime.prefs.load()
            if (settings.pcBroadcastEnabled && AppRuntime.pcServerUrl.isBlank()) {
                pcServer?.start(settings.pcPort)
            } else if (!settings.pcBroadcastEnabled && AppRuntime.pcServerUrl.isNotBlank()) {
                pcServer?.stop()
            }

            AppRuntime.lastScanStatus = "Паралельний скан MEXC/Binance..."
            AppRuntime.notifyListeners()

            val tickers = AppRuntime.api.fetchAllTickers()
            if (tickers.isNotEmpty()) {
                AppRuntime.replaceTickersAtomic(tickers)
            }
            val tickersSnap = AppRuntime.latestTickers

            val greenCount = tickersSnap.values.count { it.change24hPct > 0.0 }
            val altBreadth = if (tickersSnap.isNotEmpty()) greenCount.toDouble() / tickersSnap.size.toDouble() else 0.5

            val btc1h = AppRuntime.api.fetchKlines("BTCUSDT", "1h", 210)
            if (btc1h.size < 60) {
                AppRuntime.lastScanStatus = "Немає зв'язку з MEXC/Binance API"
                AppRuntime.notifyListeners()
                return
            }

            val (ddShieldActive, ddR, consLosses) = AppRuntime.journal.getDrawdownShieldState()
            val effMaxSlots = if (ddShieldActive && settings.ddShieldEnabled) minOf(3, settings.maxSlots) else settings.maxSlots
            val effMaxSameDir = if (ddShieldActive && settings.ddShieldEnabled) minOf(2, settings.maxSameDir) else settings.maxSameDir

            val rawWatchlist = settings.watchlistCsv
                .split(",")
                .map { it.trim().uppercase(Locale.US).replace("_", "") }
                .filter { it.endsWith("USDT") }
                .distinct()

            var skippedMajors = 0
            val watchlist = if (settings.excludeMajorsAndTradFi) {
                rawWatchlist.filter { sym ->
                    val excl = AssetFilter.isExcluded(sym)
                    if (excl) skippedMajors++
                    !excl
                }
            } else {
                rawWatchlist
            }

            // Parallel evaluation with Semaphore(4) -> 4x faster scans without exchange rate-limit bans
            val sem = Semaphore(4)
            val candidates = coroutineScope {
                watchlist.map { sym ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            if (!AppRuntime.scannerRunning.get()) return@withPermit null
                            if (AppRuntime.journal.hasRecentSignal(sym)) return@withPermit null

                            val c1h = if (sym == "BTCUSDT") btc1h else AppRuntime.api.fetchKlines(sym, "1h", 120)
                            if (c1h.size < 60) return@withPermit null
                            val c4h = AppRuntime.api.fetchKlines(sym, "4h", 60)
                            val fHist = AppRuntime.api.fetchFundingHistoryBps(sym)
                            val obImb = AppRuntime.api.fetchOrderBookImbalance(sym)
                            val tick = tickersSnap[sym]
                            val mexcSym = tick?.mexcSymbol ?: AppRuntime.api.toMexcSymbol(sym)

                            val cand = AppRuntime.brain.evaluateSymbol(
                                symbol = sym,
                                mexcSymbol = mexcSym,
                                candles1h = c1h,
                                candles4h = c4h,
                                btc1h = btc1h,
                                ticker = tick,
                                obImbalance = obImb,
                                altBreadth = altBreadth,
                                settings = settings,
                                fundingHistoryBps = fHist,
                                ddShieldActive = ddShieldActive,
                                openSlots = AppRuntime.journal.countOpenSlots()
                            )
                            delay(55L)
                            if (cand != null && AppRuntime.brain.passesThreshold(cand, settings, ddShieldActive)) cand else null
                        }
                    }
                }.awaitAll().filterNotNull().toMutableList()
            }

            // Priority Ranking (best AI Prob * EV first)
            candidates.sortByDescending { AppRuntime.brain.rankScore(it) }

            var openSlots = AppRuntime.journal.countOpenSlots()
            var openLongs = AppRuntime.journal.countOpenByDirection("LONG")
            var openShorts = AppRuntime.journal.countOpenByDirection("SHORT")
            val dailyFilled = AppRuntime.journal.countFilledOrConfirmedLast24h()
            var sniperBypassUsed = AppRuntime.journal.countSniperBypassLast24h()
            val maxSniperBypassPer24h = 3
            var admittedCount = 0
            var sniperAdmitted = 0

            for (cand in candidates) {
                if (openSlots >= effMaxSlots) break
                if (cand.direction == "LONG" && openLongs >= effMaxSameDir) continue
                if (cand.direction == "SHORT" && openShorts >= effMaxSameDir) continue

                val overDailyCap = dailyFilled >= settings.dailyTarget
                var finalCand = cand
                if (overDailyCap) {
                    val canSniperBypass = settings.sniperBypassEnabled &&
                        cand.isSniperBypassEligible() &&
                        sniperBypassUsed < maxSniperBypassPer24h
                    if (!canSniperBypass) {
                        // Do NOT break: a subsequent candidate in NY_PM might qualify as A+ SNIPER (P >= 70%)
                        continue
                    }
                    finalCand = cand.copy(
                        sniperBypass = true,
                        note = "🎯 A+ SNIPER NY_PM Bypass (поверх ліміту)"
                    )
                    sniperBypassUsed++
                    sniperAdmitted++
                }

                AppRuntime.journal.addOrUpdateSignal(finalCand)
                AppRuntime.selectedOverlaySignalId = finalCand.id
                admittedCount++
                openSlots++
                if (finalCand.direction == "LONG") openLongs++ else openShorts++

                AppRuntime.telegram.sendNewSignal(settings, finalCand)
                pushSignalNotification(finalCand)
                AppRuntime.notifyListeners()
            }

            AppRuntime.api.clearExpiredCache()
            val durMs = System.currentTimeMillis() - startMs
            AppRuntime.lastScanTime = System.currentTimeMillis()
            AppRuntime.lastScanDurationMs = durMs
            val sess = AppRuntime.brain.detectCurrentSession()
            val ddReason = if (consLosses >= 3 && ddR > -3.5) "${consLosses}L" else "${String.format(Locale.US, "%.1f", ddR)}R"
            val shieldTag = if (ddShieldActive && settings.ddShieldEnabled) " • 🛡 DD($ddReason)" else ""
            val sniperTag = if (sniperAdmitted > 0) " (+${sniperAdmitted}🎯)" else ""
            val secTxt = String.format(Locale.US, "%.1fс", durMs / 1000.0)
            val skipTag = if (skippedMajors > 0) " • Відсіяно: $skippedMajors" else ""
            AppRuntime.lastScanStatus = "OK ($sess • $secTxt) • Mid-Cap: ${watchlist.size} • Канд: ${candidates.size} • Відібрано: $admittedCount$sniperTag$skipTag$shieldTag"
            updateForegroundNotification("$sess • Слоти $openSlots/$effMaxSlots • Fill24h $dailyFilled/${settings.dailyTarget}")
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
            .setContentTitle("MEXC AI Trader v25.1 ULTRA")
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
        val evSign = if (s.expectedEvR >= 0.0) "+" else ""
        val evStr = "$evSign${String.format(Locale.US, "%.2f", s.expectedEvR)}R"
        val marginStr = String.format(Locale.US, "%.1f", s.marginUsdt)
        val sizeStr = String.format(Locale.US, "%.0f", s.positionSizeUsdt)
        val notif = NotificationCompat.Builder(this, CH_SIGNALS)
            .setContentTitle("${if (s.sniperBypass) "🎯 SNIPER " else "⚡ "}${s.symbol} ${s.direction} ${s.aiLeverage}x • $probStr ($evStr)")
            .setContentText("[${s.riskGrade}] Маржа $$marginStr | Поз $$sizeStr | ${s.strategy} | ${s.session}")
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
