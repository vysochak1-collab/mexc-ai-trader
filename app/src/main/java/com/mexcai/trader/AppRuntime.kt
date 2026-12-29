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
    lateinit var updater: GitHubUpdater
        private set
    /** v28.18: the "Акції" tab with its own trades, deposit and rules. */
    lateinit var stocks: StockDesk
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
    // Share of Top-30 alts above EMA50_1D, -1 = not known yet
    @Volatile var altsAboveEma50Pct: Double = -1.0
    @Volatile var updateInfo: GitHubUpdater.UpdateInfo? = null

    private const val MIN_FULL_TICKER_LIST = 80

    /** Deposit, Safe and HWM are read, computed and written as one step (service, UI and PC thread all do it). */
    private val capitalLock = Any()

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
            updater = GitHubUpdater(appCtx)
            stocks = StockDesk(
                file = java.io.File(appCtx.filesDir, "stocks.json"),
                data = StockApi(),
                out = StockNotifier(appCtx),
                mainDeposit = { prefs.load().depositUsdt },
                yearlyReturn = { prefs.load().let { if (it.annualVaultTransferEnabled) it.annualVaultTransferPct.coerceIn(0.0, 100.0) / 100.0 else 0.0 } },
                quote = ::streamedStockTick
            )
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
        dropDelisted(freshMap)
    }

    /**
     * v28.12: a coin that left the exchange stayed here with its last 24h turnover until the app was restarted and
     * occupied a place in the Top-10 of Turtle-C4 and in the Top-30 of the Spot trigger. [full] is the whole list of the
     * exchange; an incomplete answer removes nothing, and coins with an open trade keep their last price.
     */
    private fun dropDelisted(full: Map<String, TickerSnapshot>) {
        if (full.size < MIN_FULL_TICKER_LIST || !initialized) return
        val open = journal.getOpenForTracking().mapTo(HashSet()) { it.symbol }
        latestTickers.keys.removeAll { it !in full && it !in open }
    }

    fun mergeRestMetadata(restMap: Map<String, TickerSnapshot>, preserveWsPrice: Boolean) {
        if (restMap.isEmpty()) return
        val now = System.currentTimeMillis()
        for ((k, rest) in restMap) {
            val prev = latestTickers[k]
            // Only a price that is still being streamed is better than the REST one. Coins outside the stream
            // (Bybit topics, backup exchange) used to keep their first price for hours.
            if (preserveWsPrice && prev != null && prev.lastPrice > 0.0 && now - prev.priceTsMs < 20_000L) {
                latestTickers[k] = rest.copy(
                    lastPrice = prev.lastPrice,
                    change24hPct = if (prev.change24hPct != 0.0) prev.change24hPct else rest.change24hPct,
                    priceTsMs = prev.priceTsMs
                )
            } else {
                latestTickers[k] = rest
            }
        }
        dropDelisted(restMap)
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

    /**
     * Price of a stock contract from the common list of MEXC, null when it is older than 30 s or the list belongs to another exchange.
     * v28.20: also while the stream is down, since the list is then renewed every 15 s by a single request for all contracts.
     */
    private fun streamedStockTick(contract: String): StockTick? {
        if (activeExchange() != ExchangeConfig.MEXC) return null
        val t = latestTickers[contract.replace("_", "")] ?: return null
        if (t.lastPrice <= 0.0 || System.currentTimeMillis() - t.priceTsMs > 30_000L) return null
        return StockTick(t.lastPrice, 0.0, 0.0, t.volume24h, t.fundingRate, t.priceTsMs)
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

    private fun openOverlaySignals(): List<SignalRecord> {
        if (!initialized) return emptyList()
        val list = ArrayList<SignalRecord>()
        val seen = HashSet<String>()
        for (s in journal.getOpenForTracking().sortedByDescending { it.createdAt }) {
            if (seen.add(s.id)) list.add(s)
        }
        pinnedOverlayPreview?.let { prev ->
            if (seen.add(prev.id)) list.add(0, prev)
        }
        return list
    }

    fun getOverlaySignalList(): List<SignalRecord> {
        if (!initialized) return emptyList()
        return openOverlaySignals().ifEmpty { journal.getRecentSignals(1) }
    }

    /** v28.20: one page of the floating widget, a crypto signal or a stock. */
    class OverlayItem(val id: String, val signal: SignalRecord?, val stock: StockTrade?)

    /** Crypto first, then the stocks. The last closed crypto signal is shown only when there is nothing else at all. */
    private fun overlayItems(): List<OverlayItem> {
        if (!initialized) return emptyList()
        val shares = stocks.overlayTrades().map { OverlayItem(it.id, null, it) }
        val coins = if (shares.isEmpty()) getOverlaySignalList() else openOverlaySignals()
        return coins.map { OverlayItem(it.id, it, null) } + shares
    }

    private fun shownItem(list: List<OverlayItem>): OverlayItem? =
        list.firstOrNull { it.id == selectedOverlaySignalId }
            ?: list.firstOrNull { it.signal?.status == "ACTIVE_USER" }
            ?: list.firstOrNull { it.stock?.ownOpen == true }
            ?: list.firstOrNull { it.signal?.status == "TRACKING" }
            ?: list.firstOrNull { it.stock != null }
            ?: list.firstOrNull()

    /** The page of the widget that is on the screen, null when there is nothing to show. */
    fun getOverlayItem(): OverlayItem? = shownItem(overlayItems())

    fun getOverlayPositionInfo(): Pair<Int, Int> {
        val list = overlayItems()
        val shown = shownItem(list) ?: return Pair(0, 0)
        return Pair(list.indexOf(shown) + 1, list.size)
    }

    fun cycleOverlaySignal(delta: Int) {
        val list = overlayItems()
        val shown = shownItem(list) ?: return
        selectedOverlaySignalId = list[((list.indexOf(shown) + delta) % list.size + list.size) % list.size].id
        notifyListeners()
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
            val pxStr = PriceFmt.fmt(px)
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

    fun checkAndApplyAnnualVaultTransfer(): Pair<Boolean, String> = synchronized(capitalLock) { annualVaultTransferLocked() }

    private fun annualVaultTransferLocked(): Pair<Boolean, String> {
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

        val rawMoved = settings.vaultUsdt * pct
        val cap = settings.maxWorkingDepositUsdt
        val moved = if (cap >= 100.0) minOf(rawMoved, (cap - settings.depositUsdt).coerceAtLeast(0.0)) else rawMoved
        if (moved <= 0.01) {
            prefs.recordAnnualVaultTransfer(curYear, 0.0, settings.depositUsdt, settings.vaultUsdt, settings.hwmDepositUsdt)
            return Pair(false, "")
        }
        val newVault = (settings.vaultUsdt - moved).coerceAtLeast(0.0)
        val newDep = (settings.depositUsdt + moved).coerceIn(10.0, 10_000_000.0)
        // Raise HWM to the new working deposit so transferred Safe funds are not re-skimmed on Feb 1
        // v28.10: shift HWM by the moved amount. max(hwm, newDep) let the transfer itself "repay" a drawdown,
        // so 60% of the recovery was skimmed to the Safe while trading was still under water.
        val newHwm = maxOf(settings.hwmDepositUsdt + moved, newDep)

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
            telegram.sendHtml(updated, "<b>$msg</b>\nОновлено HWM до $${String.format(Locale.US, "%.2f", updated.hwmDepositUsdt)} та базу ризику (${updated.riskLabel()}).")
        }
        notifyListeners()
        return Pair(true, msg)
    }

    fun checkAndApplyMonthlyHwmCompound(): Pair<Boolean, String> = synchronized(capitalLock) { monthlyHwmCompoundLocked() }

    private fun monthlyHwmCompoundLocked(): Pair<Boolean, String> {
        if (!initialized) return Pair(false, "")
        val settings = prefs.load()
        if (!settings.weeklyAutoCompoundEnabled) return Pair(false, "")
        val summary = journal.getMonthlyProfitSummary()
        if (summary.prevMonthKey == settings.lastWeeklyCompoundKey) return Pair(false, "")
        // v28.19: while the "Акції" tab uses the same deposit, its result of the month is a part of the same settlement
        val fromStocks = stocks.monthResult(summary.prevMonthKey, ownPot = false)
        val monthUsdt = summary.prevMonthUserUsdt + fromStocks.usd
        if (summary.prevMonthUserTrades + fromStocks.trades <= 0 || kotlin.math.abs(monthUsdt) <= 0.01) return Pair(false, "")

        val share = settings.weeklyCompoundSharePct.coerceIn(25.0, 100.0) / 100.0
        val tentativeEq = (settings.depositUsdt + monthUsdt).coerceIn(10.0, 10_000_000.0)
        val hwm = maxOf(settings.hwmDepositUsdt, 10.0)

        var toVault: Double
        var newDep: Double
        var newHwm: Double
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
        val cap = settings.maxWorkingDepositUsdt
        if (cap >= 100.0 && newDep > cap) {
            toVault += (newDep - cap)
            newDep = cap
            newHwm = minOf(newHwm, cap)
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
        val msg = "📅 HWM-перерахунок (${summary.prevMonthKey}, реінвест ${updated.weeklyCompoundSharePct.toInt()}%): у роботу ${if (addedToDep >= 0) "+" else ""}$${String.format(Locale.US, "%.2f", addedToDep)} → $${String.format(Locale.US, "%.2f", updated.depositUsdt)} | у Сейф +$${String.format(Locale.US, "%.2f", toVault)} (Сейф: $${String.format(Locale.US, "%.2f", updated.vaultUsdt)})" +
            (if (fromStocks.trades > 0) " • з них акції ${if (fromStocks.usd >= 0) "+" else "-"}$${String.format(Locale.US, "%.2f", kotlin.math.abs(fromStocks.usd))}" else "")
        lastScanStatus = msg
        ioExecutor.execute {
            telegram.sendHtml(updated, "<b>$msg</b>\nОновлено базу ризику (${updated.riskLabel()}) на новий місяць.")
        }
        notifyListeners()
        return Pair(true, msg)
    }

    fun applyEditableMonthlyProfit(amountUsdt: Double, mode: String): Pair<AppSettings, String> =
        synchronized(capitalLock) { editableMonthlyProfitLocked(amountUsdt, mode) }

    private fun editableMonthlyProfitLocked(amountUsdt: Double, mode: String): Pair<AppSettings, String> {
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
        var toVault: Double
        var newDep: Double
        var newHwm: Double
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
        val cap = cur.maxWorkingDepositUsdt
        if (cap >= 100.0 && newDep > cap) {
            toVault += (newDep - cap)
            newDep = cap
            newHwm = minOf(newHwm, cap)
        }
        val addedDep = newDep - baseDepBefore
        val newVault = baseVaultBefore + toVault

        val updated = prefs.recordMonthlyHwmCompound(targetKey, addedDep, toVault, newDep, newVault, newHwm)
        journal.recalculateOpenRiskPlans(updated)
        val msg = "📅 Місяць $targetKey (${updated.weeklyCompoundSharePct.toInt()}% реінвест): у роботу ${if (addedDep >= 0) "+" else ""}$${String.format(Locale.US, "%.2f", addedDep)} → $${String.format(Locale.US, "%.2f", updated.depositUsdt)} | у Сейф +$${String.format(Locale.US, "%.2f", toVault)}"
        notifyListeners()
        return Pair(updated, msg)
    }

    /**
     * v28.12: the ceiling works at once, whenever the deposit or the ceiling changes. It used to wait for the monthly
     * settlement, which does not even run in a month without confirmed trades. Returns the amount moved to the Safe.
     */
    private fun enforceCeilingLocked(): Pair<AppSettings, Double> {
        val s = prefs.load()
        val (dep, moved) = CapitalRules.aboveCeiling(s.depositUsdt, s.maxWorkingDepositUsdt)
        if (moved <= 0.0) return Pair(s, 0.0)
        val updated = prefs.recordCeilingMove(moved, dep, s.vaultUsdt + moved, minOf(s.hwmDepositUsdt, dep))
        val msg = "🧱 Стеля депозиту $${String.format(Locale.US, "%.0f", s.maxWorkingDepositUsdt)}: $${String.format(Locale.US, "%.2f", moved)} перенесено з роботи у Сейф"
        lastScanStatus = msg
        ioExecutor.execute { telegram.sendHtml(updated, "<b>$msg</b>\nПереведіть цю суму з ф'ючерсного рахунку.") }
        return Pair(updated, moved)
    }

    /** Sets the manual ceiling of the working deposit (0 = none). Second value: moved to the Safe right now. */
    fun updateMaxWorkingDeposit(amountUsdt: Double): Pair<AppSettings, Double> {
        val res = synchronized(capitalLock) {
            prefs.updateMaxWorkingDeposit(amountUsdt)
            enforceCeilingLocked()
        }
        journal.recalculateOpenRiskPlans(res.first)
        notifyListeners()
        return res
    }

    fun saveSettingsFromJson(jsonStr: String): AppSettings = synchronized(capitalLock) {
        prefs.saveFromJson(jsonStr)
        enforceCeilingLocked().first
    }

    /**
     * Looks up the newest GitHub Release. Automatic calls (force = false) are limited to one per 12 hours and return
     * null when it is too early; the result is kept in [updateInfo] for the UI.
     */
    fun checkForUpdate(force: Boolean): GitHubUpdater.UpdateInfo? {
        if (!initialized) return null
        val now = System.currentTimeMillis()
        val age = now - prefs.getLastUpdateCheckMs()
        if (!force && age in 0L until 12L * 3600L * 1000L && updateInfo?.ok == true) return null
        if (!force && age in 0L until 30L * 60L * 1000L) return null
        prefs.setLastUpdateCheckMs(now)
        val s = prefs.load()
        val info = updater.checkLatestRelease(s.githubOwner, s.githubRepo, s.githubToken)
        updateInfo = info
        notifyListeners()
        return info
    }

    fun exportBackup(): String {
        val bundle = brain.exportExperienceBundle(journal, prefs.load(), prefs.exportState())
        return try { JSONObject(bundle).put("stocks", stocks.exportJson()).toString(2) } catch (_: Exception) { bundle }
    }

    /**
     * Restores a backup file. On a new installation (no money entered yet) the settings, the deposit, the Safe and the
     * running Spot cycle come back as well. Otherwise only trades are added, and a new installation never books last
     * month's profit again: the deposit typed by hand already contains it (before v28.12 it was added twice).
     */
    fun importBackup(raw: String, merge: Boolean): String {
        val msg = synchronized(capitalLock) {
            val before = prefs.load()
            val firstRun = before.lastWeeklyCompoundKey.isBlank()
            val noMoneyYet = firstRun && before.vaultUsdt < 0.01 && kotlin.math.abs(before.depositUsdt - AppSettings().depositUsdt) < 0.01
            val sizeBefore = journal.size()
            val res = brain.importExperienceBundle(raw, merge, journal)
            val state = JSONObject(raw).optJSONObject("state")
            if (noMoneyYet && state?.optJSONObject("settings") != null) {
                val s = prefs.restoreState(state)
                // Short on purpose: Android 12+ shows only two lines of a toast
                "Відновлено: угод ${journal.size()}, депозит $${String.format(Locale.US, "%.0f", s.depositUsdt)}, Сейф $${String.format(Locale.US, "%.0f", s.vaultUsdt)}. Telegram введіть заново"
            } else {
                if (firstRun && journal.size() != sizeBefore) prefs.markMonthSettled(journal.getMonthlyProfitSummary().prevMonthKey)
                res
            }
        }
        // v28.18: trades of the "Акції" tab have their own part in the backup
        try { JSONObject(raw).optJSONObject("stocks")?.let { stocks.importJson(it, merge) } } catch (_: Exception) {}
        notifyListeners()
        return msg
    }

    /** Why the scanner would refuse this signal right now, or null. The Chart tab used to show such setups as active. */
    fun entryBlockReason(sig: SignalRecord, settings: AppSettings, nowMs: Long = System.currentTimeMillis()): String? {
        val engine = sig.canonicalEngine()
        val open = journal.getOpenForTracking()
        if (open.any { it.symbol == sig.symbol }) return "угода по цій монеті вже відкрита"
        if (journal.hasRecentSignal(sig.symbol)) return "пауза 8 год після попередньої угоди по монеті"
        if (engine == "S1_SHORT") {
            val vol = getTicker(sig.symbol)?.volume24h ?: 0.0
            if (vol in 0.01..4_999_999.99) return "обсяг 24h менший за $5 млн"
            val need = settings.minS1Breadth4h.coerceIn(1, 10)
            val have = pruneAndCountS1Breadth4h(nowMs)
            if (have < need) return if (have == 1) "вниз пробила лише 1 монета, потрібно $need" else "вниз пробило монет: $have, потрібно $need"
        }
        if (engine == "TURTLE_C4" && settings.safeProfileEnabled && brain.isC4BreadthOverheated(altsAboveEma50Pct)) {
            return "обережний профіль: понад 60% альтів уже вище EMA50"
        }
        if (settings.dailyLossCapEnabled &&
            journal.getDailyLossState(settings.depositUsdt, settings.dailyLossCapR, settings.dailyLossCapPct, nowMs).active
        ) return "спрацював денний стоп-ліміт"
        if (settings.macroNewsGuardEnabled && MacroNewsGuard.evaluate(nowMs).inBlackout) return "пауза через макро-новини"
        if (journal.countOpenRiskSlots(settings.beSlotUnlockEnabled) >= settings.maxSlots.coerceIn(1, 10)) return "усі ризик-слоти зайняті"
        if (journal.countFilledOrConfirmedLast24h(nowMs) >= settings.dailyTarget) return "вичерпано ліміт угод за 24 год"
        return null
    }

    fun updateDeposit(amountUsdt: Double): AppSettings {
        val updated = synchronized(capitalLock) {
            prefs.updateDeposit(amountUsdt)
            enforceCeilingLocked().first
        }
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
        val updated = synchronized(capitalLock) { prefs.updateVaultUsdt(vaultUsdt) }
        notifyListeners()
        return updated
    }


    fun recordS1Breakout(symbol: String, nowMs: Long = System.currentTimeMillis()) {
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        // v28.10: stamp with the 4H candle close, not with the scan time. Re-stamping on every scan kept a
        // breakout alive for ~5.5h, so breakouts of the previous 4H candle were counted into "roll_4h >= 3".
        val barMs = 14_400_000L
        recentS1Breakouts[norm] = (nowMs / barMs) * barMs
        pruneAndCountS1Breadth4h(nowMs)
    }

    fun pruneAndCountS1Breadth4h(nowMs: Long = System.currentTimeMillis()): Int {
        val cutoff = nowMs - 4L * 3600L * 1000L
        val it = recentS1Breakouts.entries.iterator()
        while (it.hasNext()) {
            if (it.next().value <= cutoff) it.remove()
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

    /**
     * The record the scanner already tracks for this setup. The chart evaluates the coin again and gets a new id, so
     * confirming the entry there used to create a second open trade on the same coin.
     */
    private fun resolveOpenRecord(signal: SignalRecord): SignalRecord =
        journal.findById(signal.id)
            ?: journal.getOpenForTracking().firstOrNull {
                it.symbol == signal.symbol && it.direction == signal.direction && it.canonicalEngine() == signal.canonicalEngine()
            }
            ?: signal

    fun validateUserEntry(requested: SignalRecord, actualEntryPrice: Double): String? {
        val signal = resolveOpenRecord(requested)
        if (signal.status == "WIN" || signal.status == "LOSS" || signal.status == "CLOSED_MANUAL") return "🛑 Ця угода вже закрита"
        if (signal.userEntered && signal.id != requested.id ||
            journal.getOpenForTracking().any { it.symbol == signal.symbol && it.userEntered && it.id != signal.id }
        ) return "🛑 По ${signal.symbol} вже є ваша підтверджена угода"
        val livePrice = getTicker(signal.symbol)?.lastPrice ?: signal.entryPrice
        val entryPx = if (actualEntryPrice.isFinite() && actualEntryPrice > 0.0) actualEntryPrice else livePrice
        if (!entryPx.isFinite() || entryPx <= 0.0) {
            return "🛑 Некоректна ціна входу"
        }
        val isL = signal.direction == "LONG"
        if (signal.slPrice > 0.0 && ((isL && entryPx <= signal.slPrice) || (!isL && entryPx >= signal.slPrice))) {
            return "🛑 Вхід заблоковано: ціна (${PriceFmt.fmt(entryPx)}) вже за рівнем SL (${PriceFmt.fmt(signal.slPrice)})"
        }
        return null
    }

    fun confirmUserEntry(requested: SignalRecord, actualEntryPrice: Double): SignalRecord {
        val signal = resolveOpenRecord(requested)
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

    /** Loads the real funding of a closed trade. Without network the estimate stays and housekeeping tries again. */
    fun refineFunding(rec: SignalRecord): SignalRecord {
        if (rec.fundingExact || rec.exitAt <= 0L || !prefs.load().fundingInPnlEnabled) return rec
        val from = rec.positionOpenedAt()
        val paid = api.fetchFundingSettlements(rec.symbol, from, rec.exitAt, rec.exchange) ?: return rec
        val bars = if (paid.isEmpty()) emptyList() else {
            val count = ((System.currentTimeMillis() - from) / 14_400_000L).toInt() + 3
            api.fetchKlines(rec.symbol, "4h", count.coerceIn(10, 450), exchange = rec.exchange)
        }
        if (paid.isNotEmpty() && bars.isEmpty()) return rec
        return journal.applyExactFunding(rec.id, paid) { ts -> bars.lastOrNull { it.time <= ts }?.open ?: 0.0 } ?: rec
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
        ioExecutor.execute {
            val exact = refineFunding(updated)
            telegram.sendOutcome(
                settings = exitSettings,
                s = exact,
                wrPct = journal.getSummaryStats(exitSettings).optDouble("winrate", 0.0),
                engState = journal.getEngineState(updated.strategy)
            )
            notifyListeners()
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
            updateInfo?.let { put("update", it.toJson()) }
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
                put("riskS1Pct", settings.riskS1Pct)
                put("riskC4Pct", settings.riskC4Pct)
                // What a Turtle-C4 trade would risk today
                put("riskC4NowPct", (settings.riskC4Pct * spotBarbell.c4RiskMult * (if (settings.safeProfileEnabled) 0.5 else 1.0)).coerceIn(0.25, 4.5))
                put("stopsFrozenNow", settings.nightStopsFrozen && NightStops.isFrozen(System.currentTimeMillis()))
                put("maxLeverage", settings.maxLeverage)
            })
            put("ddBrake", ddBrake.toJson(settings.ddBrakeEnabled))
            put("dailyLoss", dailyLoss.toJson(settings))
            put("weeklyCompound", monthlySum.toJson(settings))
            put("macroNews", MacroNewsGuard.evaluate().toJson(settings.macroNewsGuardEnabled))
            put("coinMemoryPaused", journal.getCoinMemoryPausedJson(settings))
            put("journalStats", stats)
            put("settings", settings.toJson(includeSecrets = includeSecrets))
            put("stocks", stocks.toJson())
        }
    }
}
