package com.mexcai.trader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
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

    val ioExecutor: ExecutorService = Executors.newFixedThreadPool(4)
    val scannerRunning = AtomicBoolean(false)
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
    @Volatile var spotBarbell: SpotBarbellStatus = SpotBarbellStatus()
    @Volatile var m3MarketState: M3MarketState = M3MarketState()
    // Strictly causal 4-hour rolling S1_SHORT breakout breadth tracker (symbol -> last raw trigger tsMs)
    val recentS1Breakouts = ConcurrentHashMap<String, Long>()
    @Volatile var lastS1Breadth4h: Int = 0

    @Volatile var wsState: String = "OFF"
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
            wsState = "SWITCHING"
            wsConnected = false
            lastScanStatus = "Перемикання на ${ExchangeConfig.displayName(updated.exchange)}..."
        }
        notifyListeners()
        return updated
    }

    fun replaceTickersAtomic(freshMap: Map<String, TickerSnapshot>) {
        if (freshMap.isEmpty()) return
        for ((k, v) in freshMap) {
            latestTickers[k] = v
        }
    }

    fun mergeRestMetadata(restMap: Map<String, TickerSnapshot>, preserveWsPrice: Boolean) {
        if (restMap.isEmpty()) return
        for ((k, rest) in restMap) {
            val prev = latestTickers[k]
            if (preserveWsPrice && prev != null && prev.lastPrice > 0.0) {
                latestTickers[k] = rest.copy(
                    lastPrice = prev.lastPrice,
                    change24hPct = if (prev.change24hPct != 0.0) prev.change24hPct else rest.change24hPct
                )
            } else {
                latestTickers[k] = rest
            }
        }
    }

    fun updateSingleTicker(symbol: String, snap: TickerSnapshot) {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        val prev = latestTickers[norm]
        latestTickers[norm] = if (prev != null) {
            snap.copy(
                fundingRate = if (snap.fundingRate != 0.0) snap.fundingRate else prev.fundingRate,
                nextFundingTime = if (snap.nextFundingTime > 0L) snap.nextFundingTime else prev.nextFundingTime,
                openInterest = if (snap.openInterest > 0.0) snap.openInterest else prev.openInterest,
                volume24h = if (snap.volume24h > 0.0) snap.volume24h else prev.volume24h,
                fundingCycleHours = if (prev.fundingCycleHours in 1..24) prev.fundingCycleHours else snap.fundingCycleHours
            )
        } else snap
    }

    fun updateTickersFromWs(batch: List<TickerSnapshot>) {
        if (batch.isEmpty()) return
        val now = System.currentTimeMillis()
        wsLastMsgMs = now
        wsTicksCount.addAndGet(batch.size.toLong())
        val chartSym = activeChartSymbol
        for (snap in batch) {
            val prev = latestTickers[snap.symbol]
            val merged = if (prev != null) {
                snap.copy(
                    fundingRate = if (snap.fundingRate != 0.0) snap.fundingRate else prev.fundingRate,
                    nextFundingTime = if (snap.nextFundingTime > 0L) snap.nextFundingTime else prev.nextFundingTime,
                    openInterest = if (snap.openInterest > 0.0) snap.openInterest else prev.openInterest,
                    volume24h = if (snap.volume24h > 0.0) snap.volume24h else prev.volume24h,
                    fundingCycleHours = if (prev.fundingCycleHours in 1..24) prev.fundingCycleHours else snap.fundingCycleHours
                )
            } else snap
            latestTickers[snap.symbol] = merged
            if (merged.openInterest > 0.0) {
                api.recordOiSample(merged.symbol, merged.openInterest, now)
            }
            if (chartSym.isNotBlank() && merged.symbol == chartSym) {
                for (cl in chartTickListeners) {
                    try { cl(merged) } catch (_: Exception) {}
                }
            }
        }
    }

    fun getTicker(symbol: String): TickerSnapshot? =
        latestTickers[symbol] ?: latestTickers[ExchangeConfig.toLinearContractSymbol(symbol)]

    fun getRamTelemetry(): JSONObject {
        val rt = Runtime.getRuntime()
        val usedMb = (rt.totalMemory() - rt.freeMemory()) / (1024.0 * 1024.0)
        val maxMb = rt.maxMemory() / (1024.0 * 1024.0)
        return JSONObject().apply {
            put("usedMb", usedMb)
            put("maxMb", maxMb)
            put("usagePct", if (maxMb > 0.0) (usedMb / maxMb) * 100.0 else 0.0)
            put("tickerPool", latestTickers.size)
            put("apiCacheEntries", api.cacheSize())
        }
    }

    fun getWsTelemetry(): JSONObject {
        val ageSec = if (wsLastMsgMs > 0L) ((System.currentTimeMillis() - wsLastMsgMs) / 1000L).coerceAtLeast(0L) else -1L
        return JSONObject().apply {
            put("state", wsState)
            put("connected", wsConnected)
            put("ticks", wsTicksCount.get())
            put("subscribed", wsSubscribedCount)
            put("lastAgeSec", ageSec)
        }
    }

    fun notifyListeners() {
        lastUiNotifyMs.set(System.currentTimeMillis())
        for (l in listeners) {
            try { l() } catch (_: Exception) {}
        }
    }

    fun notifyListenersThrottled(minIntervalMs: Long = 1500L) {
        val now = System.currentTimeMillis()
        val prev = lastUiNotifyMs.get()
        if (now - prev >= minIntervalMs && lastUiNotifyMs.compareAndSet(prev, now)) {
            for (l in listeners) {
                try { l() } catch (_: Exception) {}
            }
        }
    }

    fun getOverlaySignalList(): List<SignalRecord> {
        if (!initialized) return emptyList()
        val list = ArrayList<SignalRecord>()
        val seen = HashSet<String>()
        for (s in journal.getOpenForTracking().sortedByDescending { it.createdAt }) {
            if (seen.add(s.id)) list.add(s)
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
        val idx = list.indexOfFirst { it.id == selectedOverlaySignalId }.let { if (it >= 0) it else 0 }
        return Pair(idx + 1, list.size)
    }

    fun cycleOverlaySignal(delta: Int): SignalRecord? {
        val list = getOverlaySignalList()
        if (list.isEmpty()) return null
        val curIdx = list.indexOfFirst { it.id == selectedOverlaySignalId }.let { if (it >= 0) it else 0 }
        val nextIdx = ((curIdx + delta) % list.size + list.size) % list.size
        val picked = list[nextIdx]
        selectedOverlaySignalId = picked.id
        notifyListeners()
        return picked
    }

    fun getTopSignalForOverlay(): SignalRecord? {
        if (!initialized) return null
        val list = getOverlaySignalList()
        if (list.isEmpty()) return null
        return list.firstOrNull { it.id == selectedOverlaySignalId }
            ?: list.firstOrNull { it.status == "ACTIVE_USER" }
            ?: list.firstOrNull { it.status == "TRACKING" }
            ?: list.firstOrNull()
    }

    fun clearJournalPreserveSettings(): Int {
        val removed = journal.clearJournalPreserveSettings()
        selectedOverlaySignalId = ""
        pinnedOverlayPreview = null
        lastScanStatus = "Журнал очищено ($removed записів) • Налаштування, Депозит і Сейф збережено"
        notifyListeners()
        return removed
    }

    fun resetDrawdownAndGuards() {
        journal.resetDrawdownAndGuards()
        val settings = prefs.resetHwmToCurrentDeposit()
        journal.recalculateOpenRiskPlans(settings)
        lastScanStatus = "🛡 DD-Brake, 3-SL Guard та Денний ліміт скинуто (HWM = $${String.format(Locale.US, "%.0f", settings.depositUsdt)})"
        notifyListeners()
    }

    fun resetDailyLossCap() {
        journal.resetDailyLossCap()
        lastScanStatus = "🛑 Денний стоп-ліміт скинуто — торгівлю відновлено"
        notifyListeners()
    }


    fun confirmUserPyramid(signalId: String, step: Int, fillPrice: Double): SignalRecord? {
        val cur = journal.findById(signalId) ?: return null
        val px = if (fillPrice.isFinite() && fillPrice > 0.0) fillPrice
        else getTicker(cur.symbol)?.lastPrice?.takeIf { it > 0.0 } ?: cur.entryPrice
        val updated = if (step >= 2) {
            journal.markPyramid2Triggered(signalId, px)
        } else {
            journal.markPyramidTriggered(signalId, px)
        } ?: return null
        val settings = prefs.load()
        ioExecutor.execute {
            val stepLbl = if (step >= 2) "ПІРАМІДА 2 (+35%)" else "ПІРАМІДА 1 (+50%)"
            val pxStr = if (px >= 1000.0) String.format(Locale.US, "%.2f", px) else if (px >= 1.0) String.format(Locale.US, "%.4f", px) else String.format(Locale.US, "%.6f", px)
            telegram.sendTradeAdvisory(
                settings, updated,
                "✅ ПІДТВЕРДЖЕНО $stepLbl: ${updated.symbol} (${updated.direction})",
                "Добір зафіксовано в журналі по ціні <code>$pxStr</code> — тепер враховується у PnL."
            )
        }
        notifyListeners()
        return updated
    }

    fun confirmPartialTp(signalId: String, step: Int, fillPrice: Double): SignalRecord? {
        val updated = journal.markPartialTpHit(signalId, step, fillPrice) ?: return null
        val settings = prefs.load()
        ioExecutor.execute {
            val stepLbl = if (step >= 2) "TP2" else "TP1"
            val slHint = if (step >= 2) "SL підтягнуто під TP1" else "SL переведено у БУ (слот ризику звільнено 🔓)"
            telegram.sendTradeAdvisory(
                settings, updated,
                "✅ ЗАФІКСОВАНО $stepLbl: ${updated.symbol} (${updated.direction})",
                "Записано часткову фіксацію ($stepLbl) у журнал. $slHint"
            )
        }
        notifyListeners()
        return updated
    }

    fun checkAndApplyAnnualVaultTransfer(): Pair<Boolean, String> {
        if (!initialized) return Pair(false, "")
        val settings = prefs.load()
        val curYear = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).get(java.util.Calendar.YEAR)
        if (settings.lastAnnualVaultTransferYear <= 0) {
            prefs.recordAnnualVaultTransfer(curYear, 0.0, settings.depositUsdt, settings.vaultUsdt, settings.hwmDepositUsdt)
            return Pair(false, "")
        }
        if (!settings.annualVaultTransferEnabled) return Pair(false, "")
        if (curYear <= settings.lastAnnualVaultTransferYear) return Pair(false, "")

        val pct = settings.annualVaultTransferPct.coerceIn(0.0, 100.0) / 100.0
        if (pct <= 0.0 || settings.vaultUsdt <= 0.01) {
            prefs.recordAnnualVaultTransfer(curYear, 0.0, settings.depositUsdt, settings.vaultUsdt, settings.hwmDepositUsdt)
            return Pair(false, "")
        }

        val moved = settings.vaultUsdt * pct
        val newVault = (settings.vaultUsdt - moved).coerceAtLeast(0.0)
        val newDep = (settings.depositUsdt + moved).coerceIn(10.0, 10_000_000.0)
        // Raise HWM to the new working deposit so transferred Safe funds are not re-skimmed on Feb 1
        val newHwm = maxOf(settings.hwmDepositUsdt, newDep)

        val updated = prefs.recordAnnualVaultTransfer(
            year = curYear,
            movedUsdt = moved,
            newDepositUsdt = newDep,
            newVaultUsdt = newVault,
            newHwmUsdt = newHwm
        )
        journal.recalculateOpenRiskPlans(updated)
        val pctInt = updated.annualVaultTransferPct.toInt()
        val msg = "🎆 Щорічний перенос із Сейфу ($curYear, $pctInt%): +$${String.format(Locale.US, "%.2f", moved)} у роботу → $${String.format(Locale.US, "%.2f", updated.depositUsdt)} | залишок у Сейфі: $${String.format(Locale.US, "%.2f", updated.vaultUsdt)}"
        lastScanStatus = msg
        ioExecutor.execute {
            telegram.sendHtml(updated, "<b>$msg</b>\nОновлено HWM до $${String.format(Locale.US, "%.2f", updated.hwmDepositUsdt)} та базу ризику (${String.format(Locale.US, "%.2f", updated.maxRiskPct)}%).")
        }
        notifyListeners()
        return Pair(true, msg)
    }

    fun checkAndApplyMonthlyHwmCompound(): Pair<Boolean, String> {
        if (!initialized) return Pair(false, "")
        val settings = prefs.load()
        if (!settings.weeklyAutoCompoundEnabled) return Pair(false, "")
        val summary = journal.getMonthlyProfitSummary()
        if (summary.prevMonthKey == settings.lastWeeklyCompoundKey) return Pair(false, "")
        if (summary.prevMonthUserTrades <= 0 || kotlin.math.abs(summary.prevMonthUserUsdt) <= 0.01) return Pair(false, "")

        val share = settings.weeklyCompoundSharePct.coerceIn(25.0, 100.0) / 100.0
        val tentativeEq = (settings.depositUsdt + summary.prevMonthUserUsdt).coerceIn(10.0, 10_000_000.0)
        val hwm = maxOf(settings.hwmDepositUsdt, 10.0)

        val toVault: Double
        val newDep: Double
        val newHwm: Double
        if (tentativeEq > hwm) {
            val newProfitAboveHwm = tentativeEq - hwm
            toVault = newProfitAboveHwm * (1.0 - share)
            newDep = (tentativeEq - toVault).coerceIn(10.0, 10_000_000.0)
            newHwm = newDep
        } else {
            toVault = 0.0
            newDep = tentativeEq
            newHwm = hwm
        }
        val addedToDep = newDep - settings.depositUsdt
        val newVault = settings.vaultUsdt + toVault

        val updated = prefs.recordMonthlyHwmCompound(
            monthKey = summary.prevMonthKey,
            addedToDepositUsdt = addedToDep,
            addedToVaultUsdt = toVault,
            newDepositUsdt = newDep,
            newVaultUsdt = newVault,
            newHwmUsdt = newHwm
        )
        journal.recalculateOpenRiskPlans(updated)
        val msg = "📅 HWM-перерахунок (${summary.prevMonthKey}, реінвест ${updated.weeklyCompoundSharePct.toInt()}%): у роботу ${if (addedToDep >= 0) "+" else ""}$${String.format(Locale.US, "%.2f", addedToDep)} → $${String.format(Locale.US, "%.2f", updated.depositUsdt)} | у Сейф +$${String.format(Locale.US, "%.2f", toVault)} (Сейф: $${String.format(Locale.US, "%.2f", updated.vaultUsdt)})"
        lastScanStatus = msg
        ioExecutor.execute {
            telegram.sendHtml(updated, "<b>$msg</b>\nОновлено базу ризику (${String.format(Locale.US, "%.2f", updated.maxRiskPct)}%) на новий місяць.")
        }
        notifyListeners()
        return Pair(true, msg)
    }

    fun applyEditableMonthlyProfit(amountUsdt: Double, mode: String): Pair<AppSettings, String> {
        val cur = prefs.load()
        val safeAmt = if (amountUsdt.isFinite()) amountUsdt.coerceIn(-1_000_000.0, 1_000_000.0) else 0.0
        val summary = journal.getMonthlyProfitSummary()
        val share = cur.weeklyCompoundSharePct.coerceIn(25.0, 100.0) / 100.0

        val isEditLast = mode.uppercase(Locale.US) == "EDIT_LAST" && cur.lastWeeklyCompoundKey.isNotBlank()
        val targetKey = if (isEditLast) cur.lastWeeklyCompoundKey else summary.currentMonthKey

        val baseDepBefore = if (isEditLast || cur.lastWeeklyCompoundKey == targetKey) {
            (cur.depositUsdt - cur.lastWeeklyAddedUsdt).coerceAtLeast(10.0)
        } else cur.depositUsdt
        val baseVaultBefore = if (isEditLast || cur.lastWeeklyCompoundKey == targetKey) {
            (cur.vaultUsdt - cur.lastWeeklyVaultAddedUsdt).coerceAtLeast(0.0)
        } else cur.vaultUsdt
        val baseHwmBefore = if (isEditLast || cur.lastWeeklyCompoundKey == targetKey) {
            maxOf(baseDepBefore, cur.hwmDepositUsdt - cur.lastWeeklyAddedUsdt.coerceAtLeast(0.0))
        } else cur.hwmDepositUsdt

        val tentativeEq = (baseDepBefore + safeAmt).coerceIn(10.0, 10_000_000.0)
        val toVault: Double
        val newDep: Double
        val newHwm: Double
        if (tentativeEq > baseHwmBefore) {
            val aboveHwm = tentativeEq - baseHwmBefore
            toVault = aboveHwm * (1.0 - share)
            newDep = (tentativeEq - toVault).coerceIn(10.0, 10_000_000.0)
            newHwm = newDep
        } else {
            toVault = 0.0
            newDep = tentativeEq
            newHwm = baseHwmBefore
        }
        val addedDep = newDep - baseDepBefore
        val newVault = baseVaultBefore + toVault

        val updated = prefs.recordMonthlyHwmCompound(targetKey, addedDep, toVault, newDep, newVault, newHwm)
        journal.recalculateOpenRiskPlans(updated)
        val msg = "📅 Місяць $targetKey (${updated.weeklyCompoundSharePct.toInt()}% реінвест): у роботу ${if (addedDep >= 0) "+" else ""}$${String.format(Locale.US, "%.2f", addedDep)} → $${String.format(Locale.US, "%.2f", updated.depositUsdt)} | у Сейф +$${String.format(Locale.US, "%.2f", toVault)}"
        notifyListeners()
        return Pair(updated, msg)
    }

    fun updateDeposit(amountUsdt: Double): AppSettings {
        val updated = prefs.updateDeposit(amountUsdt)
        journal.recalculateOpenRiskPlans(updated)
        pinnedOverlayPreview?.let { prev ->
            val dd = journal.getDdBrakeStatus(updated)
            val es = journal.getEngineState(prev.strategy)
            pinnedOverlayPreview = prev.withRiskPlan(RiskManager.calculateForSignal(prev, updated, dd, es))
        }
        notifyListeners()
        return updated
    }

    fun updateReinvestShare(sharePct: Double): AppSettings {
        val updated = prefs.updateReinvestShare(sharePct)
        notifyListeners()
        return updated
    }

    fun updateVaultUsdt(vaultUsdt: Double): AppSettings {
        val updated = prefs.updateVaultUsdt(vaultUsdt)
        notifyListeners()
        return updated
    }


    fun recordS1Breakout(symbol: String, nowMs: Long = System.currentTimeMillis()) {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        recentS1Breakouts[norm] = nowMs
        pruneAndCountS1Breadth4h(nowMs)
    }

    fun pruneAndCountS1Breadth4h(nowMs: Long = System.currentTimeMillis()): Int {
        val cutoff = nowMs - 4L * 3600L * 1000L
        val it = recentS1Breakouts.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value < cutoff) it.remove()
        }
        val cnt = recentS1Breakouts.size
        lastS1Breadth4h = cnt
        return cnt
    }

    fun setPcBroadcastEnabled(enabled: Boolean): AppSettings {
        val updated = prefs.setPcBroadcastEnabled(enabled)
        notifyListeners()
        return updated
    }

    fun regeneratePcAuthToken(): AppSettings {
        val updated = prefs.regeneratePcAuthToken()
        notifyListeners()
        return updated
    }

    fun updateEngineToggle(engine: String, enabled: Boolean): AppSettings {
        val updated = prefs.updateEngineToggle(engine, enabled)
        notifyListeners()
        return updated
    }

    fun pinPreviewForOverlay(signal: SignalRecord) {
        val settings = prefs.load()
        val dd = journal.getDdBrakeStatus(settings)
        val es = journal.getEngineState(signal.strategy)
        val plan = RiskManager.calculateForSignal(signal, settings, dd, es)
        pinnedOverlayPreview = signal.withRiskPlan(plan)
        selectedOverlaySignalId = signal.id
        notifyListeners()
    }

    fun validateUserEntry(signal: SignalRecord, actualEntryPrice: Double): String? {
        val livePrice = getTicker(signal.symbol)?.lastPrice ?: signal.entryPrice
        val entryPx = if (actualEntryPrice.isFinite() && actualEntryPrice > 0.0) actualEntryPrice else livePrice
        if (!entryPx.isFinite() || entryPx <= 0.0) {
            return "🛑 Некоректна ціна входу"
        }
        val isL = signal.direction == "LONG"
        if (signal.slPrice > 0.0 && ((isL && entryPx <= signal.slPrice) || (!isL && entryPx >= signal.slPrice))) {
            return "🛑 Вхід заблоковано: ціна ($entryPx) вже за рівнем SL (${signal.slPrice})"
        }
        return null
    }

    fun confirmUserEntry(signal: SignalRecord, actualEntryPrice: Double): SignalRecord {
        val settingsNow = prefs.load()
        val livePrice = getTicker(signal.symbol)?.lastPrice ?: signal.entryPrice
        val entryPx = if (actualEntryPrice > 0.0) actualEntryPrice else livePrice
        val dd = journal.getDdBrakeStatus(settingsNow)
        val es = journal.getEngineState(signal.strategy)
        val sizedSig = if (signal.positionSizeUsdt <= 0.0) {
            signal.withRiskPlan(RiskManager.calculateForSignal(signal, settingsNow, dd, es))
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
        val newStatus = if (wR > 0.0) "WIN" else "LOSS"
        val updated = journal.markOutcome(
            id = sig.id,
            newStatus = newStatus,
            exitPrice = exitPx,
            pnlPct = wPct,
            pnlR = wR,
            markLearned = true,
            note = "Manual Exit (${sig.canonicalEngine()} | ${sig.session})",
            pnlUsdt = wUsdt,
            accruedFundingPct = accFund
        ) ?: return null

        journal.recalculateOpenRiskPlans(exitSettings)
        val stats = journal.getSummaryStats(exitSettings)
        val engState = journal.getEngineState(updated.strategy)
        ioExecutor.execute {
            telegram.sendOutcome(
                settings = exitSettings,
                s = updated,
                wrPct = stats.optDouble("winrate", 0.0),
                engState = engState
            )
        }
        notifyListeners()
        return updated
    }

    fun buildFullStateJson(includeSecrets: Boolean = true): JSONObject {
        val settings = prefs.load()
        val signals = journal.getRecentSignals(50)
        val sigArr = JSONArray()
        val ddBrake = journal.getDdBrakeStatus(settings)
        val engStates = journal.getEngineLearningStates()

        for (s in signals) {
            val es = engStates[s.canonicalEngine()] ?: EngineRiskState(s.canonicalEngine())
            val sized = if ((s.status == "TRACKING" || s.status == "ACTIVE_USER") && s.positionSizeUsdt <= 0.0) {
                s.withRiskPlan(RiskManager.calculateForSignal(s, settings, ddBrake, es))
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

        val stats = journal.getSummaryStats(settings)
        val sess = brain.detectCurrentSession()
        val dailyLoss = journal.getDailyLossState(settings.depositUsdt, settings.dailyLossCapR, settings.dailyLossCapPct)
        val monthlySum = journal.getMonthlyProfitSummary()
        val openMargin = stats.optDouble("openMarginUsdt", 0.0)
        val openRisk = stats.optDouble("openRiskUsdt", 0.0)
        val freeDeposit = (settings.depositUsdt - openMargin).coerceAtLeast(0.0)

        return JSONObject().apply {
            put("appVersion", BuildConfig.VERSION_NAME)
            put("exchange", ExchangeConfig.normalize(settings.exchange))
            put("exchangeLabel", ExchangeConfig.displayName(settings.exchange))
            put("scannerRunning", scannerRunning.get())
            put("currentSession", sess)
            put("marketRegime", currentRegime.toJson())
            put("spotBarbell", spotBarbell.toJson())
            put("m3State", m3MarketState.toJson())
            put("s1Breadth4h", pruneAndCountS1Breadth4h())
            put("dynamicTradFiCount", AssetFilter.dynamicTradFiCount())
            put("ws", getWsTelemetry())
            put("pcServerUrl", pcServerUrl)
            put("lastScanTime", lastScanTime)
            put("lastScanDurationMs", lastScanDurationMs)
            put("lastScanStatus", lastScanStatus)
            put("selectedOverlaySignalId", selectedOverlaySignalId)
            put("ram", getRamTelemetry())
            put("signals", sigArr)
            put("riskSummary", JSONObject().apply {
                put("depositUsdt", settings.depositUsdt)
                put("vaultUsdt", settings.vaultUsdt)
                put("hwmDepositUsdt", settings.hwmDepositUsdt)
                put("totalWealthUsdt", settings.depositUsdt + settings.vaultUsdt)
                put("freeDepositUsdt", freeDeposit)
                put("usedMarginUsdt", openMargin)
                put("openRiskUsdt", openRisk)
                put("maxRiskPct", settings.maxRiskPct)
                put("maxLeverage", settings.maxLeverage)
            })
            put("ddBrake", ddBrake.toJson(settings.ddBrakeEnabled))
            put("dailyLoss", dailyLoss.toJson(settings))
            put("weeklyCompound", monthlySum.toJson(settings))
            put("macroNews", MacroNewsGuard.evaluate().toJson(settings.macroNewsGuardEnabled))
            put("coinMemoryPaused", journal.getCoinMemoryPausedJson(settings))
            put("journalStats", stats)
            put("settings", settings.toJson(includeSecrets = includeSecrets))
        }
    }
}
