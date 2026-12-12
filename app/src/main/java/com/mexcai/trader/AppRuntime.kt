package com.mexcai.trader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object AppRuntime {
    @Volatile
    private var initialized = false

    lateinit var prefs: PrefsManager
        private set
    lateinit var brain: AiBrainEngine
        private set
    lateinit var journal: SignalJournal
        private set
    val api = MarketApiClient()
    val telegram = TelegramNotifier()

    // Bounded background thread pool prevents unbounded Thread creation and memory churn
    val ioExecutor: ExecutorService = Executors.newFixedThreadPool(4)

    val scannerRunning = AtomicBoolean(false)

    // Lock-free ConcurrentHashMap (NEVER cleared -> zero empty-map race AND zero GC churn on high-freq WS ticks!)
    val latestTickers = ConcurrentHashMap<String, TickerSnapshot>()

    val listeners = CopyOnWriteArrayList<() -> Unit>()
    val chartTickListeners = CopyOnWriteArrayList<(TickerSnapshot) -> Unit>()

    @Volatile var pcServerUrl: String = ""
    @Volatile var lastScanTime: Long = 0L
    @Volatile var lastScanDurationMs: Long = 0L
    @Volatile var lastScanStatus: String = "Готовий до запуску"
    @Volatile var selectedOverlaySignalId: String = ""
    @Volatile var pinnedOverlayPreview: SignalRecord? = null
    @Volatile var currentRegime: MarketRegimeSnapshot = MarketRegimeSnapshot.defaultWaiting()

    // Real-Time WebSocket Telemetry
    @Volatile var wsState: String = "OFF" // OFF, CONNECTING, WS_MEXC, WS_BINANCE, REST_FALLBACK
    @Volatile var wsConnected: Boolean = false
    @Volatile var wsLastMsgMs: Long = 0L
    @Volatile var wsSubscribedCount: Int = 0
    @Volatile var activeChartSymbol: String = ""
    val wsTicksCount = AtomicLong(0L)
    private val lastUiNotifyMs = AtomicLong(0L)

    fun ensureInit(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val appCtx = context.applicationContext
            prefs = PrefsManager(appCtx)
            brain = AiBrainEngine(appCtx)
            journal = SignalJournal(appCtx)
            initialized = true
        }
    }

    fun replaceTickersAtomic(freshMap: Map<String, TickerSnapshot>) {
        if (freshMap.isEmpty()) return
        latestTickers.putAll(freshMap)
    }

    /**
     * Merges REST fundingRate, nextFundingTime, volume24h & openInterest without overwriting fresher WS lastPrice.
     */
    fun mergeRestMetadata(restMap: Map<String, TickerSnapshot>, preserveWsPrice: Boolean) {
        if (restMap.isEmpty()) return
        for ((sym, rest) in restMap) {
            val cur = latestTickers[sym]
            if (preserveWsPrice && cur != null && cur.lastPrice > 0.0) {
                latestTickers[sym] = rest.copy(
                    lastPrice = cur.lastPrice,
                    openInterest = if (rest.openInterest > 0.0) rest.openInterest else cur.openInterest,
                    volume24h = if (rest.volume24h > 0.0) rest.volume24h else cur.volume24h
                )
            } else {
                latestTickers[sym] = rest
            }
        }
    }

    fun updateSingleTicker(symbol: String, snap: TickerSnapshot) {
        latestTickers[symbol] = snap
        if (snap.openInterest > 0.0) {
            api.recordOiSample(symbol, snap.openInterest, System.currentTimeMillis())
        }
        if (symbol == activeChartSymbol && chartTickListeners.isNotEmpty()) {
            for (cb in chartTickListeners) {
                try { cb.invoke(snap) } catch (_: Exception) {}
            }
        }
    }

    fun updateTickersFromWs(batch: List<TickerSnapshot>) {
        val now = System.currentTimeMillis()
        val chartSym = activeChartSymbol
        var chartSnap: TickerSnapshot? = null
        for (snap in batch) {
            latestTickers[snap.symbol] = snap
            if (snap.openInterest > 0.0) {
                api.recordOiSample(snap.symbol, snap.openInterest, now)
            }
            if (chartSym.isNotBlank() && snap.symbol == chartSym) {
                chartSnap = snap
            }
        }
        wsTicksCount.addAndGet(batch.size.toLong())
        if (chartSnap != null && chartTickListeners.isNotEmpty()) {
            for (cb in chartTickListeners) {
                try { cb.invoke(chartSnap) } catch (_: Exception) {}
            }
        }
    }

    fun getTicker(symbol: String): TickerSnapshot? = latestTickers[symbol]

    fun getRamTelemetry(): JSONObject {
        val rt = Runtime.getRuntime()
        val maxMb = rt.maxMemory() / (1024.0 * 1024.0)
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
        val pct = if (maxMb > 0.0) (usedMb * 100.0 / maxMb) else 0.0
        return JSONObject().apply {
            put("usedMb", usedMb)
            put("maxMb", maxMb)
            put("usagePct", pct)
            put("cacheEntries", api.cacheSize())
            put("largeHeap", maxMb >= 256.0)
        }
    }

    fun getWsTelemetry(): JSONObject {
        val now = System.currentTimeMillis()
        val ageMs = if (wsLastMsgMs > 0L) (now - wsLastMsgMs).coerceAtLeast(0L) else -1L
        return JSONObject().apply {
            put("state", wsState)
            put("connected", wsConnected)
            put("ticks", wsTicksCount.get())
            put("subscribed", wsSubscribedCount)
            put("lastMsgAgeMs", ageMs)
        }
    }

    fun notifyListeners() {
        lastUiNotifyMs.set(System.currentTimeMillis())
        for (cb in listeners) {
            try {
                cb.invoke()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Battery-friendly throttled UI repaint for high-frequency WebSocket ticks (at most once per 1.5s).
     * Critical state transitions (Maker Fill, TP1, WIN/LOSS, Early Exit) still call notifyListeners() immediately!
     */
    fun notifyListenersThrottled(minIntervalMs: Long = 1500L) {
        val now = System.currentTimeMillis()
        val prev = lastUiNotifyMs.get()
        if (now - prev >= minIntervalMs && lastUiNotifyMs.compareAndSet(prev, now)) {
            for (cb in listeners) {
                try {
                    cb.invoke()
                } catch (_: Exception) {
                }
            }
        }
    }

    fun getTopSignalForOverlay(): SignalRecord? {
        if (selectedOverlaySignalId.isNotBlank()) {
            journal.findById(selectedOverlaySignalId)?.let { return it }
            pinnedOverlayPreview?.takeIf { it.id == selectedOverlaySignalId }?.let { return it }
        }
        val activeUser = journal.getActiveUserTrades().firstOrNull()
        if (activeUser != null) return activeUser
        return journal.getRecentSignals(10).firstOrNull { it.status == "TRACKING" }
            ?: pinnedOverlayPreview
            ?: journal.getRecentSignals(1).firstOrNull()
    }

    fun clearJournalPreserveSettings(): Int {
        val removed = journal.clearJournalPreserveAi()
        selectedOverlaySignalId = ""
        pinnedOverlayPreview = null
        lastScanStatus = "Журнал очищено ($removed записів) • Налаштування та ШІ збережено"
        notifyListeners()
        return removed
    }

    fun resetDrawdownShield() {
        journal.resetDrawdownShield()
        val settings = prefs.load()
        journal.recalculateOpenRiskPlans(settings)
        lastScanStatus = "🛡 Drawdown Shield скинуто — звичайний режим активний"
        notifyListeners()
    }

    fun updateDeposit(amountUsdt: Double): AppSettings {
        val updated = prefs.updateDeposit(amountUsdt)
        journal.recalculateOpenRiskPlans(updated)
        pinnedOverlayPreview?.let { prev ->
            val (ddActive, _, _) = journal.getDrawdownShieldState()
            val plan = RiskManager.calculateForSignal(prev, updated, ddActive, journal.countOpenSlots())
            pinnedOverlayPreview = prev.withRiskPlan(plan)
        }
        notifyListeners()
        return updated
    }

    fun pinPreviewForOverlay(signal: SignalRecord) {
        val settings = prefs.load()
        val (ddActive, _, _) = journal.getDrawdownShieldState()
        val plan = RiskManager.calculateForSignal(signal, settings, ddActive, journal.countOpenSlots())
        pinnedOverlayPreview = signal.withRiskPlan(plan)
        selectedOverlaySignalId = signal.id
        notifyListeners()
    }

    fun confirmUserEntry(signal: SignalRecord, actualEntryPrice: Double): SignalRecord {
        val settingsNow = prefs.load()
        val livePrice = getTicker(signal.symbol)?.lastPrice ?: signal.entryPrice
        val entryPx = if (actualEntryPrice > 0.0) actualEntryPrice else livePrice
        val (ddActive, _, _) = journal.getDrawdownShieldState()
        val sizedSig = if (signal.positionSizeUsdt <= 0.0) {
            signal.withRiskPlan(RiskManager.calculateForSignal(signal, settingsNow, ddActive, journal.countOpenSlots()))
        } else signal
        val updated = journal.markUserEntry(sizedSig, entryPx)
        selectedOverlaySignalId = updated.id
        pinnedOverlayPreview = null
        ioExecutor.execute {
            telegram.sendTradeEntered(settingsNow, updated)
        }
        notifyListeners()
        return updated
    }

    fun confirmUserExit(signalId: String, actualExitPrice: Double): SignalRecord? {
        val sig = journal.findById(signalId) ?: return null
        if (sig.status == "WIN" || sig.status == "LOSS" || sig.status == "EXPIRED" || sig.status == "CLOSED_MANUAL") {
            return null
        }
        val livePrice = getTicker(sig.symbol)?.lastPrice ?: sig.entryPrice
        val exitPx = if (actualExitPrice > 0.0) actualExitPrice else livePrice
        val baseEntry = if (sig.userEntryPrice > 0.0) sig.userEntryPrice else if (sig.makerEntryPrice > 0.0) sig.makerEntryPrice else sig.entryPrice
        if (!baseEntry.isFinite() || baseEntry <= 0.0) return null
        val rawPct = if (sig.direction == "LONG") {
            ((exitPx - baseEntry) / baseEntry) * 100.0
        } else {
            ((baseEntry - exitPx) / baseEntry) * 100.0
        }
        val riskDist = kotlin.math.abs(baseEntry - sig.slPrice).coerceAtLeast(baseEntry * 0.005)
        val pnlR = if (sig.direction == "LONG") {
            (exitPx - baseEntry) / riskDist
        } else {
            (baseEntry - exitPx) / riskDist
        }
        val newStatus = if (rawPct > 0.0) "WIN" else "LOSS"
        val updated = journal.markOutcome(
            id = sig.id,
            newStatus = newStatus,
            exitPrice = exitPx,
            pnlPct = rawPct,
            pnlR = pnlR,
            markLearned = true,
            note = "Manual Exit (${sig.strategy} | ${sig.session})"
        ) ?: return null

        brain.learnFromOutcome(updated.copy(learned = false), journal)
        val stats = journal.getSummaryStats()
        val settings = prefs.load()
        ioExecutor.execute {
            telegram.sendOutcome(
                settings = settings,
                s = updated,
                wrPct = stats.optDouble("winrate", 0.0),
                learnedCount = brain.toBrainJson().optInt("learnedTrades", 0)
            )
        }
        notifyListeners()
        return updated
    }

    fun buildFullStateJson(): JSONObject {
        val settings = prefs.load()
        val signals = journal.getRecentSignals(50)
        val sigArr = JSONArray()
        val ddActiveState = journal.getDrawdownShieldState().first
        val openCntState = journal.countOpenSlots()
        for (s in signals) {
            val sized = if ((s.status == "TRACKING" || s.status == "ACTIVE_USER") && s.positionSizeUsdt <= 0.0) {
                s.withRiskPlan(RiskManager.calculateForSignal(s, settings, ddActiveState, openCntState))
            } else s
            val o = sized.toJson()
            val live = latestTickers[s.symbol]?.lastPrice ?: s.entryPrice
            o.put("livePrice", live)
            val base = if (s.userEntryPrice > 0.0) s.userEntryPrice else if (s.makerFilled) s.makerEntryPrice else s.entryPrice
            val unrealPct = if (base > 0.0) {
                if (s.direction == "LONG") ((live - base) / base) * 100.0 else ((base - live) / base) * 100.0
            } else 0.0
            o.put("livePnlPct", unrealPct)
            sigArr.put(o)
        }

        val stats = journal.getSummaryStats()
        val ddActive = stats.optBoolean("ddShieldActive", false)
        val sess = brain.detectCurrentSession()
        val regSnap = currentRegime
        val effThr = brain.effectiveThreshold(sess, settings, ddActive, regSnap.thresholdBoost)

        return JSONObject().apply {
            put("appVersion", BuildConfig.VERSION_NAME)
            put("scannerRunning", scannerRunning.get())
            put("currentSession", sess)
            put("effectiveThreshold", effThr)
            put("marketRegime", regSnap.toJson())
            put("ws", getWsTelemetry())
            put("pcServerUrl", pcServerUrl)
            put("lastScanTime", lastScanTime)
            put("lastScanDurationMs", lastScanDurationMs)
            put("lastScanStatus", lastScanStatus)
            put("selectedOverlaySignalId", selectedOverlaySignalId)
            put("ram", getRamTelemetry())
            put("signals", sigArr)
            val openMargin = stats.optDouble("openMarginUsdt", 0.0)
            val openRisk = stats.optDouble("openRiskUsdt", 0.0)
            val freeDeposit = (settings.depositUsdt - openMargin).coerceAtLeast(0.0)
            put("riskSummary", JSONObject().apply {
                put("depositUsdt", settings.depositUsdt)
                put("freeDepositUsdt", freeDeposit)
                put("usedMarginUsdt", openMargin)
                put("openRiskUsdt", openRisk)
                put("maxRiskPct", settings.maxRiskPct)
                put("maxLeverage", settings.maxLeverage)
            })
            put("journalStats", stats)
            put("brain", brain.toBrainJson())
            put("settings", settings.toJson())
        }
    }
}
