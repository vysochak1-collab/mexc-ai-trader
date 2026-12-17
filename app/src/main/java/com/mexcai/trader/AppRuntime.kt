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

    fun activeExchange(): String =
        if (initialized) ExchangeConfig.normalize(prefs.load().exchange) else ExchangeConfig.MEXC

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

    fun updateExchange(exchangeCode: String): AppSettings {
        val prevEx = activeExchange()
        val updated = prefs.updateExchange(exchangeCode)
        if (updated.exchange != prevEx) {
            api.clearAllCaches()
            latestTickers.clear()
            wsTicksCount.set(0L)
            wsLastMsgMs = 0L
            lastScanStatus = "Біржа перемкнута на ${ExchangeConfig.displayName(updated.exchange)} • Готово до скану"
        }
        notifyListeners()
        return updated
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

    fun getTicker(symbol: String): TickerSnapshot? = latestTickers[symbol] ?: latestTickers[ExchangeConfig.toLinearContractSymbol(symbol)]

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

    fun getOverlaySignalList(): List<SignalRecord> {
        val list = ArrayList<SignalRecord>()
        val seen = HashSet<String>()
        for (s in journal.getActiveUserTrades()) {
            if (seen.add(s.id)) list.add(s)
        }
        for (s in journal.getRecentSignals(20)) {
            if (s.status == "TRACKING" && seen.add(s.id)) list.add(s)
        }
        pinnedOverlayPreview?.let { prev ->
            if (seen.add(prev.id)) list.add(0, prev)
        }
        if (list.isEmpty()) {
            journal.getRecentSignals(1).firstOrNull()?.let { list.add(it) }
        }
        return list
    }

    fun getOverlayPositionInfo(): Pair<Int, Int> {
        val list = getOverlaySignalList()
        if (list.isEmpty()) return Pair(0, 0)
        val cur = getTopSignalForOverlay() ?: return Pair(1, list.size)
        val idx = list.indexOfFirst { it.id == cur.id }
        return Pair(if (idx >= 0) idx + 1 else 1, list.size)
    }

    fun cycleOverlaySignal(delta: Int): SignalRecord? {
        val list = getOverlaySignalList()
        if (list.isEmpty()) return null
        val cur = getTopSignalForOverlay()
        val curIdx = if (cur != null) list.indexOfFirst { it.id == cur.id }.coerceAtLeast(0) else 0
        val nextIdx = ((curIdx + delta) % list.size + list.size) % list.size
        val picked = list[nextIdx]
        selectedOverlaySignalId = picked.id
        return picked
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

    fun buildAiRiskProfile(
        strategy: String = "S1_4H_SQUEEZE",
        session: String = "NY_PM",
        exchange: String = activeExchange(),
        settings: AppSettings = prefs.load()
    ): AiRiskProfile {
        if (!initialized) return AiRiskProfile()
        return journal.buildAiRiskProfile(strategy, session, exchange, settings, brain.toBrainJson())
    }

    fun resetDrawdownShield() {
        journal.resetDrawdownShield()
        val settings = prefs.load()
        journal.recalculateOpenRiskPlans(settings, brain.toBrainJson())
        lastScanStatus = "🛡 Drawdown Shield та Денний ліміт скинуто"
        notifyListeners()
    }

    fun resetDailyLossCap() {
        journal.resetDailyLossCap()
        lastScanStatus = "🛑 Денний стоп-ліміт скинуто — торгівлю відновлено"
        notifyListeners()
    }

    fun confirmPartialTp(signalId: String, step: Int, fillPrice: Double): SignalRecord? {
        val updated = journal.markPartialTpHit(signalId, step, fillPrice) ?: return null
        val settings = prefs.load()
        ioExecutor.execute {
            val stepLbl = if (step >= 2) "TP2" else "TP1"
            val slHint = if (step >= 2) "SL підтягнуто під TP1" else "SL переведено у БУ"
            telegram.sendTradeAdvisory(
                settings, updated,
                "✅ ЗАФІКСОВАНО $stepLbl: ${updated.symbol} (${updated.direction})",
                "Записано часткову фіксацію ($stepLbl) у журнал. $slHint — фінальний PnL та навчання ШІ будуть зваженими!"
            )
        }
        notifyListeners()
        return updated
    }

    /**
     * Automatic weekly profit compounding: runs on startup, resume & housekeeping.
     * When a new ISO week begins and previous week's user trades finished in profit,
     * automatically adds (profit * weeklyCompoundSharePct / 100) to depositUsdt ONCE per week.
     */
    fun checkAndApplyWeeklyAutoCompound(): Pair<Boolean, String> {
        if (!initialized) return Pair(false, "")
        val settings = prefs.load()
        if (!settings.weeklyAutoCompoundEnabled) return Pair(false, "")
        val summary = journal.getWeeklyProfitSummary()
        if (summary.prevWeekKey == settings.lastWeeklyCompoundKey) return Pair(false, "")
        if (summary.prevWeekUserTrades <= 0 || kotlin.math.abs(summary.prevWeekUserUsdt) <= 0.01) return Pair(false, "")

        val share = settings.weeklyCompoundSharePct.coerceIn(10.0, 100.0) / 100.0
        // Clean Monthly Recalculation (Round 6 #1 mode): adjusts base deposit to true equity on 1st of month
        val deltaUsdt = if (summary.prevWeekUserUsdt >= 0.0) summary.prevWeekUserUsdt * share else summary.prevWeekUserUsdt
        val newDep = (settings.depositUsdt + deltaUsdt).coerceIn(10.0, 10_000_000.0)
        val updated = prefs.recordWeeklyCompound(summary.prevWeekKey, deltaUsdt, newDep)
        journal.recalculateOpenRiskPlans(updated, brain.toBrainJson())
        val sign = if (deltaUsdt >= 0.0) "+" else "-"
        val msg = "📅 Місячний перерахунок (${summary.prevWeekKey}): $sign$${String.format(java.util.Locale.US, "%.2f", kotlin.math.abs(deltaUsdt))} → Депозит $${String.format(java.util.Locale.US, "%.2f", updated.depositUsdt)}"
        lastScanStatus = msg
        ioExecutor.execute {
            telegram.sendHtml(updated, "<b>$msg</b>\nОновлено базу ризику (${String.format(java.util.Locale.US, "%.2f", updated.maxRiskPct)}%) на новий місяць.")
        }
        notifyListeners()
        return Pair(true, msg)
    }

    /**
     * Allows the user to manually add/edit the weekly profit added to deposit:
     * - mode = "EDIT_LAST": adjusts deposit by (editedUsdt - lastWeeklyAddedUsdt) without double-adding!
     * - mode = "ADD_CURRENT": adds user-edited current-week profit to deposit and marks current week settled.
     */
    fun applyEditableWeeklyProfit(amountUsdt: Double, mode: String): Pair<AppSettings, String> {
        val cur = prefs.load()
        val safeAmt = if (amountUsdt.isFinite()) amountUsdt.coerceIn(-1_000_000.0, 1_000_000.0) else 0.0
        val summary = journal.getWeeklyProfitSummary()

        val (targetKey, delta, newAddedVal) = if (mode.uppercase(java.util.Locale.US) == "EDIT_LAST" && cur.lastWeeklyCompoundKey.isNotBlank()) {
            val diff = safeAmt - cur.lastWeeklyAddedUsdt
            Triple(cur.lastWeeklyCompoundKey, diff, safeAmt)
        } else {
            val prevAlready = if (cur.lastWeeklyCompoundKey == summary.currentWeekKey) cur.lastWeeklyAddedUsdt else 0.0
            val diff = safeAmt - prevAlready
            Triple(summary.currentWeekKey, diff, safeAmt)
        }

        val newDep = (cur.depositUsdt + delta).coerceIn(10.0, 10_000_000.0)
        val updated = prefs.recordWeeklyCompound(targetKey, newAddedVal, newDep)
        journal.recalculateOpenRiskPlans(updated, brain.toBrainJson())
        val sign = if (delta >= 0.0) "+" else ""
        val msg = "📅 Місяць $targetKey: профіт $${String.format(java.util.Locale.US, "%.2f", newAddedVal)} ($sign$${String.format(java.util.Locale.US, "%.2f", delta)}) → Депозит $${String.format(java.util.Locale.US, "%.2f", updated.depositUsdt)}"
        notifyListeners()
        return Pair(updated, msg)
    }

    fun updateDeposit(amountUsdt: Double): AppSettings {
        val updated = prefs.updateDeposit(amountUsdt)
        journal.recalculateOpenRiskPlans(updated, brain.toBrainJson())
        pinnedOverlayPreview?.let { prev ->
            val (ddActive, _, _) = journal.getDrawdownShieldState()
            val prof = buildAiRiskProfile(prev.strategy, prev.session, prev.exchange, updated)
            val plan = RiskManager.calculateForSignal(prev, updated, ddActive, journal.countOpenSlots(), prof)
            pinnedOverlayPreview = prev.withRiskPlan(plan)
        }
        notifyListeners()
        return updated
    }

    fun pinPreviewForOverlay(signal: SignalRecord) {
        val settings = prefs.load()
        val (ddActive, _, _) = journal.getDrawdownShieldState()
        val prof = buildAiRiskProfile(signal.strategy, signal.session, signal.exchange, settings)
        val plan = RiskManager.calculateForSignal(signal, settings, ddActive, journal.countOpenSlots(), prof)
        pinnedOverlayPreview = signal.withRiskPlan(plan)
        selectedOverlaySignalId = signal.id
        notifyListeners()
    }

    fun validateUserEntry(signal: SignalRecord, actualEntryPrice: Double): String? {
        if (!signal.setupValid) {
            return "🛑 Вхід заблоковано: невалідний сетап (${signal.rejectReason.ifBlank { "setupValid=false" }})"
        }
        val livePrice = getTicker(signal.symbol)?.lastPrice ?: signal.entryPrice
        val entryPx = if (actualEntryPrice.isFinite() && actualEntryPrice > 0.0) actualEntryPrice else livePrice
        if (!entryPx.isFinite() || entryPx <= 0.0) {
            return "🛑 Некоректна ціна входу"
        }
        val isL = signal.direction == "LONG"
        if (signal.slPrice > 0.0 && ((isL && entryPx <= signal.slPrice) || (!isL && entryPx >= signal.slPrice))) {
            return "🛑 Вхід заблоковано: ціна ($entryPx) вже за рівнем SL (${signal.slPrice})"
        }
        if (signal.tpPrice > 0.0 && ((isL && entryPx >= signal.tpPrice) || (!isL && entryPx <= signal.tpPrice))) {
            return "🛑 Вхід заблоковано: ціна ($entryPx) вже за рівнем TP (${signal.tpPrice})"
        }
        return null
    }

    fun confirmUserEntry(signal: SignalRecord, actualEntryPrice: Double): SignalRecord {
        val settingsNow = prefs.load()
        val livePrice = getTicker(signal.symbol)?.lastPrice ?: signal.entryPrice
        val entryPx = if (actualEntryPrice > 0.0) actualEntryPrice else livePrice
        val (ddActive, _, _) = journal.getDrawdownShieldState()
        val sizedSig = if (signal.positionSizeUsdt <= 0.0) {
            val prof = buildAiRiskProfile(signal.strategy, signal.session, signal.exchange, settingsNow)
            signal.withRiskPlan(RiskManager.calculateForSignal(signal, settingsNow, ddActive, journal.countOpenSlots(), prof))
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
        val exitSettings = prefs.load()
        val nowExitMs = System.currentTimeMillis()
        val accFund = if (exitSettings.fundingInPnlEnabled) sig.estimateFundingAccrualPct(nowExitMs) else 0.0
        val (wPct, wR, wUsdt) = sig.computeWeightedOutcome(
            finalExitPrice = exitPx,
            finalIsTakerExit = true,
            includeFunding = exitSettings.fundingInPnlEnabled,
            exitTsMs = nowExitMs
        )
        val newStatus = if (wPct > 0.0) "WIN" else "LOSS"
        val partTag = when {
            sig.tp2HitRecorded -> " [з TP1+TP2]"
            sig.tp1HitRecorded -> " [з TP1+БУ]"
            else -> ""
        }
        val updated = journal.markOutcome(
            id = sig.id,
            newStatus = newStatus,
            exitPrice = exitPx,
            pnlPct = wPct,
            pnlR = wR,
            markLearned = true,
            note = "Manual Exit$partTag (${sig.strategy} | ${sig.session})",
            pnlUsdt = wUsdt,
            accruedFundingPct = accFund
        ) ?: return null

        if (updated.learned) brain.learnFromOutcome(updated.copy(learned = false), journal)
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
                s.withRiskPlan(RiskManager.calculateForSignal(s, settings, ddActiveState, openCntState, buildAiRiskProfile(s.strategy, s.session, s.exchange, settings)))
            } else s
            val o = sized.toJson()
            val liveTk = getTicker(s.symbol)
            val live = liveTk?.lastPrice ?: s.entryPrice
            o.put("livePrice", live)
            val nft = liveTk?.nextFundingTime?.takeIf { it > 0L } ?: s.nextFundingTime
            o.put("nextFundingTime", nft)
            val base = if (s.userEntryPrice > 0.0) s.userEntryPrice else if (s.makerFilled) s.makerEntryPrice else s.entryPrice
            val isClosedStatus = s.status == "WIN" || s.status == "LOSS" || s.status == "EXPIRED" || s.status == "CLOSED_MANUAL"
            val unrealPct = if (isClosedStatus) {
                s.pnlPct
            } else if (base > 0.0) {
                if (s.direction == "LONG") ((live - base) / base) * 100.0 else ((base - live) / base) * 100.0
            } else 0.0
            val posUsd = sized.positionSizeUsdt.coerceAtLeast(0.0)
            val unrealUsdt = if (isClosedStatus) {
                if (s.pnlUsdt != 0.0 || posUsd <= 0.0) s.pnlUsdt else posUsd * (s.pnlPct / 100.0)
            } else if (posUsd > 0.0 && base > 0.0) {
                posUsd * (unrealPct / 100.0)
            } else 0.0
            val unrealR = if (isClosedStatus) {
                s.pnlR
            } else if (sized.riskUsdt > 0.0 && posUsd > 0.0) {
                unrealUsdt / sized.riskUsdt
            } else 0.0
            o.put("livePnlPct", unrealPct)
            o.put("livePnlUsdt", unrealUsdt)
            o.put("livePnlR", unrealR)
            sigArr.put(o)
        }

        val stats = journal.getSummaryStats()
        val ddActive = stats.optBoolean("ddShieldActive", false)
        val sess = brain.detectCurrentSession()
        val regSnap = currentRegime
        val effThr = brain.effectiveThreshold(sess, settings, ddActive, regSnap.thresholdBoost)

        return JSONObject().apply {
            put("appVersion", BuildConfig.VERSION_NAME)
            put("exchange", ExchangeConfig.normalize(settings.exchange))
            put("exchangeLabel", ExchangeConfig.displayName(settings.exchange))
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
            val brainJson = brain.toBrainJson()
            val aiRiskProf = journal.buildAiRiskProfile("S1_4H_SQUEEZE", sess, settings.exchange, settings, brainJson)
            val dailyLoss = journal.getDailyLossState(settings.depositUsdt, settings.dailyLossCapR, settings.dailyLossCapPct)
            val weeklySum = journal.getWeeklyProfitSummary()
            put("aiRiskAuto", aiRiskProf.toJson(settings))
            put("dailyLoss", dailyLoss.toJson(settings))
            put("weeklyCompound", weeklySum.toJson(settings))
            put("macroNews", MacroNewsGuard.evaluate().toJson(settings.macroNewsGuardEnabled))
            put("journalStats", stats)
            put("brain", brainJson)
            put("settings", settings.toJson())
        }
    }
}
