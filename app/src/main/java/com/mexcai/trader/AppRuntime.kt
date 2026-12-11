package com.mexcai.trader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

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

    val scannerRunning = AtomicBoolean(false)
    val latestTickers = ConcurrentHashMap<String, TickerSnapshot>()
    val listeners = CopyOnWriteArrayList<() -> Unit>()

    @Volatile
    var pcServerUrl: String = ""
    @Volatile
    var lastScanTime: Long = 0L
    @Volatile
    var lastScanStatus: String = "Готовий до запуску"
    @Volatile
    var selectedOverlaySignalId: String = ""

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

    fun notifyListeners() {
        for (cb in listeners) {
            try {
                cb.invoke()
            } catch (_: Exception) {
            }
        }
    }

    fun getTopSignalForOverlay(): SignalRecord? {
        if (selectedOverlaySignalId.isNotBlank()) {
            journal.findById(selectedOverlaySignalId)?.let { return it }
        }
        val activeUser = journal.getActiveUserTrades().firstOrNull()
        if (activeUser != null) return activeUser
        return journal.getRecentSignals(10).firstOrNull { it.status == "TRACKING" }
            ?: journal.getRecentSignals(1).firstOrNull()
    }

    fun confirmUserEntry(signal: SignalRecord, actualEntryPrice: Double): SignalRecord {
        val livePrice = latestTickers[signal.symbol]?.lastPrice ?: signal.entryPrice
        val entryPx = if (actualEntryPrice > 0.0) actualEntryPrice else livePrice
        val updated = journal.markUserEntry(signal, entryPx)
        selectedOverlaySignalId = updated.id
        val settings = prefs.load()
        Thread {
            telegram.sendTradeEntered(settings, updated)
        }.start()
        notifyListeners()
        return updated
    }

    fun confirmUserExit(signalId: String, actualExitPrice: Double): SignalRecord? {
        val sig = journal.findById(signalId) ?: return null
        val livePrice = latestTickers[sig.symbol]?.lastPrice ?: sig.entryPrice
        val exitPx = if (actualExitPrice > 0.0) actualExitPrice else livePrice
        val baseEntry = if (sig.userEntryPrice > 0.0) sig.userEntryPrice else sig.entryPrice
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

        brain.learnFromOutcome(updated.copy(learned = false))
        val stats = journal.getSummaryStats()
        val settings = prefs.load()
        Thread {
            telegram.sendOutcome(
                settings = settings,
                s = updated,
                wrPct = stats.optDouble("winrate", 0.0),
                learnedCount = brain.toBrainJson().optInt("learnedTrades", 0)
            )
        }.start()
        notifyListeners()
        return updated
    }

    fun buildFullStateJson(): JSONObject {
        val settings = prefs.load()
        val signals = journal.getRecentSignals(40)
        val sigArr = JSONArray()
        for (s in signals) {
            val o = s.toJson()
            val live = latestTickers[s.symbol]?.lastPrice ?: s.entryPrice
            o.put("livePrice", live)
            val base = if (s.userEntryPrice > 0.0) s.userEntryPrice else s.entryPrice
            val unrealPct = if (base > 0.0) {
                if (s.direction == "LONG") ((live - base) / base) * 100.0 else ((base - live) / base) * 100.0
            } else 0.0
            o.put("livePnlPct", unrealPct)
            sigArr.put(o)
        }

        return JSONObject().apply {
            put("appVersion", BuildConfig.VERSION_NAME)
            put("scannerRunning", scannerRunning.get())
            put("currentSession", brain.detectCurrentSession())
            put("pcServerUrl", pcServerUrl)
            put("lastScanTime", lastScanTime)
            put("lastScanStatus", lastScanStatus)
            put("selectedOverlaySignalId", selectedOverlaySignalId)
            put("signals", sigArr)
            put("journalStats", journal.getSummaryStats())
            put("brain", brain.toBrainJson())
            put("settings", settings.toJson())
        }
    }
}
