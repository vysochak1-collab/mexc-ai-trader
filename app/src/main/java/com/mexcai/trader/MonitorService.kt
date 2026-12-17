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
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs

class MonitorService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var trackerJob: Job? = null
    private var scanJob: Job? = null
    private var pcServer: PcBridgeServer? = null
    private var wsClient: MexcWebSocketClient? = null
    private val scanInProgress = AtomicBoolean(false)
    @Volatile private var pendingRescanAfterSwitch = false

    // Anti-double-trigger guard for high-frequency WebSocket ticks
    private val evaluatingSignalIds = ConcurrentHashMap.newKeySet<String>()
    // Throttle L2 OrderBook early-exit checks to once per 30s per open user trade (zero REST spam)
    private val lastObExitCheckMs = ConcurrentHashMap<String, Long>()
    private val lastTrailingCheckMs = ConcurrentHashMap<String, Long>()
    @Volatile private var lastMacroWarnEventTs: Long = 0L
    @Volatile private var lastAssistRunMs: Long = 0L
    @Volatile private var lastTickEvalMs: Long = 0L
    @Volatile private var lastRestFundingSyncMs: Long = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppRuntime.ensureInit(this)
        createNotificationChannels()
        pcServer = PcBridgeServer(this)
        wsClient = MexcWebSocketClient(
            onTickersReceived = { batch -> handleWsTickers(batch) },
            onStateChanged = { state, isConn, gapMs -> handleWsStateChanged(state, isConn, gapMs) }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                AppRuntime.prefs.setScannerRunningPersisted(false)
                stopEverything()
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_SCAN_NOW -> {
                scope.launch { runSingleMarketScan() }
                return START_STICKY
            }
            ACTION_SYNC_WS -> {
                syncWsSubscriptions()
                return START_STICKY
            }
            ACTION_SWITCH_EXCHANGE -> {
                val ex = AppRuntime.activeExchange()
                lastRestFundingSyncMs = 0L
                if (AppRuntime.scannerRunning.get()) {
                    pendingRescanAfterSwitch = true
                    wsClient?.restartForExchange(ex, collectNeededWsSymbols())
                    updateForegroundNotification("⚡ ${ExchangeConfig.displayName(ex)} WS • Перемикання...")
                    scope.launch { runSingleMarketScan() }
                }
                return START_STICKY
            }
            ACTION_SYNC_PC_BRIDGE -> {
                val sNow = AppRuntime.prefs.load()
                scope.launch(Dispatchers.IO) {
                    if (sNow.pcBroadcastEnabled) {
                        pcServer?.start(sNow.pcPort)
                    } else {
                        pcServer?.stop()
                    }
                    AppRuntime.notifyListeners()
                }
                return START_STICKY
            }
        }

        val settings = AppRuntime.prefs.load()
        scope.launch(Dispatchers.IO) {
            if (settings.pcBroadcastEnabled) {
                pcServer?.start(settings.pcPort)
            } else {
                pcServer?.stop()
            }
            AppRuntime.notifyListeners()
        }

        val notif = buildForegroundNotification("⚡ ${ExchangeConfig.displayName(settings.exchange)} WS v28.0 P4 • ${AppRuntime.brain.detectCurrentSession()}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(FG_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(FG_NOTIF_ID, notif)
        }

        AppRuntime.prefs.setScannerRunningPersisted(true)
        if (AppRuntime.scannerRunning.compareAndSet(false, true)) {
            startLoops()
        } else {
            syncWsSubscriptions()
        }
        AppRuntime.notifyListeners()
        return START_STICKY
    }

    private fun startLoops() {
        // 1) Start Real-Time MEXC Futures WebSocket (with Binance WS backup)
        wsClient?.start(collectNeededWsSymbols(), AppRuntime.activeExchange())

        // 2) Adaptive Tracker Loop:
        //    - When WebSocket is ONLINE: sleeps 60s (low battery!) and only runs TTL expiry & housekeeping.
        //    - When WebSocket is OFFLINE: falls back automatically to 15s REST polling so tracking never stops!
        trackerJob?.cancel()
        trackerJob = scope.launch {
            while (isActive && AppRuntime.scannerRunning.get()) {
                val wsOnline = wsClient?.isConnected() == true
                try {
                    if (wsOnline) {
                        runLowPowerHousekeeping(reconcileCandles = false)
                    } else {
                        refreshTickersViaRestFallback()
                    }
                } catch (_: Exception) {
                }
                delay(if (wsClient?.isConnected() == true) 60_000L else 15_000L)
            }
        }

        // 3) Market Scan Loop (1H/4H/Funding/OI Delta/Structural AI)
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

    private fun collectNeededWsSymbols(): Set<String> {
        val set = LinkedHashSet<String>()
        set.add("BTCUSDT")
        for (sig in AppRuntime.journal.getOpenForTracking()) {
            set.add(sig.symbol)
        }
        val activeChart = AppRuntime.activeChartSymbol
        if (activeChart.isNotBlank()) set.add(activeChart)
        val settings = AppRuntime.prefs.load()
        if (settings.exchange == ExchangeConfig.BYBIT) {
            // Bybit V5 requires per-symbol ticker topics -> include active watchlist
            settings.watchlistCsv
                .split(",")
                .map { it.trim().uppercase(Locale.US).replace("_", "") }
                .filter { it.endsWith("USDT") }
                .take(75)
                .forEach { set.add(it) }
        }
        return set
    }

    private fun syncWsSubscriptions() {
        if (!AppRuntime.scannerRunning.get()) return
        wsClient?.syncSubscriptions(collectNeededWsSymbols())
    }

    private fun handleWsStateChanged(state: String, isConn: Boolean, gapMs: Long) {
        AppRuntime.wsState = state
        AppRuntime.wsConnected = isConn
        AppRuntime.notifyListeners()

        // If WS reconnected after an offline gap > 60s, immediately run 15m Candle Reconciliation!
        if (isConn && gapMs > 60_000L) {
            scope.launch {
                try {
                    runLowPowerHousekeeping(reconcileCandles = true)
                } catch (_: Exception) {
                }
            }
        }
    }

    /**
     * Real-Time WebSocket Tick Handler (millisecond reaction on Maker Fill, TP1, TP/SL, Early Exit & OI Delta!).
     * Zero REST calls on hot path; UI repaints are battery-throttled to 1.5s unless a trade event fires.
     */
    private fun handleWsTickers(batch: List<TickerSnapshot>) {
        if (!AppRuntime.scannerRunning.get()) return
        AppRuntime.updateTickersFromWs(batch)

        val openSignals = AppRuntime.journal.getOpenForTracking()
        if (openSignals.isEmpty()) {
            AppRuntime.notifyListenersThrottled(2500L)
            return
        }

        // Build O(1) lookup only for symbols present in this WS frame
        val updatedBySym = HashMap<String, TickerSnapshot>(batch.size)
        for (snap in batch) updatedBySym[snap.symbol] = snap

        val now = System.currentTimeMillis()
        lastTickEvalMs = now
        val settings = AppRuntime.prefs.load()
        val activeEx = ExchangeConfig.normalize(settings.exchange)
        val btcTick = AppRuntime.getTicker("BTCUSDT")
        var anyStateTransition = false

        for (sig in openSignals) {
            if (ExchangeConfig.normalize(sig.exchange) != activeEx) continue
            val tick = updatedBySym[sig.symbol] ?: updatedBySym[ExchangeConfig.toLinearContractSymbol(sig.symbol)] ?: continue
            val changed = evaluateSingleSignalSafe(
                sig = sig,
                price = tick.lastPrice,
                now = now,
                settings = settings,
                btcTick = btcTick,
                needsCandleReconcile = false,
                allowBlockingIo = false
            )
            if (changed) anyStateTransition = true
        }

        if (anyStateTransition) {
            syncWsSubscriptions()
            AppRuntime.notifyListeners()
        } else {
            AppRuntime.notifyListenersThrottled(1500L)
        }
    }

    /**
     * Low-Power Housekeeping (runs every 60s when WS is online):
     * - Expires unfilled 15m TTL signals even if no fresh tick arrived
     * - Enforces maxHoldHours cap
     * - Performs 15m Candle Reconciliation after network gaps
     */
    private fun runLowPowerHousekeeping(reconcileCandles: Boolean) {
        val now = System.currentTimeMillis()
        val settings = AppRuntime.prefs.load()
        val activeEx = ExchangeConfig.normalize(settings.exchange)
        AppRuntime.checkAndApplyWeeklyAutoCompound()

        val openSignals = AppRuntime.journal.getOpenForTracking()
        val btcTick = AppRuntime.getTicker("BTCUSDT")
        var anyChanged = false

        for (sig in openSignals) {
            if (ExchangeConfig.normalize(sig.exchange) != activeEx) continue
            val price = AppRuntime.getTicker(sig.symbol)?.lastPrice ?: sig.entryPrice
            if (price <= 0.0) continue
            val changed = evaluateSingleSignalSafe(
                sig = sig,
                price = price,
                now = now,
                settings = settings,
                btcTick = btcTick,
                needsCandleReconcile = reconcileCandles,
                allowBlockingIo = true
            )
            if (changed) anyChanged = true
        }

        if (runPeriodicTradeAssist(now, settings, activeEx)) {
            anyChanged = true
        }

        syncWsSubscriptions()
        if (anyChanged) {
            AppRuntime.notifyListeners()
        }
    }

    /**
     * Runs safely on BOTH WS housekeeping and REST fallback (throttled to >= 55s):
     *  - Re-reads fresh open signals AFTER TP/SL evaluation (zero stale snapshot bugs!)
     *  - Macro News Pre-Warning (60 min before US CPI/FOMC/NFP)
     *  - Structural 1H Trailing Stop (EMA20 / 6-bar Swing +/- 0.35 ATR) strictly matched to activeEx
     */
    private fun runPeriodicTradeAssist(now: Long, settings: AppSettings, activeEx: String): Boolean {
        if (now - lastAssistRunMs < 55_000L) return false
        lastAssistRunMs = now
        AppRuntime.checkAndApplyWeeklyAutoCompound()

        val freshOpen = AppRuntime.journal.getOpenForTracking()
        if (freshOpen.isEmpty()) return false
        var anyChanged = false

        if (settings.macroNewsGuardEnabled) {
            val macro = MacroNewsGuard.evaluate(now)
            if ((macro.preWarning || macro.inBlackout) && macro.nextEventTsMs > 0L && macro.nextEventTsMs != lastMacroWarnEventTs) {
                val userOpen = freshOpen.filter { it.userEntered }
                if (userOpen.isNotEmpty()) {
                    lastMacroWarnEventTs = macro.nextEventTsMs
                    val firstSig = userOpen.first()
                    val minsLbl = if (macro.minutesToNext > 0) "через ${macro.minutesToNext} хв" else "ЗАРАЗ"
                    AppRuntime.ioExecutor.execute {
                        AppRuntime.telegram.sendHtml(
                            settings,
                            "<b>📰 МАКРО-ПОПЕРЕДЖЕННЯ ($minsLbl): ${macro.nextEventName}</b>\nУ вас відкрито <b>${userOpen.size}</b> поз. — підтягніть SL у БУ або зменшіть ризик перед новинами! Нові входи тимчасово на паузі."
                        )
                    }
                    pushAdvisoryNotification(firstSig, "📰 ${macro.nextEventName} ($minsLbl): перевірте стопи!")
                }
            }
        }

        if (settings.trailingStopEnabled) {
            for (sig in freshOpen) {
                val isOpenTrail = sig.isOpenTrailStrategy()
                val isFilledNow = sig.userEntered || sig.makerFilled
                if (isOpenTrail) {
                    if (!isFilledNow) continue
                } else {
                    if (!sig.slMovedToBe || !sig.tp1HitRecorded) continue
                }
                if (ExchangeConfig.normalize(sig.exchange) != activeEx) continue
                val prevT = lastTrailingCheckMs[sig.id] ?: 0L
                if (now - prevT < 15L * 60_000L) continue
                lastTrailingCheckMs[sig.id] = now
                val curPx = AppRuntime.getTicker(sig.symbol)?.lastPrice ?: continue
                if (!curPx.isFinite() || curPx <= 0.0) continue
                try {
                    val c1h = AppRuntime.api.fetchKlines(sig.symbol, "1h", 50, exchange = sig.exchange)
                    if (c1h.size < 24) continue
                    val closed = if (c1h.last().time + 3_600_000L > now - 5_000L) c1h.dropLast(1) else c1h
                    if (closed.size < 22) continue
                    val lastClosedPx = closed.last().close
                    var trSum = 0.0
                    val atrStart = (closed.size - 14).coerceAtLeast(1)
                    for (i in atrStart until closed.size) {
                        val b = closed[i]; val prevC = closed[i - 1].close
                        trSum += maxOf(b.high - b.low, maxOf(abs(b.high - prevC), abs(b.low - prevC)))
                    }
                    val atr = (trSum / (closed.size - atrStart).coerceAtLeast(1)).coerceAtLeast(curPx * 0.004)
                    val isL = sig.direction == "LONG"
                    val baseIn = if (sig.userEntryPrice > 0.0) sig.userEntryPrice else sig.makerEntryPrice
                    val origSlDist = abs(baseIn - sig.slPrice).coerceAtLeast(baseIn * 0.005)
                    var workTrailSig = sig

                    val candidateSl: Double
                    val reasonLbl: String
                    if (isOpenTrail) {
                        // v28.0 P4 Exact Backtest Trailing: S1_4H_SQUEEZE = 2.6 ATR, T1_96H_NO_BEAR = 2.2 ATR
                        val trMult = if (sig.strategy == "S1_4H_SQUEEZE") 2.6 else 2.2
                        candidateSl = if (isL) lastClosedPx - atr * trMult else lastClosedPx + atr * trMult
                        reasonLbl = "P4 ${String.format(Locale.US, "%.1f", trMult)} ATR"
                    } else {
                        val curProgR = if (isL) (curPx - baseIn) / origSlDist else (baseIn - curPx) / origSlDist
                        val tpDist = abs(sig.tpPrice - baseIn).coerceAtLeast(origSlDist)
                        val tpProg = if (isL) (curPx - baseIn) / tpDist else (baseIn - curPx) / tpDist
                        val fvgTouched = sig.fvgMagnetPrice > 0.0 && (if (isL) curPx >= sig.fvgMagnetPrice else curPx <= sig.fvgMagnetPrice)
                        val atrMult = when {
                            fvgTouched -> 0.50
                            sig.tp2HitRecorded -> 1.15
                            else -> 1.00
                        }
                        var cSl = if (isL) curPx - atr * atrMult else curPx + atr * atrMult
                        var rLbl = when {
                            fvgTouched -> "FVG 0.5 ATR"
                            sig.tp2HitRecorded -> "Runner 1.15 ATR"
                            else -> "V5 1.0 ATR"
                        }
                        if ((tpProg >= 0.75 || curProgR >= 2.50) && sig.tp1Price > 0.0) {
                            if (isL && sig.tp1Price > cSl && sig.tp1Price < curPx) {
                                cSl = sig.tp1Price; rLbl = "Profit Lock (TP1)"
                            } else if (!isL && sig.tp1Price < cSl && sig.tp1Price > curPx) {
                                cSl = sig.tp1Price; rLbl = "Profit Lock (TP1)"
                            }
                        }
                        candidateSl = cSl; reasonLbl = rLbl
                    }

                    val validTrail = if (isL) {
                        (curPx - candidateSl >= atr * 0.35) && (isOpenTrail || sig.tpPrice <= 0.0 || candidateSl < sig.tpPrice)
                    } else {
                        (candidateSl - curPx >= atr * 0.35) && (isOpenTrail || sig.tpPrice <= 0.0 || candidateSl > sig.tpPrice)
                    }

                    if (validTrail) {
                        val trailed = AppRuntime.journal.updateTrailingSl(sig.id, candidateSl, reasonLbl)
                        if (trailed != null) {
                            workTrailSig = trailed
                            anyChanged = true
                            if (trailed.userEntered) {
                                val pxFmt = if (candidateSl >= 1000.0) String.format(Locale.US, "%.2f", candidateSl) else if (candidateSl >= 1.0) String.format(Locale.US, "%.4f", candidateSl) else String.format(Locale.US, "%.6f", candidateSl)
                                AppRuntime.ioExecutor.execute {
                                    AppRuntime.telegram.sendTradeAdvisory(
                                        settings, trailed,
                                        "📈 ТРЕЙЛІНГ-СТОП ($reasonLbl): ${trailed.symbol} (${trailed.direction})",
                                        "Захисний SL підтягнуто до <code>$pxFmt</code> (ціна <code>$curPx</code>). Переставте стоп на біржі!"
                                    )
                                }
                                pushAdvisoryNotification(trailed, "📈 Трейлінг SL ${trailed.symbol} → $pxFmt")
                            }
                        }
                    }

                    // v28.0 Turtle Pyramiding (+0.5R Add-On): fires once when open winner >= +1.80R AND trailing SL >= BE!
                    if (isOpenTrail && settings.pyramidEnabled && !workTrailSig.pyramidTriggered) {
                        val closedR = if (isL) (lastClosedPx - baseIn) / origSlDist else (baseIn - lastClosedPx) / origSlDist
                        val effSlNow = workTrailSig.effectiveSlPrice()
                        val trailInProfit = if (isL) effSlNow >= baseIn else effSlNow <= baseIn
                        if (closedR >= 1.80 && trailInProfit) {
                            val pyrSig = AppRuntime.journal.markPyramidTriggered(workTrailSig.id, curPx)
                            if (pyrSig != null) {
                                anyChanged = true
                                val addSizeUsd = String.format(Locale.US, "%.1f", pyrSig.positionSizeUsdt * 0.50)
                                val addMarginUsd = String.format(Locale.US, "%.2f", pyrSig.marginUsdt * 0.50)
                                val slFmt = if (effSlNow >= 1000.0) String.format(Locale.US, "%.2f", effSlNow) else if (effSlNow >= 1.0) String.format(Locale.US, "%.4f", effSlNow) else String.format(Locale.US, "%.6f", effSlNow)
                                AppRuntime.ioExecutor.execute {
                                    AppRuntime.telegram.sendTradeAdvisory(
                                        settings, pyrSig,
                                        "🔥 ПІРАМІДА +0.5R (${String.format(Locale.US, "%+.1f", closedR)}R): ${pyrSig.symbol} (${pyrSig.direction})",
                                        "Основна позиція вже в беззбитку (SL <code>$slFmt</code>)! Додайте <b>+50% об'єму</b> за трендом (≈<code>$$addSizeUsd</code> / маржа <code>$$addMarginUsd</code>) по ціні <code>$curPx</code> під той самий спільний трейлінг-стоп <code>$slFmt</code>."
                                    )
                                }
                                pushAdvisoryNotification(pyrSig, "🔥 ПІРАМІДА +0.5R ${pyrSig.symbol}: докинь +50% (SL $slFmt)")
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }
        return anyChanged
    }

    /**
     * Automatic 15s REST Fallback (only active if WebSocket is disconnected / blocked by network).
     */
    private fun refreshTickersViaRestFallback() {
        val settings = AppRuntime.prefs.load()
        val activeEx = ExchangeConfig.normalize(settings.exchange)
        val tickers = AppRuntime.api.fetchAllTickers(activeEx)
        if (tickers.isEmpty()) return
        AppRuntime.replaceTickersAtomic(tickers)

        val openSignals = AppRuntime.journal.getOpenForTracking()
        val now = System.currentTimeMillis()
        val needsCandleReconcile = lastTickEvalMs > 0L && (now - lastTickEvalMs) > 90_000L
        lastTickEvalMs = now
        val btcTick = tickers["BTCUSDT"]

        for (sig in openSignals) {
            if (ExchangeConfig.normalize(sig.exchange) != activeEx) continue
            val tick = tickers[sig.symbol] ?: tickers[ExchangeConfig.toLinearContractSymbol(sig.symbol)] ?: continue
            evaluateSingleSignalSafe(
                sig = sig,
                price = tick.lastPrice,
                now = now,
                settings = settings,
                btcTick = btcTick,
                needsCandleReconcile = needsCandleReconcile,
                allowBlockingIo = true
            )
        }
        runPeriodicTradeAssist(now, settings, activeEx)
        AppRuntime.notifyListeners()
    }

    /**
     * Thread-safe, concurrency-guarded single signal evaluator shared by WebSocket instant ticks,
     * 60s housekeeping, and 15s REST fallback. Returns true if signal state transitioned.
     */
    private fun evaluateSingleSignalSafe(
        sig: SignalRecord,
        price: Double,
        now: Long,
        settings: AppSettings,
        btcTick: TickerSnapshot?,
        needsCandleReconcile: Boolean,
        allowBlockingIo: Boolean
    ): Boolean {
        if (!price.isFinite() || price <= 0.0) return false
        // Prevent two simultaneous WS ticks (50ms apart) from double-processing the same signal
        if (!evaluatingSignalIds.add(sig.id)) return false
        try {
            // Re-read fresh record from journal to avoid stale copies
            val freshSig = AppRuntime.journal.findById(sig.id) ?: return false
            if (freshSig.status != "TRACKING" && freshSig.status != "ACTIVE_USER") return false

            val strictPen = if (settings.strictMakerFill) 0.0005 else 0.0
            var isFilled = freshSig.userEntered || freshSig.makerFilled
            var stateChanged = false

            // Live Maker Limit Order Placement Advisor (evaluates EVERY un-entered TRACKING signal on every WS tick!)
            if (!freshSig.userEntered && freshSig.status == "TRACKING" && freshSig.makerEntryPrice > 0.0) {
                val mk = freshSig.makerEntryPrice
                val isL = freshSig.direction == "LONG"
                // Signed distance to Maker: positive = price still approaching Maker; <= 0 = at or past Maker level
                val signedGapPct = if (isL) ((price - mk) / mk) * 100.0 else ((mk - price) / mk) * 100.0
                val absGapPct = abs(signedGapPct)
                val slDistPct = ((abs(mk - freshSig.slPrice) / mk) * 100.0).coerceAtLeast(0.5)
                val btcChg24 = btcTick?.change24hPct ?: 0.0
                val btcHostile = (isL && btcChg24 <= -3.2) || (!isL && btcChg24 >= 3.2)

                val newStatus: String
                val newLabel: String
                val newScore: Int
                val fmtMk = if (mk >= 1000.0) String.format(Locale.US, "%.2f", mk) else if (mk >= 1.0) String.format(Locale.US, "%.4f", mk) else String.format(Locale.US, "%.6f", mk)

                when {
                    btcHostile -> {
                        newStatus = "CHASE_GUARD"
                        newLabel = "⚠️ ПАУЗА ЛІМІТКИ: сильний рух BTC проти (${String.format(Locale.US, "%+.1f", btcChg24)}%)"
                        newScore = 20
                    }
                    signedGapPct in -0.22..0.16 -> {
                        newStatus = "PLACE_NOW"
                        val tag = if (signedGapPct <= 0.0) "НА РІВНІ MAKER" else "${String.format(Locale.US, "%.2f", absGapPct)}% до Maker"
                        newLabel = "🎯 РОЗМІСТИ ОРДЕР ЗАРАЗ ($tag • $fmtMk)"
                        newScore = (98.0 - absGapPct * 45.0).toInt().coerceIn(85, 99)
                    }
                    signedGapPct < -0.22 && absGapPct < slDistPct * 0.45 -> {
                        newStatus = "PLACE_NOW"
                        newLabel = "🔥 НАЙКРАЩИЙ МОМЕНТ ДЛЯ ВХОДУ (ціна вигідніша за Maker на ${String.format(Locale.US, "%.2f", absGapPct)}%)"
                        newScore = 95
                    }
                    signedGapPct < -0.22 -> {
                        newStatus = "CHASE_GUARD"
                        newLabel = "🛑 НЕ СТАВ ЛІМІТКУ: ціна пішла глибоко до SL (-${String.format(Locale.US, "%.2f", absGapPct)}%)"
                        newScore = 15
                    }
                    signedGapPct <= 0.45 -> {
                        newStatus = "APPROACHING"
                        newLabel = "⚡ ГОТУЙ ЛІМІТКУ (${String.format(Locale.US, "%.2f", signedGapPct)}% до Maker • $fmtMk)"
                        newScore = (82.0 - signedGapPct * 40.0).toInt().coerceIn(65, 84)
                    }
                    else -> {
                        newStatus = "WAIT_PULLBACK"
                        newLabel = "⏳ ЧЕКАЙ ВІДКАТ ДО MAKER (+${String.format(Locale.US, "%.2f", signedGapPct)}% вище)"
                        newScore = (60.0 - signedGapPct * 15.0).toInt().coerceIn(25, 64)
                    }
                }

                val shouldAlertNow = (newStatus == "PLACE_NOW" && !freshSig.entryAlertSent)
                val updTiming = AppRuntime.journal.updateEntryTiming(
                    id = freshSig.id,
                    status = newStatus,
                    label = newLabel,
                    score = newScore,
                    markAlertSent = shouldAlertNow
                )
                if (updTiming != null && updTiming != freshSig) {
                    stateChanged = true
                }
                if (shouldAlertNow) {
                    val szFmt = String.format(Locale.US, "%.1f", freshSig.positionSizeUsdt)
                    AppRuntime.ioExecutor.execute {
                        AppRuntime.telegram.sendTradeAdvisory(
                            settings, freshSig,
                            "🎯 РОЗМІСТИ ОРДЕР ЗАРАЗ: ${freshSig.symbol} (${freshSig.direction} ${freshSig.aiLeverage}x)",
                            "Найкращий момент для лімітки! Ціна підійшла до зони <b>Maker <code>$fmtMk</code></b> (поточна <code>$price</code>). Позиція: <b>$$szFmt</b> • SL: <code>${freshSig.slPrice}</code> • TP: <code>${freshSig.tpPrice}</code>."
                        )
                    }
                    pushAdvisoryNotification(freshSig, "🎯 РОЗМІСТИ ОРДЕР ${freshSig.symbol} @ $fmtMk!")
                }
            }

            if (!isFilled && freshSig.status == "TRACKING") {
                val fillTrigger = if (freshSig.direction == "LONG") {
                    price <= freshSig.makerEntryPrice * (1.0 - strictPen)
                } else {
                    price >= freshSig.makerEntryPrice * (1.0 + strictPen)
                }
                if (fillTrigger) {
                    AppRuntime.journal.markMakerFilled(freshSig.id, freshSig.makerEntryPrice)
                    isFilled = true
                    stateChanged = true
                } else if (now >= freshSig.ttlExpiresAt) {
                    AppRuntime.journal.markOutcome(
                        id = freshSig.id,
                        newStatus = "EXPIRED",
                        exitPrice = price,
                        pnlPct = 0.0,
                        pnlR = 0.0,
                        markLearned = true,
                        note = "TTL 15m Expired (Maker Unfilled)"
                    )
                    return true
                } else {
                    return stateChanged
                }
            }

            val baseEntry = if (freshSig.userEntryPrice > 0.0) freshSig.userEntryPrice else freshSig.makerEntryPrice
            if (!baseEntry.isFinite() || baseEntry <= 0.0) return stateChanged
            val holdRefTs = if (freshSig.makerFilledAt > 0L) freshSig.makerFilledAt else freshSig.createdAt

            var workSig = freshSig
            var effSl = workSig.effectiveSlPrice()
            var hitTp = if (workSig.isOpenTrailStrategy()) false else if (workSig.direction == "LONG") price >= workSig.tpPrice else price <= workSig.tpPrice
            var hitSl = if (workSig.direction == "LONG") price <= effSl else price >= effSl
            var evalPrice = price
            var reconciledNote = ""

            // Auto-eval background TRACKING signals: record structural TP1 (-> SL to BE) & TP2 (-> SL under TP1)
            if (!workSig.userEntered && workSig.status == "TRACKING" && !hitTp && !hitSl) {
                val isL = workSig.direction == "LONG"
                val autoHitTp2 = workSig.tp2Price > 0.0 && !workSig.tp2HitRecorded && (if (isL) price >= workSig.tp2Price else price <= workSig.tp2Price)
                val autoHitTp1 = workSig.tp1Price > 0.0 && !workSig.tp1HitRecorded && (if (isL) price >= workSig.tp1Price else price <= workSig.tp1Price)
                if (autoHitTp2) {
                    AppRuntime.journal.markAutoPartialTpHit(workSig.id, 2, workSig.tp2Price)?.let {
                        workSig = it; effSl = workSig.effectiveSlPrice(); stateChanged = true
                    }
                } else if (autoHitTp1) {
                    AppRuntime.journal.markAutoPartialTpHit(workSig.id, 1, workSig.tp1Price)?.let {
                        workSig = it; effSl = workSig.effectiveSlPrice(); stateChanged = true
                    }
                }
            }

            // 15m Candle Reconciliation after offline/reconnect gaps (including auto-eval TP1->BE progression!)
            if (needsCandleReconcile && allowBlockingIo && !hitTp && !hitSl) {
                val c15 = AppRuntime.api.fetchKlines(workSig.symbol, "15m", 32, bypassCache = true, exchange = workSig.exchange)
                val isL = workSig.direction == "LONG"
                for (bar in c15) {
                    if (bar.time < holdRefTs) continue // skip the bar that began before entry
                    val bSl = if (isL) bar.low <= effSl else bar.high >= effSl
                    if (bSl) {
                        hitSl = true; evalPrice = effSl; reconciledNote = if (workSig.trailingSlActive) "15m Reconcile 📈 Трейл" else if (workSig.slMovedToBe) "15m Reconcile BE" else "15m Reconcile SL"; break
                    }
                    if (!workSig.userEntered && workSig.status == "TRACKING") {
                        if (workSig.tp1Price > 0.0 && !workSig.tp1HitRecorded && (if (isL) bar.high >= workSig.tp1Price else bar.low <= workSig.tp1Price)) {
                            AppRuntime.journal.markAutoPartialTpHit(workSig.id, 1, workSig.tp1Price)?.let {
                                workSig = it; effSl = workSig.effectiveSlPrice(); stateChanged = true
                            }
                        }
                        if (workSig.tp2Price > 0.0 && workSig.tp1HitRecorded && !workSig.tp2HitRecorded && (if (isL) bar.high >= workSig.tp2Price else bar.low <= workSig.tp2Price)) {
                            AppRuntime.journal.markAutoPartialTpHit(workSig.id, 2, workSig.tp2Price)?.let {
                                workSig = it; effSl = workSig.effectiveSlPrice(); stateChanged = true
                            }
                        }
                    }
                    val bTp = if (workSig.isOpenTrailStrategy()) false else if (isL) bar.high >= workSig.tpPrice else bar.low <= workSig.tpPrice
                    if (bTp) {
                        hitTp = true; evalPrice = workSig.tpPrice; reconciledNote = "15m Reconcile TP"; break
                    }
                }
            }

            // Active Trade Management for User-Entered positions (Instant Structural TP1/TP2 + SL->БУ + Early Exit Advisory)
            if (freshSig.userEntered && !hitTp && !hitSl) {
                val curPct = if (freshSig.direction == "LONG") ((price - baseEntry) / baseEntry) * 100.0 else ((baseEntry - price) / baseEntry) * 100.0
                val hitTp2 = freshSig.tp2Price > 0.0 && (if (freshSig.direction == "LONG") price >= freshSig.tp2Price else price <= freshSig.tp2Price)
                val hitTp1 = freshSig.tp1Price > 0.0 && (if (freshSig.direction == "LONG") price >= freshSig.tp1Price else price <= freshSig.tp1Price)
                val p1Pct = if (freshSig.tp1ClosePct > 0) freshSig.tp1ClosePct else 45
                val p2Pct = if (freshSig.tp2ClosePct > 0) freshSig.tp2ClosePct else 35
                val remAfterTp2 = (100 - p1Pct - p2Pct).coerceAtLeast(15)
                val remAfterTp1 = (100 - p1Pct).coerceAtLeast(30)
                val bePx = if (freshSig.breakevenPrice > 0.0) freshSig.breakevenPrice else baseEntry
                val beFmt = if (bePx >= 1000.0) String.format(Locale.US, "%.2f", bePx) else if (bePx >= 1.0) String.format(Locale.US, "%.4f", bePx) else String.format(Locale.US, "%.6f", bePx)
                val tp1Why = freshSig.tp1Reason.ifBlank { "структурний рівень" }
                val tp2Why = freshSig.tp2Reason.ifBlank { "проміжний магніт" }

                if (hitTp2 && !freshSig.tp2AlertSent) {
                    val adv = "💰 TP2 ($tp2Why) — фіксуй $p2Pct%, SL під TP1"
                    AppRuntime.journal.updateTradeAdvisory(freshSig.id, adv, markTp1Sent = true, markTp2Sent = true)
                    stateChanged = true
                    AppRuntime.ioExecutor.execute {
                        AppRuntime.telegram.sendTradeAdvisory(
                            settings, freshSig,
                            "💰 ДОСЯГНУТО TP2 ($tp2Why): ${freshSig.symbol} (${freshSig.direction})",
                            "Рекомендація ШІ (WS Instant): зафіксуйте ще <b>$p2Pct% позиції</b> (ціна <code>$price</code>), підтягніть SL під TP1, залишок <b>$remAfterTp2%</b> ведіть до TP3 <b>${freshSig.tpReason}</b>."
                        )
                    }
                    pushAdvisoryNotification(freshSig, "💰 TP2 ${freshSig.symbol} ($tp2Why): фіксуй $p2Pct%!")
                } else if (hitTp1 && !freshSig.tp1AlertSent) {
                    val adv = "💰 TP1 ($tp1Why) — фіксуй $p1Pct% + SL→БУ $beFmt"
                    AppRuntime.journal.updateTradeAdvisory(freshSig.id, adv, markTp1Sent = true)
                    stateChanged = true
                    val nextLbl = if (freshSig.tp2Price > 0.0) "TP2 ($tp2Why)" else "фіналу (${freshSig.tpReason})"
                    AppRuntime.ioExecutor.execute {
                        AppRuntime.telegram.sendTradeAdvisory(
                            settings, freshSig,
                            "💰 ДОСЯГНУТО TP1 ($tp1Why): ${freshSig.symbol} (${freshSig.direction})",
                            "Рекомендація ШІ (WS Instant): зафіксуйте <b>$p1Pct% позиції</b> (ціна <code>$price</code>) та переведіть <b>SL у БУ (<code>$beFmt</code>)</b>. Залишок <b>$remAfterTp1%</b> ведіть до $nextLbl."
                        )
                    }
                    pushAdvisoryNotification(freshSig, "💰 TP1 ${freshSig.symbol}: фіксуй $p1Pct% + SL→БУ $beFmt!")
                } else if (!freshSig.exitWarnSent && curPct <= -0.35) {
                    val btcChg = btcTick?.change24hPct ?: 0.0
                    val counterBtc = (freshSig.direction == "LONG" && btcChg <= -2.8) || (freshSig.direction == "SHORT" && btcChg >= 2.8)
                    if (counterBtc) {
                        triggerEarlyExitWarning(freshSig, settings, "Тиск BTC проти позиції", curPct)
                        stateChanged = true
                    } else {
                        // Throttle async L2 Order Book early-exit check to once per 30s per open user trade
                        val prevCheck = lastObExitCheckMs[freshSig.id] ?: 0L
                        if (now - prevCheck >= 30_000L) {
                            lastObExitCheckMs[freshSig.id] = now
                            AppRuntime.ioExecutor.execute {
                                val obSnap = AppRuntime.api.fetchOrderBookSnapshot(freshSig.symbol, freshSig.exchange)
                                val counterOb = (freshSig.direction == "LONG" && obSnap.imbalance <= -0.62) || (freshSig.direction == "SHORT" && obSnap.imbalance >= 0.62)
                                if (counterOb) {
                                    triggerEarlyExitWarning(freshSig, settings, "Різкий перекіс L2 стакана проти позиції", curPct)
                                    AppRuntime.notifyListeners()
                                }
                            }
                        }
                    }
                } else if (freshSig.tradeAdvisory.isBlank()) {
                    AppRuntime.journal.updateTradeAdvisory(freshSig.id, "✅ ТРИМАТИ (структура в силі)")
                    stateChanged = true
                }
            }

            // v27.0 (D) Intermediate Half-Risk Cut for S2: at +0.80R before TP1, trim SL from -1.0R to -0.40R
            if (!hitTp && !hitSl && !workSig.tp1HitRecorded && !workSig.slMovedToBe && workSig.strategy == "S2_MTF_4H_SWING_CONT") {
                val origSlD = abs(baseEntry - workSig.slPrice).coerceAtLeast(baseEntry * 0.005)
                val liveR = if (workSig.direction == "LONG") (price - baseEntry) / origSlD else (baseEntry - price) / origSlD
                if (liveR >= 0.80) {
                    val halfSl = if (workSig.direction == "LONG") baseEntry - origSlD * 0.40 else baseEntry + origSlD * 0.40
                    AppRuntime.journal.updateTrailingSl(workSig.id, halfSl, "S2 -0.4R Захист")?.let {
                        workSig = it; effSl = workSig.effectiveSlPrice(); stateChanged = true
                    }
                }
            }

            // v27.0 (B) 10h Time-Stop for sluggish S1/S4 trades that never hit TP1 and sit <= +0.10R
            val ageMs = now - holdRefTs
            val origSlForTs = abs(baseEntry - workSig.slPrice).coerceAtLeast(baseEntry * 0.005)
            val curRForTs = if (workSig.direction == "LONG") (price - baseEntry) / origSlForTs else (baseEntry - price) / origSlForTs
            val sluggishTimeStop = !hitTp && !hitSl &&
                (workSig.strategy == "S1_NY_PM_FUNDING_DRIFT" || workSig.strategy == "S4_ASIA_RANGE_REVERT") &&
                !workSig.tp1HitRecorded &&
                ageMs >= 10L * 3600L * 1000L &&
                curRForTs <= 0.10

            if (sluggishTimeStop && workSig.userEntered && !workSig.exitWarnSent) {
                triggerEarlyExitWarning(workSig, settings, "⏳ Тайм-стоп 10h: млявий рух (${String.format(Locale.US, "%+.2f", curRForTs)}R)", curRForTs * (origSlForTs / baseEntry) * 100.0)
                stateChanged = true
            }

            val sigMaxHoldMs = freshSig.maxHoldHours.coerceIn(24, 240).toLong() * 3600L * 1000L
            val expiredHold = (ageMs >= sigMaxHoldMs) || (sluggishTimeStop && !workSig.userEntered)

            if (hitTp || hitSl || expiredHold) {
                val finalPx = evalPrice
                val accFund = if (settings.fundingInPnlEnabled) workSig.estimateFundingAccrualPct(now) else 0.0
                val (wPct, wR, wUsdt) = workSig.computeWeightedOutcome(
                    finalExitPrice = finalPx,
                    finalIsTakerExit = hitSl || expiredHold,
                    includeFunding = settings.fundingInPnlEnabled,
                    exitTsMs = now
                )
                val status = when {
                    hitTp -> "WIN"
                    hitSl && workSig.slMovedToBe -> if (wPct >= 0.0) "WIN" else "LOSS"
                    hitSl -> "LOSS"
                    else -> if (wPct > 0.0) "WIN" else "LOSS"
                }
                val partTag = when {
                    workSig.tp2HitRecorded -> " [TP1+TP2]"
                    workSig.tp1HitRecorded -> " [TP1+БУ]"
                    else -> ""
                }
                val outcomeNote = when {
                    reconciledNote.isNotBlank() -> "$reconciledNote$partTag"
                    expiredHold -> "${freshSig.maxHoldHours}h Auto-Eval$partTag"
                    hitSl && workSig.trailingSlActive -> "WS 📈 Трейлінг SL Hit$partTag"
                    hitSl && workSig.slMovedToBe -> "WS SL→БУ Hit$partTag"
                    else -> "WS Auto $status Hit$partTag"
                }
                val updated = AppRuntime.journal.markOutcome(
                    id = freshSig.id,
                    newStatus = status,
                    exitPrice = finalPx,
                    pnlPct = wPct,
                    pnlR = wR,
                    markLearned = true,
                    note = outcomeNote,
                    pnlUsdt = wUsdt,
                    accruedFundingPct = accFund
                )
                if (updated != null) {
                    lastObExitCheckMs.remove(freshSig.id)
                    lastTrailingCheckMs.remove(freshSig.id)
                    AppRuntime.ioExecutor.execute {
                        if (updated.learned) AppRuntime.brain.learnFromOutcome(updated.copy(learned = false), AppRuntime.journal)
                        val stats = AppRuntime.journal.getSummaryStats()
                        AppRuntime.telegram.sendOutcome(
                            settings = settings,
                            s = updated,
                            wrPct = stats.optDouble("winrate", 0.0),
                            learnedCount = AppRuntime.brain.toBrainJson().optInt("learnedTrades", 0)
                        )
                    }
                    return true
                }
            }
            return stateChanged
        } finally {
            evaluatingSignalIds.remove(sig.id)
        }
    }

    private fun triggerEarlyExitWarning(sig: SignalRecord, settings: AppSettings, reason: String, curPct: Double) {
        val adv = "⚠️ $reason — перевір вихід"
        AppRuntime.journal.updateTradeAdvisory(sig.id, adv, markExitWarnSent = true)
        AppRuntime.ioExecutor.execute {
            AppRuntime.telegram.sendTradeAdvisory(
                settings, sig,
                "⚠️ РАННІЙ СИГНАЛ ВИХОДУ: ${sig.symbol} (${sig.direction})",
                "Причина: <b>$reason</b> (поточний PnL: ${String.format(Locale.US, "%.2f", curPct)}%). Оцініть часткове або повне закриття."
            )
        }
        pushAdvisoryNotification(sig, "⚠️ ${sig.symbol}: $reason")
    }

    /**
     * Parallel 4-Coroutine Priority Top-7/Day Scan Pipeline using In-RAM MTF, Funding30 & WS-fed OI Delta Cache.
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

            val scanExchange = settings.exchange
            val exLabel = ExchangeConfig.displayName(scanExchange)
            AppRuntime.lastScanStatus = "Паралельний скан $exLabel..."
            AppRuntime.notifyListeners()

            // Always refresh REST fundingRate/nextFundingTime/volume24h at least every 3 min (even when WS is online!)
            val wsOnlineNow = wsClient?.isConnected() == true
            val needRestMeta = !wsOnlineNow || AppRuntime.latestTickers.size < 80 || (startMs - lastRestFundingSyncMs) >= 180_000L
            if (needRestMeta) {
                val tickers = AppRuntime.api.fetchAllTickers(scanExchange)
                if (tickers.isNotEmpty()) {
                    AppRuntime.mergeRestMetadata(tickers, preserveWsPrice = wsOnlineNow)
                    lastRestFundingSyncMs = System.currentTimeMillis()
                }
            }
            val tickersSnap = HashMap(AppRuntime.latestTickers)

            val greenCount = tickersSnap.values.count { it.change24hPct > 0.0 }
            val altBreadth = if (tickersSnap.isNotEmpty()) greenCount.toDouble() / tickersSnap.size.toDouble() else 0.5

            val btc1h = AppRuntime.api.fetchKlines("BTCUSDT", "1h", 210, exchange = scanExchange)
            if (btc1h.size < 60) {
                AppRuntime.lastScanStatus = "Немає зв'язку з $exLabel API"
                AppRuntime.notifyListeners()
                return
            }

            val nowScanMs = System.currentTimeMillis()
            val closedBtcForRegime = if (btc1h.size >= 3 && btc1h.last().time + 3_600_000L > nowScanMs - 5_000L) btc1h.dropLast(1) else btc1h
            val macroRegime = MarketRegimeEngine.detectMacroRegime(closedBtcForRegime, altBreadth, settings.s2TargetRr)
            AppRuntime.currentRegime = macroRegime

            val (ddShieldActive, ddR, consLosses) = AppRuntime.journal.getDrawdownShieldState()
            val baseSlots = if (ddShieldActive && settings.ddShieldEnabled) minOf(3, settings.maxSlots) else settings.maxSlots
            val effMaxSlots = baseSlots
            val effMaxSameDir = if (ddShieldActive && settings.ddShieldEnabled) minOf(2, settings.maxSameDir) else settings.maxSameDir

            val rawWatchlist = settings.watchlistCsv
                .split(",")
                .map { it.trim().uppercase(Locale.US).replace("_", "") }
                .filter { it.endsWith("USDT") }
                .distinct()

            var skippedMajors = 0
            val baseWatchlist = if (settings.excludeMajorsAndTradFi) {
                rawWatchlist.filter { sym ->
                    val excl = AssetFilter.isExcluded(sym)
                    if (excl) skippedMajors++
                    !excl
                }
            } else {
                rawWatchlist
            }

            var hotAddedCount = 0
            val watchlist = if (settings.hotCoinsEnabled && tickersSnap.isNotEmpty()) {
                val baseSet = baseWatchlist.toHashSet()
                val hotExtras = tickersSnap.values
                    .asSequence()
                    .filter { t ->
                        t.symbol.endsWith("USDT") &&
                            !baseSet.contains(t.symbol) &&
                            (!settings.excludeMajorsAndTradFi || !AssetFilter.isExcluded(t.symbol)) &&
                            t.volume24h >= settings.minVolume24hUsd
                    }
                    .sortedByDescending { it.volume24h }
                    .take(settings.hotCoinsLimit.coerceIn(0, 200))
                    .map { it.symbol }
                    .toList()
                hotAddedCount = hotExtras.size
                baseWatchlist + hotExtras
            } else {
                baseWatchlist
            }

            val sem = Semaphore(10)
            val candidates = coroutineScope {
                watchlist.map { sym ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            if (!AppRuntime.scannerRunning.get() || AppRuntime.activeExchange() != scanExchange) return@withPermit null
                            if (AppRuntime.journal.hasRecentSignal(sym)) return@withPermit null

                            if (AssetFilter.isDelisted(sym)) return@withPermit null
                            val preTick = tickersSnap[sym] ?: tickersSnap[ExchangeConfig.toLinearContractSymbol(sym)]
                            if (tickersSnap.size >= 40 && (preTick == null || preTick.lastPrice <= 0.0)) {
                                return@withPermit null
                            }
                            if (preTick != null && preTick.volume24h > 0.0 && preTick.volume24h < settings.minVolume24hUsd) {
                                return@withPermit null
                            }

                            // v28.0 Fast 250-Coin Scan: fetch 1H+4H first (2m/10m cached), fetch OB/OI ONLY on triggered breakouts!
                            val c1h = if (sym == "BTCUSDT") btc1h else AppRuntime.api.fetchKlines(sym, "1h", 210, exchange = scanExchange)
                            if (c1h.size < 60) return@withPermit null
                            val c4h = AppRuntime.api.fetchKlines(sym, "4h", 60, exchange = scanExchange)
                            val tick = tickersSnap[sym] ?: tickersSnap[ExchangeConfig.toLinearContractSymbol(sym)]
                            val mexcSym = tick?.mexcSymbol ?: AppRuntime.api.toExchangePair(sym, settings.exchange)

                            val preCand = AppRuntime.brain.evaluateSymbol(
                                symbol = sym,
                                mexcSymbol = mexcSym,
                                candles1h = c1h,
                                candles4h = c4h,
                                btc1h = btc1h,
                                ticker = tick,
                                obImbalance = 0.0,
                                altBreadth = altBreadth,
                                settings = settings,
                                fundingHistoryBps = emptyList(),
                                ddShieldActive = ddShieldActive,
                                openSlots = AppRuntime.journal.countOpenSlots(),
                                macroRegime = macroRegime,
                                obSnapshot = null,
                                oiDeltaPct = 0.0,
                                btcLivePrice = AppRuntime.getTicker("BTCUSDT")?.lastPrice ?: 0.0
                            )
                            delay(10L)
                            if (preCand != null && AppRuntime.brain.passesThreshold(preCand, settings, ddShieldActive, macroRegime.thresholdBoost)) {
                                // Only now fetch live L2 Order Book spread + OI delta for actual breakout candidates!
                                val obSnap = AppRuntime.api.fetchOrderBookSnapshot(sym, scanExchange)
                                if (obSnap.spreadPct > 0.0 && obSnap.spreadPct > settings.maxSpreadPct) {
                                    return@withPermit null
                                }
                                val oiDelta = AppRuntime.api.fetchOiDelta1hPct(sym, scanExchange)
                                val enriched = preCand.copy(
                                    obImbalance = obSnap.imbalance,
                                    spreadPct = obSnap.spreadPct,
                                    oiDeltaPct = oiDelta
                                )
                                if (settings.m15KnifeGuardEnabled) {
                                    val c15 = AppRuntime.api.fetchKlines(sym, "15m", 24, exchange = scanExchange)
                                    if (!AppRuntime.brain.passes15mAntiKnife(c15, enriched.direction)) {
                                        return@withPermit null
                                    }
                                }
                                enriched
                            } else null
                        }
                    }
                }.awaitAll().filterNotNull().toMutableList()
            }

            if (AppRuntime.activeExchange() != scanExchange) return
            candidates.sortByDescending { AppRuntime.brain.rankScore(it) }

            var openSlots = AppRuntime.journal.countOpenSlots()
            var openLongs = AppRuntime.journal.countOpenByDirection("LONG")
            var openShorts = AppRuntime.journal.countOpenByDirection("SHORT")
            var openLongBeta = AppRuntime.journal.sumOpenBtcBetaByDirection("LONG")
            var openShortBeta = AppRuntime.journal.sumOpenBtcBetaByDirection("SHORT")
            val effMaxDirBeta = if (ddShieldActive && settings.ddShieldEnabled) minOf(1.85, settings.maxDirBtcBeta) else settings.maxDirBtcBeta
            val dailyFilled = AppRuntime.journal.countFilledOrConfirmedLast24h()
            var sniperBypassUsed = AppRuntime.journal.countSniperBypassLast24h()
            val maxSniperBypassPer24h = 3
            var admittedCount = 0
            var sniperAdmitted = 0
            val dailyLossState = AppRuntime.journal.getDailyLossState(settings.depositUsdt, settings.dailyLossCapR, settings.dailyLossCapPct)
            val dailyCapBlocked = settings.dailyLossCapEnabled && dailyLossState.active
            val macroStatus = MacroNewsGuard.evaluate()
            val macroBlocked = settings.macroNewsGuardEnabled && macroStatus.inBlackout

            val openSymbolsSet = AppRuntime.journal.getOpenForTracking().map { it.symbol }.toHashSet()
            val localHour = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
            val sleepBlocked = settings.sleepGuardEnabled && (localHour in 0..7)

            for (cand in candidates) {
                if (dailyCapBlocked || macroBlocked || sleepBlocked) break
                if (AppRuntime.journal.checkV269EntryBlockReason(cand) != null) continue
                if (!cand.passesMinGrade(settings.minSignalGrade)) continue
                if (openSymbolsSet.contains(cand.symbol)) continue
                if (openSlots >= effMaxSlots) break
                if (cand.direction == "LONG" && openLongs >= effMaxSameDir) continue
                if (cand.direction == "SHORT" && openShorts >= effMaxSameDir) continue

                // Portfolio Net BTC-Beta Cap: prevents 3 simultaneous 2x-beta correlated bets in one direction!
                val candBetaExp = cand.btcPortfolioExposure()
                if (settings.btcCorrGuardEnabled && !cand.isOpenTrailStrategy()) {
                    if (cand.direction == "LONG" && openLongs > 0 && openLongBeta + candBetaExp > effMaxDirBeta) continue
                    if (cand.direction == "SHORT" && openShorts > 0 && openShortBeta + candBetaExp > effMaxDirBeta) continue
                }

                val overDailyCap = dailyFilled >= settings.dailyTarget
                var finalCand = cand
                if (overDailyCap) {
                    val canSniperBypass = settings.sniperBypassEnabled &&
                        cand.isSniperBypassEligible() &&
                        sniperBypassUsed < maxSniperBypassPer24h
                    if (!canSniperBypass) {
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
                openSymbolsSet.add(finalCand.symbol)
                AppRuntime.selectedOverlaySignalId = finalCand.id
                admittedCount++
                openSlots++
                if (finalCand.direction == "LONG") {
                    openLongs++
                    openLongBeta += candBetaExp
                } else {
                    openShorts++
                    openShortBeta += candBetaExp
                }

                AppRuntime.telegram.sendNewSignal(settings, finalCand)
                pushSignalNotification(finalCand)
                AppRuntime.notifyListeners()
            }

            // Immediately subscribe WebSocket high-freq stream to any newly admitted signals!
            syncWsSubscriptions()

            AppRuntime.api.clearExpiredCache()
            val durMs = System.currentTimeMillis() - startMs
            AppRuntime.lastScanTime = System.currentTimeMillis()
            AppRuntime.lastScanDurationMs = durMs
            val sess = AppRuntime.brain.detectCurrentSession()
            val ddReason = if (consLosses >= 3 && ddR > -3.5) "${consLosses}L" else "${String.format(Locale.US, "%.1f", ddR)}R"
            val shieldTag = if (ddShieldActive && settings.ddShieldEnabled) " • 🛡 DD($ddReason)" else ""
            val dCapTag = if (dailyCapBlocked) " • 🛑 ДЕНЬ СТОП (${String.format(Locale.US, "%.1f", dailyLossState.sumR24h)}R)" else ""
            val macroTag = if (macroBlocked) " • 📰 МАКРО-ПАУЗА (${macroStatus.activeEventName})" else ""
            val sniperTag = if (sniperAdmitted > 0) " (+${sniperAdmitted}🎯)" else ""
            val secTxt = String.format(Locale.US, "%.1fс", durMs / 1000.0)
            val skipTag = if (skippedMajors > 0) " • Відсіяно: $skippedMajors" else ""
            val hotTag = if (hotAddedCount > 0) " (+${hotAddedCount}🔥)" else ""
            val wsTag = if (AppRuntime.wsConnected) "⚡WS" else "REST"
            AppRuntime.lastScanStatus = "OK ($exLabel $wsTag • $sess • ${macroRegime.labelUk} • $secTxt) • Пул: ${watchlist.size}$hotTag • Канд: ${candidates.size} • Відібрано: $admittedCount$sniperTag$skipTag$shieldTag$dCapTag$macroTag"
            updateForegroundNotification("$wsTag • ${macroRegime.labelUk} ($sess) • Слоти $openSlots/$effMaxSlots • Fill24h $dailyFilled/${settings.dailyTarget}")
            AppRuntime.notifyListeners()
        } finally {
            scanInProgress.set(false)
            if (pendingRescanAfterSwitch && AppRuntime.scannerRunning.get()) {
                pendingRescanAfterSwitch = false
                scope.launch { runSingleMarketScan() }
            }
        }
    }

    private fun stopEverything() {
        AppRuntime.scannerRunning.set(false)
        wsClient?.stop()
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
                "Фоновий сканер AI Trader",
                NotificationManager.IMPORTANCE_LOW
            )
            val sniperChan = NotificationChannel(
                CH_SIGNALS,
                "🔥 Пріоритетні (A+ SNIPER, TP1→БУ, Трейлінг, Ризик)",
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                enableVibration(true)
                vibrationPattern = longArrayOf(0L, 260L, 120L, 260L)
            }
            val stdChan = NotificationChannel(
                CH_SIGNALS_STD,
                "📡 Стандартні сигнали (B / C)",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                enableVibration(false)
            }
            nm.createNotificationChannel(fgChan)
            nm.createNotificationChannel(sniperChan)
            nm.createNotificationChannel(stdChan)
        }
    }

    private fun buildForegroundNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH_FOREGROUND)
            .setContentTitle("${ExchangeConfig.displayName(AppRuntime.activeExchange())} AI Trader v28.0 P4 PRO")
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
        val marginStr = String.format(Locale.US, "%.1f", s.marginUsdt)
        val sizeStr = String.format(Locale.US, "%.0f", s.positionSizeUsdt)
        val rrTag = if (s.targetRr >= 2.0) "1:${String.format(Locale.US, "%.1f", s.targetRr).replace(".0", "")} SWING" else "P_S86"
        val isPriority = s.riskGrade.startsWith("A") || s.sniperBypass
        val chanId = if (isPriority) CH_SIGNALS else CH_SIGNALS_STD
        val notif = NotificationCompat.Builder(this, chanId)
            .setContentTitle("${if (s.sniperBypass) "🎯 SNIPER " else "⚡ "}${s.symbol} ${s.direction} ${s.aiLeverage}x • $rrTag ($probStr)")
            .setContentText("${if (s.entryTimingStatus == "PLACE_NOW") "🎯 РОЗМІСТИ ОРДЕР ЗАРАЗ! " else ""}Ціль: ${s.tpReason} | Маржа $$marginStr | Поз $$sizeStr")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(s.id.hashCode(), notif)
    }

    private fun pushAdvisoryNotification(s: SignalRecord, title: String) {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, (s.id + "_adv").hashCode(), openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CH_SIGNALS)
            .setContentTitle(title)
            .setContentText("${s.strategy} | ${s.tradeAdvisory}")
            .setSmallIcon(android.R.drawable.ic_dialog_alert)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify((s.id + "_adv").hashCode(), notif)
    }

    override fun onDestroy() {
        stopEverything()
        wsClient?.shutdown()
        wsClient = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CH_FOREGROUND = "mexc_ai_fg"
        const val CH_SIGNALS = "mexc_ai_signals"
        const val CH_SIGNALS_STD = "mexc_ai_signals_std"
        const val FG_NOTIF_ID = 1001
        const val ACTION_START = "com.mexcai.trader.START"
        const val ACTION_STOP = "com.mexcai.trader.STOP"
        const val ACTION_SCAN_NOW = "com.mexcai.trader.SCAN_NOW"
        const val ACTION_SYNC_WS = "com.mexcai.trader.SYNC_WS"
        const val ACTION_SWITCH_EXCHANGE = "com.mexcai.trader.SWITCH_EXCHANGE"
        const val ACTION_SYNC_PC_BRIDGE = "com.mexcai.trader.SYNC_PC_BRIDGE"
    }
}
