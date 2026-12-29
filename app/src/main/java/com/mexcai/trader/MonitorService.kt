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
import android.os.PowerManager
import androidx.core.content.ContextCompat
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
    private var stockJob: Job? = null
    private var pcServer: PcBridgeServer? = null
    private var wsClient: MexcWebSocketClient? = null
    private var wakeLock: PowerManager.WakeLock? = null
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
    // v28.10: positions left open before a restart/reboot must be replayed once from candles
    @Volatile private var startupReconciled = false
    private val lastReconciledAtMs = ConcurrentHashMap<String, Long>()
    private val lastReplaySucceeded = ConcurrentHashMap<String, Boolean>()
    @Volatile private var lastRestFundingSyncMs: Long = 0L
    @Volatile private var lastAlarm15RSentAt: Long = 0L
    @Volatile private var lastVolRsSyncMs: Long = 0L
    @Volatile private var lastSpotSyncUtcDay: String = ""
    @Volatile private var lastSpotAttemptMs: Long = 0L
    @Volatile private var cachedSpotCandidates: List<SpotCoinCandidate> = emptyList()
    @Volatile private var cachedBrokenEma25: List<String> = emptyList()
    @Volatile private var cachedSpotNQual: Int = 0
    @Volatile private var lastSpotEma25AlertKey: String = ""
    @Volatile private var lastFundingRefineMs: Long = 0L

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
                // The list of alts belongs to the previous exchange
                lastSpotSyncUtcDay = ""
                lastSpotAttemptMs = 0L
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

        val notif = buildForegroundNotification("⚡ ${ExchangeConfig.displayName(settings.exchange)} WS v${BuildConfig.VERSION_NAME} • ${AppRuntime.brain.detectCurrentSession()}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(FG_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(FG_NOTIF_ID, notif)
        }

        acquireWakeLockSafe()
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
                // v28.20: renewed here as well, so a stream that is down for more than 12 hours does not let the phone fall asleep
                acquireWakeLockSafe()
                try {
                    if (wsOnline) {
                        runLowPowerHousekeeping(reconcileCandles = !startupReconciled)
                    } else {
                        refreshTickersViaRestFallback()
                    }
                } catch (_: Exception) {
                }
                delay(if (wsClient?.isConnected() == true) 60_000L else 15_000L)
            }
        }

        // v28.18: the "Акції" tab lives in its own loop, a slow crypto scan does not delay it and the other way round
        stockJob?.cancel()
        stockJob = scope.launch {
            while (isActive && AppRuntime.scannerRunning.get()) {
                val wait = try { AppRuntime.stocks.step() } catch (_: Exception) { 30_000L }
                delay(wait.coerceIn(3_000L, 60_000L))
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
                try {
                    checkForAppUpdate(AppRuntime.prefs.load())
                } catch (_: Exception) {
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
        acquireWakeLockSafe()
        val now = System.currentTimeMillis()
        val settings = AppRuntime.prefs.load()
        val activeEx = ExchangeConfig.normalize(settings.exchange)
        AppRuntime.checkAndApplyMonthlyHwmCompound()
        AppRuntime.checkAndApplyAnnualVaultTransfer()
        AppRuntime.telegram.flushPending(settings)

        val openSignals = AppRuntime.journal.getOpenForTracking()
        val btcTick = AppRuntime.getTicker("BTCUSDT")
        var anyChanged = false

        var allStartupOk = AppRuntime.latestTickers.isNotEmpty()
        for (sig in openSignals) {
            if (ExchangeConfig.normalize(sig.exchange) != activeEx) continue
            // v28.10: no ticker -> skip. Falling back to entryPrice "hit" every stop already trailed into profit.
            // v28.12: the stream may not carry this coin (e.g. while the backup exchange is connected). A frozen price
            // would never reach the stop, so a price older than 45s is requested directly.
            var tick = AppRuntime.getTicker(sig.symbol)
            if (tick == null || now - tick.priceTsMs > 45_000L) {
                AppRuntime.api.fetchLiveTicker(sig.symbol, activeEx)?.let {
                    AppRuntime.updateSingleTicker(sig.symbol, it)
                    tick = it
                }
            }
            val price = tick?.lastPrice
            if (price == null || price <= 0.0) {
                if (reconcileCandles) allStartupOk = false
                continue
            }
            val changed = evaluateSingleSignalSafe(
                sig = sig,
                price = price,
                now = now,
                settings = settings,
                btcTick = btcTick,
                needsCandleReconcile = reconcileCandles,
                allowBlockingIo = true
            )
            if (reconcileCandles && lastReplaySucceeded[sig.id] != true) {
                allStartupOk = false
            }
            if (changed) anyChanged = true
        }
        // v28.11: a failed replay (typical right after a reconnect) also re-arms the retry, not only at startup
        if (reconcileCandles) startupReconciled = allStartupOk

        if (runPeriodicTradeAssist(now, settings, activeEx)) {
            anyChanged = true
        }
        if (now - lastFundingRefineMs > 600_000L) {
            lastFundingRefineMs = now
            val waiting = AppRuntime.journal.closedWithEstimatedFunding(now).takeLast(5)
            if (waiting.isNotEmpty()) AppRuntime.ioExecutor.execute { waiting.forEach { AppRuntime.refineFunding(it) } }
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
     *  - Trailing stops (S1 2.6 ATR1H, C4 break-even and the low of 60 or 40 4H candles), not between 00:00 and 08:00 Kyiv time (v28.14)
     */
    private fun runPeriodicTradeAssist(now: Long, settings: AppSettings, activeEx: String): Boolean {
        if (now - lastAssistRunMs < 55_000L) return false
        lastAssistRunMs = now
        AppRuntime.checkAndApplyMonthlyHwmCompound()
        AppRuntime.checkAndApplyAnnualVaultTransfer()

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

        if (settings.trailingStopEnabled && !(settings.nightStopsFrozen && NightStops.isFrozen(now))) {
            for (sig in freshOpen) {
                val isOpenTrail = sig.isOpenTrailStrategy()
                val isFlush = sig.isFlush24hStrategy()
                val isFilledNow = sig.userEntered || sig.makerFilled
                if (!isFilledNow) continue
                if (!isOpenTrail && !isFlush && (!sig.slMovedToBe || !sig.tp1HitRecorded)) continue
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
                    val closedRNow = if (isL) (lastClosedPx - baseIn) / origSlDist else (baseIn - lastClosedPx) / origSlDist

                    val canonEng = sig.canonicalEngine()
                    var candidateSl = 0.0
                    var reasonLbl = ""
                    var validTrail = false

                    if (canonEng == "TURTLE_C4") {
                        var bestSl = sig.effectiveSlPrice()
                        val holdTs = maxOf(sig.makerFilledAt, sig.userEnteredAt)
                        val bestR = maxOf(closedRNow, TradeReplay.bestClosedR(closed, holdTs, isL, baseIn, origSlDist, settings.nightStopsFrozen))
                        if (!sig.isInBreakeven() && bestR >= 2.0) {
                            val bePx = baseIn * 1.0010
                            if (bePx > bestSl && bePx < lastClosedPx && bePx < curPx) {
                                bestSl = bePx
                                candidateSl = bePx
                                reasonLbl = "C4 БУ (+2.0R)"
                                validTrail = true
                            }
                        }
                        val c4h = AppRuntime.api.fetchKlines(sig.symbol, "4h", 70, exchange = sig.exchange)
                        val closed4h = if (c4h.size >= 3 && c4h.last().time + 14_400_000L > now - 5_000L) c4h.dropLast(1) else c4h
                        if (closed4h.size >= 60) {
                            // v28.16: 40 candles instead of 60 while EMA50 of BTC is not above EMA200
                            val trailBars = AppRuntime.spotBarbell.c4TrailBars
                            val lowN = closed4h.takeLast(trailBars).minOf { it.low }
                            if (lowN > bestSl * 1.0005 && lowN < lastClosedPx && lowN < curPx) {
                                candidateSl = lowN
                                reasonLbl = if (trailBars == AiBrainEngine.C4_TRAIL_BARS) "C4 Donchian-10D Low" else "C4 мінімум $trailBars свічок 4H"
                                validTrail = true
                            }
                        }
                    } else {
                        val trMult = 2.6
                        candidateSl = if (isL) lastClosedPx - atr * trMult else lastClosedPx + atr * trMult
                        // v28.10: after an outage use the tightest level reached since the entry, as if never interrupted
                        val ratchet = TradeReplay.ratchetAtrTrail(closed, maxOf(sig.makerFilledAt, sig.userEnteredAt), isL, trMult, settings.nightStopsFrozen)
                        val ratchetRoom = if (isL) curPx - ratchet else ratchet - curPx
                        if (ratchet > 0.0 && ratchetRoom >= atr * 0.35) candidateSl = ratchet
                        reasonLbl = "${RiskManager.engineShortTag(sig.strategy)} 2.6 ATR"
                        validTrail = if (isL) {
                            (curPx - candidateSl >= atr * 0.35)
                        } else {
                            (candidateSl - curPx >= atr * 0.35)
                        }
                    }

                    if (validTrail) {
                        val trailed = AppRuntime.journal.updateTrailingSl(sig.id, candidateSl, reasonLbl)
                        if (trailed != null) {
                            workTrailSig = trailed
                            anyChanged = true
                            if (trailed.userEntered) {
                                val pxFmt = PriceFmt.fmt(candidateSl)
                                AppRuntime.ioExecutor.execute {
                                    AppRuntime.telegram.sendTradeAdvisory(
                                        settings, trailed,
                                        "📈 ТРЕЙЛІНГ-СТОП ($reasonLbl): ${trailed.symbol} (${trailed.direction})",
                                        "Захисний SL підтягнуто до <code>$pxFmt</code> (ціна <code>${PriceFmt.fmt(curPx)}</code>). Переставте стоп на біржі!"
                                    )
                                }
                                pushAdvisoryNotification(trailed, "📈 Трейлінг SL ${trailed.symbol} → $pxFmt")
                            }
                        }
                    }

                    // v28.10 2-Step Risk-Free Pyramid Step 1 (+50% at >= +1.80R & SL >= BE):
                    // Auto-evaluated paper signals record immediately; user-entered trades alert first and wait for manual confirm!
                    val needPyr1 = workTrailSig.isPyramidEligible() && settings.pyramidEnabled &&
                        !workTrailSig.pyramidTriggered && (!workTrailSig.userEntered || !workTrailSig.pyramid1AlertSent)
                    if (needPyr1) {
                        val closedR = if (isL) (lastClosedPx - baseIn) / origSlDist else (baseIn - lastClosedPx) / origSlDist
                        val effSlNow = workTrailSig.effectiveSlPrice()
                        val trailInProfit = if (isL) effSlNow >= baseIn else effSlNow <= baseIn
                        if (closedR >= 1.80 && trailInProfit) {
                            val pyrSig = if (workTrailSig.userEntered) {
                                AppRuntime.journal.markPyramidAlertSent(workTrailSig.id, 1, curPx)
                            } else {
                                AppRuntime.journal.markPyramidTriggered(workTrailSig.id, curPx)
                            }
                            if (pyrSig != null) {
                                workTrailSig = pyrSig
                                anyChanged = true
                                val addSizeUsd = String.format(Locale.US, "%.1f", pyrSig.positionSizeUsdt * 0.50)
                                val addMarginUsd = String.format(Locale.US, "%.2f", pyrSig.marginUsdt * 0.50)
                                val slFmt = PriceFmt.fmt(effSlNow)
                                val confirmHint = if (pyrSig.userEntered) " Після добору натисніть «🔥 Підтвердити Пір1» у додатку." else ""
                                AppRuntime.ioExecutor.execute {
                                    AppRuntime.telegram.sendTradeAdvisory(
                                        settings, pyrSig,
                                        "🔥 ПІРАМІДА 1 (+50% • ${String.format(Locale.US, "%+.1f", closedR)}R): ${pyrSig.symbol} (${pyrSig.direction})",
                                        "Основна позиція вже в беззбитку (SL <code>$slFmt</code>)! Додайте <b>+50% об'єму</b> за трендом (≈<code>$$addSizeUsd</code> / маржа <code>$$addMarginUsd</code>) по ціні <code>$curPx</code> під той самий спільний трейлінг-стоп <code>$slFmt</code>.$confirmHint"
                                    )
                                }
                                pushAdvisoryNotification(pyrSig, "🔥 ПІРАМІДА 1 (+50%) ${pyrSig.symbol}: докинь +50% (SL $slFmt)")
                            }
                        }
                    }

                    // v28.10 2-Step Risk-Free Pyramid Step 2 (+35% at >= +3.50R & trail locked >= +1.0R):
                    val needPyr2 = workTrailSig.isPyramidEligible() && settings.pyramidEnabled &&
                        workTrailSig.pyramidTriggered && !workTrailSig.pyramid2Triggered &&
                        (!workTrailSig.userEntered || !workTrailSig.pyramid2AlertSent)
                    if (needPyr2) {
                        val closedR2 = if (isL) (lastClosedPx - baseIn) / origSlDist else (baseIn - lastClosedPx) / origSlDist
                        val effSlNow2 = workTrailSig.effectiveSlPrice()
                        val trailLockedR = if (isL) (effSlNow2 - baseIn) / origSlDist else (baseIn - effSlNow2) / origSlDist
                        if (closedR2 >= 3.50 && trailLockedR >= 1.00) {
                            val pyr2Sig = if (workTrailSig.userEntered) {
                                AppRuntime.journal.markPyramidAlertSent(workTrailSig.id, 2, curPx)
                            } else {
                                AppRuntime.journal.markPyramid2Triggered(workTrailSig.id, curPx)
                            }
                            if (pyr2Sig != null) {
                                anyChanged = true
                                val add2Usd = String.format(Locale.US, "%.1f", pyr2Sig.positionSizeUsdt * 0.35)
                                val add2Mgn = String.format(Locale.US, "%.2f", pyr2Sig.marginUsdt * 0.35)
                                val slFmt2 = PriceFmt.fmt(effSlNow2)
                                val confirmHint2 = if (pyr2Sig.userEntered) " Після добору натисніть «🚀 Підтвердити Пір2» у додатку." else ""
                                AppRuntime.ioExecutor.execute {
                                    AppRuntime.telegram.sendTradeAdvisory(
                                        settings, pyr2Sig,
                                        "🚀 ПІРАМІДА 2 (+35% • ${String.format(Locale.US, "%+.1f", closedR2)}R): ${pyr2Sig.symbol} (${pyr2Sig.direction})",
                                        "Трейл уже зафіксував <b>+${String.format(Locale.US, "%.1f", trailLockedR)}R</b> прибутку (SL <code>$slFmt2</code>)! Безризиково додайте <b>+35% об'єму</b> (≈<code>$$add2Usd</code> / маржа <code>$$add2Mgn</code>) по <code>$curPx</code> під той самий трейлінг-стоп <code>$slFmt2</code>.$confirmHint2"
                                    )
                                }
                                pushAdvisoryNotification(pyr2Sig, "🚀 ПІРАМІДА 2 (+35%) ${pyr2Sig.symbol}: докинь +35% (SL $slFmt2)")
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
        AppRuntime.telegram.flushPending(settings)

        val openSignals = AppRuntime.journal.getOpenForTracking()
        val now = System.currentTimeMillis()
        val needsCandleReconcile = !startupReconciled || (lastTickEvalMs > 0L && (now - lastTickEvalMs) > 90_000L)
        lastTickEvalMs = now
        val btcTick = tickers["BTCUSDT"]

        var allReconciledOk = true
        for (sig in openSignals) {
            if (ExchangeConfig.normalize(sig.exchange) != activeEx) continue
            val tick = tickers[sig.symbol] ?: tickers[ExchangeConfig.toLinearContractSymbol(sig.symbol)]
            if (tick == null || tick.lastPrice <= 0.0) {
                if (needsCandleReconcile) allReconciledOk = false
                continue
            }
            evaluateSingleSignalSafe(
                sig = sig,
                price = tick.lastPrice,
                now = now,
                settings = settings,
                btcTick = btcTick,
                needsCandleReconcile = needsCandleReconcile,
                allowBlockingIo = true
            )
            if (needsCandleReconcile && lastReplaySucceeded[sig.id] != true) {
                allReconciledOk = false
            }
        }
        if (needsCandleReconcile) startupReconciled = allReconciledOk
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
            if (!freshSig.userEntered && freshSig.status == "TRACKING" && freshSig.marketEntry && freshSig.entryPrice > 0.0) {
                val refPx = freshSig.entryPrice
                val isL = freshSig.direction == "LONG"
                val slDist = abs(refPx - freshSig.slPrice).coerceAtLeast(refPx * 0.008)
                val favMove = if (isL) (price - refPx) else (refPx - price)
                val advMove = -favMove
                val favPct = (favMove / refPx) * 100.0
                // The tested entry is only valid within 90 min after the 4H close; later the app must not say "enter now"
                val entryWindowEndMs = (freshSig.createdAt / 14_400_000L) * 14_400_000L + 5_400_000L
                val (mStatus, mLabel, mScore) = when {
                    now > entryWindowEndMs -> Triple("CHASE_GUARD", "⏱ Вікно входу (90 хв) минуло — нову позицію не відкривати", 5)
                    favMove > slDist * 0.85 -> Triple("CHASE_GUARD", "⚠️ ЦІНА ВТЕКЛА (+${String.format(Locale.US, "%.2f", favPct)}%) — не доганяй по ринку", 20)
                    advMove > slDist * 0.55 -> Triple("CHASE_GUARD", "🛑 ЦІНА БІЛЯ СТОПУ (${String.format(Locale.US, "%.2f", favPct)}%)", 18)
                    else -> Triple("PLACE_NOW", "⚡ РИНКОВИЙ ВХІД ЗАРАЗ (${ExchangeConfig.takerFeeLabel(freshSig.exchange, freshSig.symbol)} Taker • відхил. ${String.format(Locale.US, "%+.2f", favPct)}%)", 95)
                }
                val updM = AppRuntime.journal.updateEntryTiming(freshSig.id, mStatus, mLabel, mScore, markAlertSent = false)
                if (updM != null && updM != freshSig) stateChanged = true
            } else if (!freshSig.userEntered && freshSig.status == "TRACKING" && !freshSig.marketEntry && freshSig.makerEntryPrice > 0.0) {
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
                val fmtMk = PriceFmt.fmt(mk)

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
                        note = "TTL 60m Expired (Maker Unfilled)"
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
            var hitTp = when {
                workSig.hasFixedTakeProfit() -> if (workSig.direction == "LONG") price >= workSig.tpPrice else price <= workSig.tpPrice
                workSig.isOpenTrailStrategy() || workSig.isFlush24hStrategy() -> false
                workSig.tpPrice > 0.0 -> if (workSig.direction == "LONG") price >= workSig.tpPrice else price <= workSig.tpPrice
                else -> false
            }
            var hitSl = if (workSig.direction == "LONG") price <= effSl else price >= effSl
            var evalPrice = price
            var reconciledNote = ""

            // v28.10.1 Candle replay after offline/reconnect gaps and app restarts (incremental window + strict API limits).
            // Runs even if live price is already beyond TP/SL, because the order in which levels were hit matters.
            if (needsCandleReconcile && allowBlockingIo) {
                val entryTs = maxOf(holdRefTs, workSig.userEnteredAt)
                val prevRecTs = lastReconciledAtMs[workSig.id] ?: 0L
                val replayFromTs = if (prevRecTs > 0L) maxOf(entryTs, prevRecTs - 3_600_000L) else entryTs
                val spanH = ((now - replayFromTs) / 3_600_000L).coerceIn(0L, 1490L).toInt()
                val lim15 = ((spanH.coerceAtMost(48) + 2) * 4).coerceIn(8, 200)
                val c15 = AppRuntime.api.fetchKlines(workSig.symbol, "15m", lim15, bypassCache = true, exchange = workSig.exchange)
                val c1hOld = if (spanH > 48) {
                    val lim1h = (spanH + 2).coerceIn(50, 1498)
                    AppRuntime.api.fetchKlines(workSig.symbol, "1h", lim1h, bypassCache = true, exchange = workSig.exchange)
                } else emptyList()
                val replayOk = c15.isNotEmpty() && (spanH <= 48 || c1hOld.isNotEmpty())
                lastReplaySucceeded[workSig.id] = replayOk
                if (replayOk) lastReconciledAtMs[workSig.id] = now
                val hit = TradeReplay.replay(
                    bars = TradeReplay.mergeBars(c1hOld, c15),
                    isLong = workSig.direction == "LONG",
                    entryTsMs = replayFromTs,
                    initialSl = workSig.slPrice,
                    activeSl = effSl,
                    activeSlSinceMs = workSig.trailingSlUpdatedAt,
                    fixedTp = if (workSig.hasFixedTakeProfit()) workSig.tpPrice else 0.0
                )
                if (hit != null) {
                    hitTp = hit.isTakeProfit
                    hitSl = !hit.isTakeProfit
                    evalPrice = hit.price
                    reconciledNote = when {
                        hit.isTakeProfit -> "Replay TP"
                        hit.usedTrailedStop -> "Replay 📈 Трейл"
                        else -> "Replay SL"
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
                val beFmt = PriceFmt.fmt(bePx)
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

            val ageMs = now - holdRefTs
            val origSlDistTs = abs(baseEntry - workSig.slPrice).coerceAtLeast(baseEntry * 0.005)
            val liveRNow = if (workSig.direction == "LONG") (price - baseEntry) / origSlDistTs else (baseEntry - price) / origSlDistTs
            val q2TimeStop24h = !hitTp && !hitSl &&
                workSig.canonicalEngine() == "Q2_LONG_BO" &&
                ageMs >= 24L * 3600L * 1000L &&
                liveRNow <= 0.10
            if (q2TimeStop24h && workSig.userEntered && !workSig.exitWarnSent) {
                triggerEarlyExitWarning(
                    workSig, settings,
                    "⏳ Q2 Тайм-стоп 24h: млявий пробій (${String.format(Locale.US, "%+.2f", liveRNow)}R)",
                    liveRNow * (origSlDistTs / baseEntry) * 100.0
                )
                stateChanged = true
            }

            val sigMaxHoldMs = freshSig.maxHoldHours.coerceIn(24, 1440).toLong() * 3600L * 1000L
            val expiredHold = (ageMs >= sigMaxHoldMs) || (q2TimeStop24h && !workSig.userEntered)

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
                    hitSl && workSig.slMovedToBe -> if (wR > 0.0) "WIN" else "LOSS"
                    hitSl -> "LOSS"
                    else -> if (wR > 0.0) "WIN" else "LOSS"
                }
                val partTag = when {
                    workSig.tp2HitRecorded -> " [TP1+TP2]"
                    workSig.tp1HitRecorded -> " [TP1+БУ]"
                    else -> ""
                }
                val outcomeNote = when {
                    reconciledNote.isNotBlank() -> "$reconciledNote$partTag"
                    q2TimeStop24h -> "⏳ Q2 Тайм-стоп 24h (<=+0.1R)"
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
                    lastReconciledAtMs.remove(freshSig.id)
                    lastReplaySucceeded.remove(freshSig.id)
                    // "Place the order now" must not stay in the shade after the trade is over
                    (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(updated.id.hashCode())
                    if (updated.userEntered) {
                        val resTxt = "${String.format(Locale.US, "%+.2f", updated.pnlR)}R • ${String.format(Locale.US, "%+.2f", updated.pnlUsdt)} USDT"
                        if (expiredHold) {
                            pushInfoNotification(updated.id + "_out", "⏳ ${updated.symbol}: закрийте позицію зараз", "Термін утримання (${freshSig.maxHoldHours / 24} діб) вичерпано, стопа біржа не зачепить. Зараз $resTxt", CH_SIGNALS)
                        } else {
                            pushInfoNotification(updated.id + "_out", "${if (updated.pnlR > 0.0) "🏆" else "❌"} ${updated.symbol}: ${if (hitTp) "тейк-профіт" else "стоп"}", "$resTxt. Перевірте, що біржа закрила позицію", CH_SIGNALS)
                        }
                    }
                    AppRuntime.ioExecutor.execute {
                        val exact = AppRuntime.refineFunding(updated)
                        AppRuntime.journal.recalculateOpenRiskPlans(settings)
                        val stats = AppRuntime.journal.getSummaryStats(settings)
                        val engState = AppRuntime.journal.getEngineState(updated.strategy)
                        AppRuntime.telegram.sendOutcome(
                            settings = settings,
                            s = exact,
                            wrPct = stats.optDouble("winrate", 0.0),
                            engState = engState,
                            closeByHand = expiredHold && updated.userEntered
                        )
                        val ddNow = AppRuntime.journal.getDdBrakeStatus(settings)
                        if (ddNow.alarm15RActive && (System.currentTimeMillis() - lastAlarm15RSentAt) >= 12L * 3600L * 1000L) {
                            lastAlarm15RSentAt = System.currentTimeMillis()
                            AppRuntime.telegram.sendHtml(
                                settings,
                                "<b>🚨 ТРИВОГА ПРОСАДКИ (${String.format(Locale.US, "%.1f", ddNow.ddRFromPeak)}R від піку)!</b>\n${if (settings.ddBrakeEnabled) "Увімкнено <b>${ddNow.brakeLabel}</b>." else "Автоматичне гальмо вимкнене: ризик НЕ зменшено."} Перевірте журнал і виконання ордерів."
                            )
                            pushAdvisoryNotification(updated, "🚨 Просадка ${String.format(Locale.US, "%.1f", ddNow.ddRFromPeak)}R! перевірте журнал")
                        }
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

            // Before the tickers: they need the funding interval of each coin
            if (scanExchange == ExchangeConfig.MEXC) { AppRuntime.api.syncMexcTradFiCatalog() }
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

            val btc1h = AppRuntime.api.fetchKlines("BTCUSDT", "1h", 500, exchange = scanExchange)
            if (btc1h.size < 60) {
                AppRuntime.lastScanStatus = "Немає зв'язку з $exLabel API"
                AppRuntime.notifyListeners()
                return
            }

            val nowScanMs = System.currentTimeMillis()
            val closedBtcForRegime = if (btc1h.size >= 3 && btc1h.last().time + 3_600_000L > nowScanMs - 5_000L) btc1h.dropLast(1) else btc1h
            val macroRegime = MarketRegimeEngine.detectMacroRegime(closedBtcForRegime, altBreadth, 3.0)
            AppRuntime.currentRegime = macroRegime
            val m3State = AppRuntime.brain.computeM3MarketState(btc1h, nowScanMs)
            AppRuntime.m3MarketState = m3State

            val btc1d = AppRuntime.api.fetchKlines("BTCUSDT", "1d", AiBrainEngine.BTC_DAYS_TO_LOAD, exchange = scanExchange)
            val liveBtcPx = AppRuntime.getTicker("BTCUSDT")?.lastPrice ?: closedBtcForRegime.lastOrNull()?.close ?: 0.0
            // Give the exchange 10s after 00:00 UTC to publish the closed daily candles. Until then the phase is not
            // recomputed: a new BTC day must not be judged with yesterday's list of alts.
            val dayCandleReady = (nowScanMs % 86_400_000L) >= 10_000L
            if (btc1d.size >= 55 && (dayCandleReady || lastSpotSyncUtcDay.isBlank())) {
                val utcDayNow = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US)
                    .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
                    .format(java.util.Date(nowScanMs))
                val heldSpot = AppRuntime.prefs.getSpotHeld()
                val spotDataStale = utcDayNow != lastSpotSyncUtcDay || nowScanMs - lastVolRsSyncMs >= 6L * 3600L * 1000L
                val needSpotSync = dayCandleReady && spotDataStale && nowScanMs - lastSpotAttemptMs >= 180_000L
                if (needSpotSync) {
                    lastSpotAttemptMs = nowScanMs
                    val top30Alts = tickersSnap.values
                        .asSequence()
                        .filter { it.symbol.endsWith("USDT") && it.symbol != "BTCUSDT" && !AssetFilter.isExcluded(it.symbol) && it.volume24h >= 5_000_000.0 }
                        .sortedByDescending { it.volume24h }
                        .take(30)
                        .toList()
                    val scored = ArrayList<SpotCoinCandidate>()
                    val brokenE25 = ArrayList<String>()
                    var loaded = 0
                    var ema50Known = 0
                    var ema50Above = 0
                    for (tkAlt in top30Alts) {
                        val c1d = AppRuntime.api.fetchKlines(tkAlt.symbol, "1d", 150, exchange = scanExchange)
                        if (c1d.isNotEmpty()) loaded++
                        AppRuntime.brain.isClosedAboveEma50_1d(c1d, nowScanMs)?.let { above ->
                            ema50Known++
                            if (above) ema50Above++
                        }
                        if (AppRuntime.brain.isClosedBelowEma25_1d(c1d, nowScanMs)) {
                            brokenE25.add(tkAlt.symbol)
                        }
                        val fBps8h = tkAlt.fundingRate * 10_000.0 * (8.0 / tkAlt.fundingCycleHours.coerceIn(1, 24).toDouble())
                        val cand = AppRuntime.brain.scoreCleanCPro1d(tkAlt.symbol, c1d, fBps8h, nowScanMs)
                        if (cand != null) scored.add(cand)
                    }
                    // Held coins are checked even after they drop out of the Top-30 by volume
                    for (h in heldSpot) {
                        if (top30Alts.any { it.symbol == h }) continue
                        if (AppRuntime.brain.isClosedBelowEma25_1d(AppRuntime.api.fetchKlines(h, "1d", 150, exchange = scanExchange), nowScanMs)) {
                            brokenE25.add(h)
                        }
                    }
                    // A half-loaded list would understate n_qual for 6 hours: keep the old one and retry in 3 min
                    if (top30Alts.isNotEmpty() && loaded * 10 >= top30Alts.size * 8) {
                        scored.sortByDescending { it.score }
                        cachedSpotNQual = scored.size
                        cachedSpotCandidates = scored
                        cachedBrokenEma25 = brokenE25
                        AppRuntime.altsAboveEma50Pct = if (ema50Known > 0) 100.0 * ema50Above / ema50Known else -1.0
                        lastSpotSyncUtcDay = utcDayNow
                        lastVolRsSyncMs = nowScanMs
                    }
                }
                val prevSchmitt = AppRuntime.prefs.getSpotSchmittOn()
                val alertedSpot = AppRuntime.prefs.getSpotAlerted()
                val prevSkippedC4 = AppRuntime.prefs.getSpotSkippedC4()
                val sb = AppRuntime.brain.computePro3AutopilotState(
                    btc1d = btc1d,
                    liveBtcPrice = liveBtcPx,
                    prevSpotTriggerOn = prevSchmitt,
                    spotCandidates = cachedSpotCandidates,
                    nQualSpot = cachedSpotNQual,
                    brokenEma25Symbols = cachedBrokenEma25,
                    nowMs = nowScanMs,
                    heldSpotSymbols = heldSpot,
                    alertedSpotSymbols = alertedSpot,
                    spotEntryPlan = AppRuntime.prefs.getSpotEntryPlan(),
                    safeProfile = settings.safeProfileEnabled,
                    openC4Count = AppRuntime.journal.countOpenByEngine("TURTLE_C4"),
                    spotSkipC4Count = settings.spotSkipC4Count,
                    prevSpotSkippedC4 = prevSkippedC4,
                    nQualKnown = lastSpotSyncUtcDay.isNotBlank(),
                    c4CalmRisk = settings.c4CalmRiskEnabled,
                    declineRules = settings.declineRulesEnabled
                )
                // v28.12: what to do with the coins is said explicitly, and it no longer depends on the app having
                // been running: an exit that happened while the phone was off used to pass without any message.
                var spotActionHtml = ""
                var spotActionPush = ""
                if (sb.spotTriggerOn != prevSchmitt) {
                    if (sb.spotTriggerOn && sb.spotSkippedC4 > 0) {
                        spotActionHtml = "<b>⏸ СПОТ ПРОПУЩЕНО</b>\nВідкритих угод Turtle-C4: ${sb.spotSkippedC4} (правило: ${settings.spotSkipC4Count} і більше). Монети не купувати, капітал лишається в USDT до наступного циклу."
                        spotActionPush = "⏸ Спот пропущено: угод C4 ${sb.spotSkippedC4}"
                    } else if (sb.spotTriggerOn) {
                        spotActionHtml = "<b>🟢 СПОТ: КУПИТИ</b>\n${sb.spotPlanUk}"
                        spotActionPush = "🟢 Спот: купити за планом"
                    } else if (prevSkippedC4 > 0) {
                        spotActionHtml = "<b>ℹ️ Спот-фаза завершилась</b>\nЦикл був пропущений, продавати нічого."
                    } else {
                        val notRotated = heldSpot.filter { it !in alertedSpot }.map { it.removeSuffix("USDT") }
                        val coins = (listOf("BTC") + notRotated).joinToString(", ")
                        spotActionHtml = "<b>🔴 СПОТ: ПРОДАТИ ВСЕ → USDT</b>\nКуплене за планом: $coins. Причина: BTC закрив день на рівні або нижче EMA50, або EMA50 опустилась до EMA200."
                        spotActionPush = "🔴 Спот: продати все в USDT ($coins)"
                    }
                    AppRuntime.prefs.setSpotSchmittOn(sb.spotTriggerOn)
                    AppRuntime.prefs.setSpotSkippedC4(sb.spotSkippedC4)
                    if (sb.spotTriggerOn && sb.spotSkippedC4 == 0) {
                        val bought = cachedSpotCandidates.filter { it.passesVolCap }.sortedByDescending { it.score }.take(3).map { it.symbol }
                        AppRuntime.prefs.setSpotHeld(bought, sb.spotPlanUk)
                    } else {
                        AppRuntime.prefs.setSpotHeld(emptyList(), "")
                    }
                }
                AppRuntime.spotBarbell = sb
                val prevBaton = AppRuntime.prefs.getLastBaton()
                val batonChanged = prevBaton.isNotBlank() && prevBaton != sb.activeBaton
                if (batonChanged || spotActionHtml.isNotBlank()) {
                    val batonHtml = when {
                        !batonChanged -> ""
                        spotActionHtml.isNotBlank() -> "<b>🤖 Активна стратегія:</b> ${sb.activeBatonUk}" // the plan is already above
                        else -> "<b>🤖 ЗМІНА АКТИВНОЇ СТРАТЕГІЇ:</b>\n${sb.activeBatonUk}\n${sb.labelUk}"
                    }
                    val html = listOf(spotActionHtml, batonHtml).filter { it.isNotBlank() }.joinToString("\n\n")
                    AppRuntime.ioExecutor.execute { AppRuntime.telegram.sendHtml(settings, html) }
                }
                if (spotActionPush.isNotBlank()) pushInfoNotification("spot_cycle", spotActionPush, sb.spotPlanUk, CH_SIGNALS)
                if (prevBaton != sb.activeBaton) AppRuntime.prefs.setLastBaton(sb.activeBaton)
                if (sb.activeBaton == "SPOT_CC" && prevSchmitt) {
                    // Each held coin is reported once: "sell it, move to BTC". Older installs without a saved
                    // composition get the full list of broken coins once a day.
                    val newlyBroken = heldSpot.filter { it in cachedBrokenEma25 && it !in AppRuntime.prefs.getSpotAlerted() }
                    val alertTxt = if (heldSpot.isNotEmpty()) newlyBroken.joinToString(", ") { it.removeSuffix("USDT") } else sb.spotExitAlertsUk
                    val alertKey = "$utcDayNow:$alertTxt"
                    if (alertTxt.isNotBlank() && alertKey != lastSpotEma25AlertKey) {
                        lastSpotEma25AlertKey = alertKey
                        if (newlyBroken.isNotEmpty()) {
                            AppRuntime.prefs.addSpotAlerted(newlyBroken)
                            // Immediately refresh Spot banner so rotated coin moves from active list to "Перелито в BTC"
                            AppRuntime.spotBarbell = AppRuntime.brain.computePro3AutopilotState(
                                btc1d = btc1d,
                                liveBtcPrice = liveBtcPx,
                                prevSpotTriggerOn = true,
                                spotCandidates = cachedSpotCandidates,
                                nQualSpot = cachedSpotNQual,
                                brokenEma25Symbols = cachedBrokenEma25,
                                nowMs = nowScanMs,
                                heldSpotSymbols = heldSpot,
                                alertedSpotSymbols = AppRuntime.prefs.getSpotAlerted(),
                                spotEntryPlan = AppRuntime.prefs.getSpotEntryPlan(),
                                safeProfile = settings.safeProfileEnabled,
                                prevSpotSkippedC4 = AppRuntime.prefs.getSpotSkippedC4(),
                                c4CalmRisk = settings.c4CalmRiskEnabled,
                                declineRules = settings.declineRulesEnabled
                            )
                        }
                        AppRuntime.ioExecutor.execute {
                            AppRuntime.telegram.sendHtml(
                                settings,
                                "<b>📊 CLEAN C+ PRO v2: закриття дня нижче EMA25</b>\n$alertTxt → продати і перевести в BTC"
                            )
                        }
                    }
                }
            }

            val ddBrake = AppRuntime.journal.getDdBrakeStatus(settings)
            val engineStates = AppRuntime.journal.getEngineLearningStates()
            val effMaxSlots = settings.maxSlots.coerceIn(1, 10)
            val effMaxPerEngine = settings.maxSameDir.coerceIn(1, 5)

            val rawWatchlist = settings.watchlistCsv
                .split(",")
                .map { it.trim().uppercase(Locale.US).replace("_", "") }
                .filter { it.endsWith("USDT") }
                .distinct()

            var skippedTradFi = 0
            val baseWatchlist = if (settings.excludeTradFi) {
                rawWatchlist.filter { sym ->
                    val excl = AssetFilter.isExcluded(sym)
                    if (excl) skippedTradFi++
                    !excl
                }
            } else {
                rawWatchlist.filter { it != "BTCUSDT" }
            }

            val dynamicTop10RanksC4: Map<String, Int> = tickersSnap.values
                .asSequence()
                .filter { t ->
                    t.symbol.endsWith("USDT") &&
                        !AssetFilter.isExcludedForTrading(t.symbol, allowBtc = true) &&
                        t.volume24h >= 2_000_000.0
                }
                .sortedByDescending { it.volume24h }
                .take(10)
                .mapIndexed { idx, t -> t.symbol to (idx + 1) }
                .toMap()
            val activeBatonNow = AppRuntime.spotBarbell.activeBaton
            // v28.16: while BTC is above EMA50, S1 still shorts weak coins. Its signal can only appear in the first 90 minutes
            // after a 4H close, so the whole list is loaded then; the rest of the time only the Top-10 of Turtle-C4 is scanned.
            val s1OnWeakNow = activeBatonNow == "TURTLE_C4" && settings.declineRulesEnabled && nowScanMs % 14_400_000L <= 5_400_000L

            var hotAddedCount = 0
            val watchlist = if (settings.hotCoinsEnabled && tickersSnap.isNotEmpty()) {
                val baseSet = baseWatchlist.toHashSet()
                val hotExtras = tickersSnap.values
                    .asSequence()
                    .filter { t ->
                        t.symbol.endsWith("USDT") &&
                            !baseSet.contains(t.symbol) &&
                            (!settings.excludeTradFi || !AssetFilter.isExcluded(t.symbol)) &&
                            t.volume24h >= minOf(2_000_000.0, settings.minVolume24hUsd)
                    }
                    .sortedByDescending { it.volume24h }
                    .take(settings.hotCoinsLimit.coerceIn(0, 200))
                    .map { it.symbol }
                    .toList()
                hotAddedCount = hotExtras.size
                baseWatchlist + hotExtras
            } else {
                baseWatchlist
            }.let { wl ->
                when (activeBatonNow) {
                    "TURTLE_C4" -> if (s1OnWeakNow) (dynamicTop10RanksC4.keys + wl).toList() else dynamicTop10RanksC4.keys.toList()
                    "S1_SHORT" -> wl
                    else -> emptyList()
                }
            }

            val sem = Semaphore(10)
            val candidates = if (watchlist.isEmpty()) {
                mutableListOf()
            } else {
                coroutineScope {
                    watchlist.map { sym ->
                        async(Dispatchers.IO) {
                            sem.withPermit {
                                if (!AppRuntime.scannerRunning.get() || AppRuntime.activeExchange() != scanExchange) return@withPermit null
                                if (AssetFilter.isDelisted(sym)) return@withPermit null
                                val onCooldown = AppRuntime.journal.hasRecentSignal(sym)

                                val preTick = tickersSnap[sym] ?: tickersSnap[ExchangeConfig.toLinearContractSymbol(sym)]
                                if (tickersSnap.size >= 40 && (preTick == null || preTick.lastPrice <= 0.0)) return@withPermit null
                                val scannedForS1 = activeBatonNow == "S1_SHORT" || !dynamicTop10RanksC4.containsKey(sym)
                                if (scannedForS1 && preTick != null && preTick.volume24h > 0.0 && preTick.volume24h < 2_000_000.0) return@withPermit null

                                val c1h = AppRuntime.api.fetchKlines(sym, "1h", 210, exchange = scanExchange)
                                if (c1h.size < 60) return@withPermit null
                                val c4h = AppRuntime.api.fetchKlines(sym, "4h", 120, exchange = scanExchange)
                                val mexcSym = preTick?.mexcSymbol ?: AppRuntime.api.toExchangePair(sym, settings.exchange)

                                val preCand = AppRuntime.brain.evaluateSymbol(
                                    symbol = sym,
                                    mexcSymbol = mexcSym,
                                    candles1h = c1h,
                                    candles4h = c4h,
                                    btc1h = btc1h,
                                    ticker = preTick,
                                    settings = settings,
                                    ddBrake = ddBrake,
                                    engineStates = engineStates,
                                    activeBaton = activeBatonNow,
                                    macroRegime = macroRegime,
                                    btcLivePrice = liveBtcPx,
                                    dynamicTop10Ranks = dynamicTop10RanksC4,
                                    onRawS1Breakdown = { AppRuntime.recordS1Breakout(sym, nowScanMs) },
                                    btcAtr1dPct = AppRuntime.spotBarbell.btcAtr1dPct,
                                    c4TrailBars = AppRuntime.spotBarbell.c4TrailBars,
                                    weakCoin = if (s1OnWeakNow) ({
                                        AppRuntime.brain.isWeakAgainstBtc(AppRuntime.api.fetchKlines(sym, "1d", 151, exchange = scanExchange), btc1d, nowScanMs) == true
                                    }) else null
                                )
                                delay(10L)
                                if (preCand != null) {
                                    if (onCooldown) return@withPermit null
                                    if (preCand.canonicalEngine() == "S1_SHORT" && preTick != null && preTick.volume24h > 0.0 && preTick.volume24h < 5_000_000.0) {
                                        return@withPermit null
                                    }
                                    val obSnap = AppRuntime.api.fetchOrderBookSnapshot(sym, scanExchange)
                                    if (obSnap.spreadPct > 0.0 && obSnap.spreadPct > 0.12) {
                                        return@withPermit null
                                    }
                                    val oiDelta = AppRuntime.api.fetchOiDelta1hPct(sym, scanExchange)
                                    preCand.copy(
                                        obImbalance = obSnap.imbalance,
                                        spreadPct = obSnap.spreadPct,
                                        oiDeltaPct = oiDelta
                                    )
                                } else null
                            }
                        }
                    }.awaitAll().filterNotNull().toMutableList()
                }
            }

            if (AppRuntime.activeExchange() != scanExchange) return
            candidates.sortByDescending { AppRuntime.brain.rankScore(it) }

            val hardCap = effMaxSlots + (if (settings.beSlotUnlockEnabled) 3 else 0)
            var openTotal = AppRuntime.journal.countOpenTotal()
            var openRiskSlots = AppRuntime.journal.countOpenRiskSlots(settings.beSlotUnlockEnabled)
            val dailyFilled = AppRuntime.journal.countFilledOrConfirmedLast24h()
            var dailyUsed = dailyFilled
            var admittedCount = 0
            val admitted = ArrayList<SignalRecord>()

            val dailyLossState = AppRuntime.journal.getDailyLossState(settings.depositUsdt, settings.dailyLossCapR, settings.dailyLossCapPct)
            val dailyCapBlocked = settings.dailyLossCapEnabled && dailyLossState.active
            val macroStatus = MacroNewsGuard.evaluate()
            val macroBlocked = settings.macroNewsGuardEnabled && macroStatus.inBlackout
            val kyivCal = java.util.Calendar.getInstance(kyivTimeZone())
            val kyivHour = kyivCal.get(java.util.Calendar.HOUR_OF_DAY)
            val sleepBlocked = settings.sleepGuardEnabled && (kyivHour in 0..7)
            val s1BreadthNow = AppRuntime.pruneAndCountS1Breadth4h(nowScanMs)
            val s1BreadthOk = s1BreadthNow >= settings.minS1Breadth4h.coerceIn(1, 10)
            val openSymbolsSet = AppRuntime.journal.getOpenForTracking().map { it.symbol }.toHashSet()
            val coinMemPausedMap = AppRuntime.journal.getCoinMemoryPausedMap(settings, nowScanMs)

            val c4Overheated = settings.safeProfileEnabled && AppRuntime.brain.isC4BreadthOverheated(AppRuntime.altsAboveEma50Pct)

            for (cand in candidates) {
                if (c4Overheated && cand.canonicalEngine() == "TURTLE_C4") continue
                if (dailyCapBlocked || macroBlocked || sleepBlocked) break
                if (openSymbolsSet.contains(cand.symbol)) continue
                if (settings.coinMemoryEnabled && coinMemPausedMap.containsKey(cand.symbol)) continue
                if (openTotal >= hardCap || openRiskSlots >= effMaxSlots) break
                if (dailyUsed >= settings.dailyTarget) break

                if (cand.canonicalEngine() == "S1_SHORT" && !s1BreadthOk) continue
                val engRiskCnt = AppRuntime.journal.countOpenRiskByEngine(cand.strategy, settings.beSlotUnlockEnabled)
                if (engRiskCnt >= effMaxPerEngine) continue

                AppRuntime.journal.addOrUpdateSignal(cand)
                openSymbolsSet.add(cand.symbol)
                AppRuntime.selectedOverlaySignalId = cand.id
                admittedCount++
                openTotal++
                openRiskSlots++
                dailyUsed++

                AppRuntime.telegram.sendNewSignal(settings, cand)
                pushSignalNotification(cand)
                admitted.add(cand)
                AppRuntime.notifyListeners()
            }
            if (admitted.isNotEmpty() && settings.nightAlarmEnabled && NightAlarm.isNight(System.currentTimeMillis())) {
                NightAlarm.ringForSignals(this, admitted)
            }

            syncWsSubscriptions()
            AppRuntime.api.clearExpiredCache()
            val durMs = System.currentTimeMillis() - startMs
            AppRuntime.lastScanTime = System.currentTimeMillis()
            AppRuntime.lastScanDurationMs = durMs
            val sess = AppRuntime.brain.detectCurrentSession()
            val brakeTag = if (settings.ddBrakeEnabled && ddBrake.brakeMult < 0.99) " • 🛡 ${ddBrake.brakeLabel}" else ""
            val dCapTag = if (dailyCapBlocked) " • 🛑 ДЕНЬ СТОП (${String.format(Locale.US, "%.1f", dailyLossState.sumR24h)}R)" else ""
            val macroTag = if (macroBlocked) " • 📰 МАКРО-ПАУЗА (${macroStatus.activeEventName})" else ""
            val sleepTag = (if (sleepBlocked) " • 🌙 СОН 00–08 (Київ)" else "") +
                (if (settings.nightStopsFrozen && openTotal > 0 && NightStops.isFrozen(nowScanMs)) " • 🌙 Стопи без змін до 08:00" else "")
            val breadthTag = " • 🤖 $activeBatonNow • Vol20:${String.format(Locale.US, "%.0f", AppRuntime.spotBarbell.btcVol20dPct)}% • 🌊 Шир4h:$s1BreadthNow/${settings.minS1Breadth4h}" +
                (if (c4Overheated && activeBatonNow == "TURTLE_C4") " • 🐢 C4 пауза: ${String.format(Locale.US, "%.0f", AppRuntime.altsAboveEma50Pct)}% альтів > EMA50" else "")
            val secTxt = String.format(Locale.US, "%.1fс", durMs / 1000.0)
            val cmTag = if (settings.coinMemoryEnabled && coinMemPausedMap.isNotEmpty()) " • 🧊 CM:${coinMemPausedMap.size}" else ""
            val skipTag = (if (skippedTradFi > 0) " • Блок TradFi: $skippedTradFi" else "") + cmTag
            val hotTag = if (hotAddedCount > 0) " (+${hotAddedCount}🔥)" else ""
            val wsTag = if (AppRuntime.wsConnected) "⚡WS" else "REST"
            val beUnlocked = AppRuntime.journal.countOpenBeUnlocked()
            val beTag = if (beUnlocked > 0 && settings.beSlotUnlockEnabled) " (+${beUnlocked}🔓БУ)" else ""
            AppRuntime.lastScanStatus = "OK ($exLabel $wsTag • $sess • $secTxt) • Пул: ${watchlist.size}$hotTag • Канд: ${candidates.size} • Відібрано: $admittedCount$breadthTag$skipTag$brakeTag$dCapTag$macroTag$sleepTag"
            updateForegroundNotification("$wsTag • Ризик-слоти $openRiskSlots/$effMaxSlots$beTag • 24h $dailyUsed/${settings.dailyTarget}")
            AppRuntime.notifyListeners()
        } finally {
            scanInProgress.set(false)
            if (pendingRescanAfterSwitch && AppRuntime.scannerRunning.get()) {
                pendingRescanAfterSwitch = false
                scope.launch { runSingleMarketScan() }
            }
        }
    }

    private fun acquireWakeLockSafe() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            val wl = wakeLock ?: pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MexcAiTrader::MonitorWakeLock").apply {
                setReferenceCounted(false)
                wakeLock = this
            }
            // Refresh 12-hour safety-capped partial wakelock so Doze mode does not freeze WS/scanner loops
            wl.acquire(12L * 3600L * 1000L)
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLockSafe() {
        try {
            wakeLock?.let { if (it.isHeld) it.release() }
        } catch (_: Exception) {
        } finally {
            wakeLock = null
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        try {
            val settings = AppRuntime.prefs.load()
            if (settings.autoRestartOnBoot && AppRuntime.prefs.wasScannerRunning()) {
                val restartIntent = Intent(applicationContext, MonitorService::class.java).apply {
                    action = ACTION_START
                }
                ContextCompat.startForegroundService(applicationContext, restartIntent)
            }
        } catch (_: Exception) {
        }
    }

    private fun stopEverything() {
        AppRuntime.scannerRunning.set(false)
        releaseWakeLockSafe()
        wsClient?.stop()
        trackerJob?.cancel()
        scanJob?.cancel()
        stockJob?.cancel()
        AppRuntime.stocks.stopped()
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
            nm.createNotificationChannel(NotificationChannel(CH_STOCK_LIVE, "Акції: супровід відкритої позиції", NotificationManager.IMPORTANCE_LOW))
            NightAlarm.ensureChannel(this)
        }
    }

    private fun buildForegroundNotification(text: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CH_FOREGROUND)
            .setContentTitle("${ExchangeConfig.displayName(AppRuntime.activeExchange())} AI Trader v${BuildConfig.VERSION_NAME} • PRO-3")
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
        val engTag = RiskManager.engineShortTag(s.strategy)
        val tpTxt = if (s.tpPrice > 0.0) " • TP ${PriceFmt.fmt(s.tpPrice)}" else ""
        // The first line is all that a collapsed notification shows, so it says how much money to put
        val text = "💰 Маржа ${s.stakeText()} = позиція ${PriceFmt.usd(s.positionSizeUsdt)}\n${if (s.entryTimingStatus == "PLACE_NOW") "🎯 Вхід зараз" else "Вхід"} ≈ ${PriceFmt.fmt(s.makerEntryPrice)} • SL ${PriceFmt.fmt(s.effectiveSlPrice())}$tpTxt\nРизик ${PriceFmt.usd(s.riskUsdt)} • Вихід: ${s.tpReason}"
        // The tested entry is valid for 90 min after the 4H close, then the notification disappears by itself
        val entryWindowEndMs = NightAlarm.entryValidUntil(s.createdAt)
        val notif = NotificationCompat.Builder(this, CH_SIGNALS)
            .setContentTitle("⚡ ${s.symbol} ${s.direction} ${s.aiLeverage}x • $engTag (${String.format(Locale.US, "%.2f", s.riskPct)}%)")
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setTimeoutAfter((entryWindowEndMs - System.currentTimeMillis()).coerceAtLeast(300_000L))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(pi)
            .build()
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(s.id.hashCode(), notif)
    }

    /** Notification that is not tied to one trade (spot cycle, new app version). */
    private fun pushInfoNotification(tag: String, title: String, text: String, channel: String) {
        val pi = PendingIntent.getActivity(
            this, tag.hashCode(), Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, channel)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setAutoCancel(true)
            .setPriority(if (channel == CH_SIGNALS) NotificationCompat.PRIORITY_HIGH else NotificationCompat.PRIORITY_DEFAULT)
            .setContentIntent(pi)
            .build()
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(tag.hashCode(), notif)
    }

    /** Looks for a new GitHub Release twice a day and announces each version once. */
    private fun checkForAppUpdate(settings: AppSettings) {
        // null = checked recently, possibly by the main screen: its result has to be announced as well
        val info = AppRuntime.checkForUpdate(force = false) ?: AppRuntime.updateInfo ?: return
        if (!info.hasUpdate || info.latestVersion == AppRuntime.prefs.getLastNotifiedUpdate()) return
        AppRuntime.prefs.setLastNotifiedUpdate(info.latestVersion)
        val text = if (info.signatureConflict) {
            "Підписана іншим ключем: поверх не встановиться. Спершу зробіть «Бекап JSON»."
        } else "Вкладка «ПК / OTA» → «Завантажити APK»"
        pushInfoNotification("app_update", "⬆️ Доступна версія ${info.latestVersion}", text, CH_SIGNALS_STD)
        AppRuntime.telegram.sendHtml(settings, "<b>⬆️ Доступна версія програми ${info.latestVersion}</b> (зараз ${info.currentVersion})\n$text")
    }

    private fun pushAdvisoryNotification(s: SignalRecord, title: String) {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this, (s.id + "_adv").hashCode(), openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif = NotificationCompat.Builder(this, CH_SIGNALS)
            .setContentTitle(title)
            .setContentText("${s.canonicalEngine()} | ${s.tradeAdvisory}")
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
        const val CH_STOCK_LIVE = "mexc_ai_stock_live"
        const val FG_NOTIF_ID = 1001
        const val ACTION_START = "com.mexcai.trader.START"
        const val ACTION_STOP = "com.mexcai.trader.STOP"
        const val ACTION_SCAN_NOW = "com.mexcai.trader.SCAN_NOW"
        const val ACTION_SYNC_WS = "com.mexcai.trader.SYNC_WS"
        const val ACTION_SWITCH_EXCHANGE = "com.mexcai.trader.SWITCH_EXCHANGE"
        const val ACTION_SYNC_PC_BRIDGE = "com.mexcai.trader.SYNC_PC_BRIDGE"
    }
}
