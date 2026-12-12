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

    // Anti-double-trigger guard for high-frequency WebSocket ticks
    private val evaluatingSignalIds = ConcurrentHashMap.newKeySet<String>()
    // Throttle L2 OrderBook early-exit checks to once per 30s per open user trade (zero REST spam)
    private val lastObExitCheckMs = ConcurrentHashMap<String, Long>()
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
        }

        val settings = AppRuntime.prefs.load()
        if (settings.pcBroadcastEnabled) {
            pcServer?.start(settings.pcPort)
        } else {
            pcServer?.stop()
        }

        val notif = buildForegroundNotification("⚡ WS Live v25.7 • ${AppRuntime.brain.detectCurrentSession()}")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(FG_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(FG_NOTIF_ID, notif)
        }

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
        wsClient?.start(collectNeededWsSymbols())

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
        val set = HashSet<String>()
        set.add("BTCUSDT")
        for (sig in AppRuntime.journal.getOpenForTracking()) {
            set.add(sig.symbol)
        }
        val activeChart = AppRuntime.activeChartSymbol
        if (activeChart.isNotBlank()) set.add(activeChart)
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
        val btcTick = AppRuntime.getTicker("BTCUSDT")
        var anyStateTransition = false

        for (sig in openSignals) {
            val tick = updatedBySym[sig.symbol] ?: continue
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
        val openSignals = AppRuntime.journal.getOpenForTracking()
        if (openSignals.isEmpty()) return
        val now = System.currentTimeMillis()
        val settings = AppRuntime.prefs.load()
        val btcTick = AppRuntime.getTicker("BTCUSDT")
        var anyChanged = false

        for (sig in openSignals) {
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

        syncWsSubscriptions()
        if (anyChanged) {
            AppRuntime.notifyListeners()
        }
    }

    /**
     * Automatic 15s REST Fallback (only active if WebSocket is disconnected / blocked by network).
     */
    private fun refreshTickersViaRestFallback() {
        val tickers = AppRuntime.api.fetchAllTickers()
        if (tickers.isEmpty()) return
        AppRuntime.replaceTickersAtomic(tickers)

        val openSignals = AppRuntime.journal.getOpenForTracking()
        val now = System.currentTimeMillis()
        val needsCandleReconcile = lastTickEvalMs > 0L && (now - lastTickEvalMs) > 90_000L
        lastTickEvalMs = now
        val settings = AppRuntime.prefs.load()
        val btcTick = tickers["BTCUSDT"]

        for (sig in openSignals) {
            val tick = tickers[sig.symbol] ?: continue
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
                    return false
                }
            }

            val baseEntry = if (freshSig.userEntryPrice > 0.0) freshSig.userEntryPrice else freshSig.makerEntryPrice
            if (!baseEntry.isFinite() || baseEntry <= 0.0) return stateChanged
            val holdRefTs = if (freshSig.makerFilledAt > 0L) freshSig.makerFilledAt else freshSig.createdAt

            var hitTp = if (freshSig.direction == "LONG") price >= freshSig.tpPrice else price <= freshSig.tpPrice
            var hitSl = if (freshSig.direction == "LONG") price <= freshSig.slPrice else price >= freshSig.slPrice
            var evalPrice = price
            var reconciledNote = ""

            // 15m Candle Reconciliation after offline/reconnect gaps
            if (needsCandleReconcile && allowBlockingIo && !hitTp && !hitSl) {
                val c15 = AppRuntime.api.fetchKlines(freshSig.symbol, "15m", 32, bypassCache = true)
                for (bar in c15) {
                    if (bar.time + 900_000L < holdRefTs) continue
                    val bSl = if (freshSig.direction == "LONG") bar.low <= freshSig.slPrice else bar.high >= freshSig.slPrice
                    val bTp = if (freshSig.direction == "LONG") bar.high >= freshSig.tpPrice else bar.low <= freshSig.tpPrice
                    if (bSl) {
                        hitSl = true; evalPrice = freshSig.slPrice; reconciledNote = "15m Reconcile SL"; break
                    }
                    if (bTp) {
                        hitTp = true; evalPrice = freshSig.tpPrice; reconciledNote = "15m Reconcile TP"; break
                    }
                }
            }

            // Active Trade Management for User-Entered positions (Instant TP1 + Early Exit / Hold Advisory)
            if (freshSig.userEntered && !hitTp && !hitSl) {
                val curPct = if (freshSig.direction == "LONG") ((price - baseEntry) / baseEntry) * 100.0 else ((baseEntry - price) / baseEntry) * 100.0
                val hitTp1 = freshSig.tp1Price > 0.0 && (if (freshSig.direction == "LONG") price >= freshSig.tp1Price else price <= freshSig.tp1Price)
                if (hitTp1 && !freshSig.tp1AlertSent) {
                    val adv = "💰 TP1 (+1.3R) — фіксуй 45%"
                    AppRuntime.journal.updateTradeAdvisory(freshSig.id, adv, markTp1Sent = true)
                    stateChanged = true
                    AppRuntime.ioExecutor.execute {
                        AppRuntime.telegram.sendTradeAdvisory(
                            settings, freshSig,
                            "💰 ДОСЯГНУТО TP1 (+1.3R): ${freshSig.symbol} (${freshSig.direction})",
                            "Рекомендація ШІ (WS Instant): зафіксуйте <b>45% позиції</b> зараз (ціна <code>$price</code>), решту 55% ведіть до цілі <b>${freshSig.tpReason}</b>."
                        )
                    }
                    pushAdvisoryNotification(freshSig, "💰 TP1 ${freshSig.symbol}: фіксуй 45% позиції!")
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
                                val obSnap = AppRuntime.api.fetchOrderBookSnapshot(freshSig.symbol)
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

            val sigMaxHoldMs = freshSig.maxHoldHours.coerceIn(24, 168).toLong() * 3600L * 1000L
            val expiredHold = (now - holdRefTs) >= sigMaxHoldMs

            if (hitTp || hitSl || expiredHold) {
                val finalPx = evalPrice
                val rawPct = if (freshSig.direction == "LONG") {
                    ((finalPx - baseEntry) / baseEntry) * 100.0
                } else {
                    ((baseEntry - finalPx) / baseEntry) * 100.0
                }
                val riskDist = abs(baseEntry - freshSig.slPrice).coerceAtLeast(baseEntry * 0.005)
                val pnlR = if (freshSig.direction == "LONG") {
                    (finalPx - baseEntry) / riskDist
                } else {
                    (baseEntry - finalPx) / riskDist
                }
                val status = when {
                    hitTp -> "WIN"
                    hitSl -> "LOSS"
                    else -> if (rawPct > 0.0) "WIN" else "LOSS"
                }
                val outcomeNote = when {
                    reconciledNote.isNotBlank() -> reconciledNote
                    expiredHold -> "${freshSig.maxHoldHours}h Auto-Eval"
                    else -> "WS Auto $status Hit"
                }
                val updated = AppRuntime.journal.markOutcome(
                    id = freshSig.id,
                    newStatus = status,
                    exitPrice = finalPx,
                    pnlPct = rawPct,
                    pnlR = pnlR,
                    markLearned = true,
                    note = outcomeNote
                )
                if (updated != null) {
                    lastObExitCheckMs.remove(freshSig.id)
                    AppRuntime.ioExecutor.execute {
                        AppRuntime.brain.learnFromOutcome(updated.copy(learned = false), AppRuntime.journal)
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

            AppRuntime.lastScanStatus = "Паралельний скан MEXC/Binance..."
            AppRuntime.notifyListeners()

            // Always refresh REST fundingRate/nextFundingTime/volume24h at least every 3 min (even when WS is online!)
            val wsOnlineNow = wsClient?.isConnected() == true
            val needRestMeta = !wsOnlineNow || AppRuntime.latestTickers.size < 80 || (startMs - lastRestFundingSyncMs) >= 180_000L
            if (needRestMeta) {
                val tickers = AppRuntime.api.fetchAllTickers()
                if (tickers.isNotEmpty()) {
                    AppRuntime.mergeRestMetadata(tickers, preserveWsPrice = wsOnlineNow)
                    lastRestFundingSyncMs = System.currentTimeMillis()
                }
            }
            val tickersSnap = HashMap(AppRuntime.latestTickers)

            val greenCount = tickersSnap.values.count { it.change24hPct > 0.0 }
            val altBreadth = if (tickersSnap.isNotEmpty()) greenCount.toDouble() / tickersSnap.size.toDouble() else 0.5

            val btc1h = AppRuntime.api.fetchKlines("BTCUSDT", "1h", 210)
            if (btc1h.size < 60) {
                AppRuntime.lastScanStatus = "Немає зв'язку з MEXC/Binance API"
                AppRuntime.notifyListeners()
                return
            }

            val nowScanMs = System.currentTimeMillis()
            val closedBtcForRegime = if (btc1h.size >= 3 && btc1h.last().time + 3_600_000L > nowScanMs - 5_000L) btc1h.dropLast(1) else btc1h
            val macroRegime = MarketRegimeEngine.detectMacroRegime(closedBtcForRegime, altBreadth, settings.s2TargetRr)
            AppRuntime.currentRegime = macroRegime

            val (ddShieldActive, ddR, consLosses) = AppRuntime.journal.getDrawdownShieldState()
            val baseSlots = if (ddShieldActive && settings.ddShieldEnabled) minOf(3, settings.maxSlots) else settings.maxSlots
            val effMaxSlots = if (settings.rrMode == "AUTO") minOf(baseSlots, macroRegime.maxSlotsCap) else baseSlots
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
                            t.volume24h >= settings.minVolume24hUsd &&
                            abs(t.fundingRate) >= 0.00012
                    }
                    .sortedByDescending { abs(it.fundingRate) * kotlin.math.ln(it.volume24h.coerceAtLeast(1.0)) }
                    .take(settings.hotCoinsLimit.coerceIn(0, 40))
                    .map { it.symbol }
                    .toList()
                hotAddedCount = hotExtras.size
                baseWatchlist + hotExtras
            } else {
                baseWatchlist
            }

            val sem = Semaphore(6)
            val candidates = coroutineScope {
                watchlist.map { sym ->
                    async(Dispatchers.IO) {
                        sem.withPermit {
                            if (!AppRuntime.scannerRunning.get()) return@withPermit null
                            if (AppRuntime.journal.hasRecentSignal(sym)) return@withPermit null

                            // Fast Zero-API Pre-Filter: skip illiquid coins BEFORE making any kline/depth HTTP calls!
                            val preTick = tickersSnap[sym]
                            if (preTick != null && preTick.volume24h > 0.0 && preTick.volume24h < settings.minVolume24hUsd) {
                                return@withPermit null
                            }

                            val c1h = if (sym == "BTCUSDT") btc1h else AppRuntime.api.fetchKlines(sym, "1h", 120)
                            if (c1h.size < 60) return@withPermit null
                            val c4h = AppRuntime.api.fetchKlines(sym, "4h", 60)
                            val fHist = AppRuntime.api.fetchFundingHistoryBps(sym)
                            val oiDelta = AppRuntime.api.fetchOiDelta1hPct(sym)
                            val obSnap = AppRuntime.api.fetchOrderBookSnapshot(sym)
                            val obImb = obSnap.imbalance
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
                                openSlots = AppRuntime.journal.countOpenSlots(),
                                macroRegime = macroRegime,
                                obSnapshot = obSnap,
                                oiDeltaPct = oiDelta,
                                btcLivePrice = AppRuntime.getTicker("BTCUSDT")?.lastPrice ?: 0.0
                            )
                            delay(25L)
                            if (cand != null && AppRuntime.brain.passesThreshold(cand, settings, ddShieldActive, macroRegime.thresholdBoost)) {
                                if (settings.m15KnifeGuardEnabled) {
                                    val c15 = AppRuntime.api.fetchKlines(sym, "15m", 24)
                                    if (!AppRuntime.brain.passes15mAntiKnife(c15, cand.direction)) {
                                        return@withPermit null
                                    }
                                }
                                cand
                            } else null
                        }
                    }
                }.awaitAll().filterNotNull().toMutableList()
            }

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

            for (cand in candidates) {
                if (openSlots >= effMaxSlots) break
                if (cand.direction == "LONG" && openLongs >= effMaxSameDir) continue
                if (cand.direction == "SHORT" && openShorts >= effMaxSameDir) continue

                // Portfolio Net BTC-Beta Cap: prevents 3 simultaneous 2x-beta correlated bets in one direction!
                val candBetaExp = cand.btcPortfolioExposure()
                if (settings.btcCorrGuardEnabled) {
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
            val sniperTag = if (sniperAdmitted > 0) " (+${sniperAdmitted}🎯)" else ""
            val secTxt = String.format(Locale.US, "%.1fс", durMs / 1000.0)
            val skipTag = if (skippedMajors > 0) " • Відсіяно: $skippedMajors" else ""
            val hotTag = if (hotAddedCount > 0) " (+${hotAddedCount}🔥)" else ""
            val wsTag = if (AppRuntime.wsConnected) "⚡WS" else "REST"
            AppRuntime.lastScanStatus = "OK ($wsTag • $sess • ${macroRegime.labelUk} • $secTxt) • Mid-Cap: ${watchlist.size}$hotTag • Канд: ${candidates.size} • Відібрано: $admittedCount$sniperTag$skipTag$shieldTag"
            updateForegroundNotification("$wsTag • ${macroRegime.labelUk} ($sess) • Слоти $openSlots/$effMaxSlots • Fill24h $dailyFilled/${settings.dailyTarget}")
            AppRuntime.notifyListeners()
        } finally {
            scanInProgress.set(false)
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
            .setContentTitle("MEXC AI Trader v25.7 ULTRA-100")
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
        val notif = NotificationCompat.Builder(this, CH_SIGNALS)
            .setContentTitle("${if (s.sniperBypass) "🎯 SNIPER " else "⚡ "}${s.symbol} ${s.direction} ${s.aiLeverage}x • $rrTag ($probStr)")
            .setContentText("🎯 ${s.tpReason} | Маржа $$marginStr | Поз $$sizeStr | ${s.strategy}")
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
        const val FG_NOTIF_ID = 1001
        const val ACTION_START = "com.mexcai.trader.START"
        const val ACTION_STOP = "com.mexcai.trader.STOP"
        const val ACTION_SCAN_NOW = "com.mexcai.trader.SCAN_NOW"
        const val ACTION_SYNC_WS = "com.mexcai.trader.SYNC_WS"
    }
}
