package com.mexcai.trader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

data class DailyLossState(
    val active: Boolean = false,
    val sumR24h: Double = 0.0,
    val sumUsdt24h: Double = 0.0,
    val lossPct24h: Double = 0.0,
    val reason: String = ""
) {
    fun toJson(settings: AppSettings): JSONObject = JSONObject().apply {
        put("enabled", settings.dailyLossCapEnabled)
        put("active", active && settings.dailyLossCapEnabled)
        put("sumR24h", sumR24h)
        put("sumUsdt24h", sumUsdt24h)
        put("lossPct24h", lossPct24h)
        put("limitR", settings.dailyLossCapR)
        put("limitPct", settings.dailyLossCapPct)
        put("reason", reason)
    }
}

data class MonthlyProfitSummary(
    val currentMonthKey: String = "",
    val currentMonthUserUsdt: Double = 0.0,
    val currentMonthUserTrades: Int = 0,
    val currentMonthAllUsdt: Double = 0.0,
    val prevMonthKey: String = "",
    val prevMonthUserUsdt: Double = 0.0,
    val prevMonthUserTrades: Int = 0
) {
    fun toJson(settings: AppSettings): JSONObject = JSONObject().apply {
        put("enabled", settings.weeklyAutoCompoundEnabled)
        put("sharePct", settings.weeklyCompoundSharePct)
        put("currentWeekKey", currentMonthKey)
        put("currentWeekUserUsdt", currentMonthUserUsdt)
        put("currentWeekUserTrades", currentMonthUserTrades)
        put("currentWeekAllUsdt", currentMonthAllUsdt)
        put("prevWeekKey", prevMonthKey)
        put("prevWeekUserUsdt", prevMonthUserUsdt)
        put("prevWeekUserTrades", prevMonthUserTrades)
        put("lastSettledKey", settings.lastWeeklyCompoundKey)
        put("lastAddedUsdt", settings.lastWeeklyAddedUsdt)
        put("lastVaultAddedUsdt", settings.lastWeeklyVaultAddedUsdt)
        put("lastSettledAt", settings.lastWeeklyCompoundAt)
        put("vaultUsdt", settings.vaultUsdt)
        put("hwmDepositUsdt", settings.hwmDepositUsdt)
        put("totalWealthUsdt", settings.depositUsdt + settings.vaultUsdt)
    }
}

class SignalJournal(context: Context) {
    private val lock = Any()
    private val logFile = File(context.filesDir, "ai_experience_log.jsonl")
    private val metaFile = File(context.filesDir, "journal_meta.json")
    private val records = mutableListOf<SignalRecord>()
    private val maxRecordsInMemory = 4000
    private var ddResetAt: Long = 0L
    private var dailyLossResetAt: Long = 0L

    init {
        loadMeta()
        loadFromDisk()
        purgeInvalidLegacyTracking()
    }

    private fun purgeInvalidLegacyTracking() = synchronized(lock) {
        val before = records.size
        records.removeAll { (it.status == "TRACKING" || it.status == "ACTIVE_USER") && AssetFilter.isExcludedForTrading(it.symbol, allowBtc = (it.canonicalEngine() == "TURTLE_C4")) }
        if (records.size != before) {
            persistAllLocked()
        }
    }

    private fun loadMeta() = synchronized(lock) {
        if (!metaFile.exists()) return
        try {
            val o = JSONObject(metaFile.readText(Charsets.UTF_8))
            ddResetAt = o.optLong("ddShieldResetAt", 0L)
            dailyLossResetAt = o.optLong("dailyLossResetAt", 0L)
        } catch (_: Exception) {
        }
    }

    private fun saveMetaLocked() {
        try {
            val o = JSONObject().apply {
                put("ddShieldResetAt", ddResetAt)
                put("dailyLossResetAt", dailyLossResetAt)
            }
            val tmp = File(metaFile.parentFile, metaFile.name + ".tmp")
            tmp.writeText(o.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(metaFile)) {
                metaFile.writeText(o.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    fun resetDrawdownAndGuards(): Long = synchronized(lock) {
        val now = System.currentTimeMillis()
        ddResetAt = now
        dailyLossResetAt = now
        saveMetaLocked()
        now
    }

    fun resetDailyLossCap(): Long = synchronized(lock) {
        val now = System.currentTimeMillis()
        dailyLossResetAt = now
        saveMetaLocked()
        now
    }

    fun clearJournalPreserveSettings(): Int = synchronized(lock) {
        val removed = records.size
        records.clear()
        ddResetAt = System.currentTimeMillis()
        dailyLossResetAt = ddResetAt
        saveMetaLocked()
        persistAllLocked()
        removed
    }

    private fun loadFromDisk() = synchronized(lock) {
        records.clear()
        if (!logFile.exists()) return
        try {
            logFile.forEachLine(Charsets.UTF_8) { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    try {
                        records.add(SignalRecord.fromJson(JSONObject(trimmed)))
                    } catch (_: Exception) {
                    }
                }
            }
            if (records.size > maxRecordsInMemory) {
                val trim = records.takeLast(maxRecordsInMemory)
                records.clear()
                records.addAll(trim)
            }
        } catch (_: Exception) {
        }
    }

    private fun persistAllLocked() {
        try {
            val sb = StringBuilder()
            for (r in records) {
                sb.append(r.toJson().toString()).append('\n')
            }
            val tmp = File(logFile.parentFile, logFile.name + ".tmp")
            tmp.writeText(sb.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(logFile)) {
                logFile.writeText(sb.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    fun addOrUpdateSignal(record: SignalRecord) = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == record.id }
        if (idx >= 0) {
            records[idx] = record
        } else {
            records.add(record)
            if (records.size > maxRecordsInMemory) {
                records.removeAt(0)
            }
        }
        persistAllLocked()
    }

    fun hasRecentSignal(symbol: String, cooldownMs: Long = 8L * 3600L * 1000L): Boolean = synchronized(lock) {
        val now = System.currentTimeMillis()
        records.any { r ->
            if (r.symbol != symbol) false
            else if (r.status == "TRACKING" || r.status == "ACTIVE_USER") true
            else if (r.status == "EXPIRED") (now - r.createdAt) < 90L * 60L * 1000L
            else {
                val refTs = if (r.exitAt > 0L) r.exitAt else r.createdAt
                val cd = if (r.isFlush24hStrategy()) 12L * 3600L * 1000L else cooldownMs
                (now - refTs) < cd
            }
        }
    }

    fun getOpenForTracking(): List<SignalRecord> = synchronized(lock) {
        records.filter { it.status == "TRACKING" || it.status == "ACTIVE_USER" }.map { it.copy() }
    }

    fun getActiveUserTrades(): List<SignalRecord> = synchronized(lock) {
        records.filter { it.status == "ACTIVE_USER" }.reversed()
    }

    fun countFilledOrConfirmedLast24h(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val cutoff = nowMs - 24L * 3600L * 1000L
        records.count {
            it.createdAt >= cutoff &&
                it.status != "EXPIRED" &&
                (it.userEntered || it.makerFilled || it.status == "WIN" || it.status == "LOSS" || it.status == "CLOSED_MANUAL")
        }
    }

    fun countOpenTotal(): Int = synchronized(lock) {
        records.count { it.status == "TRACKING" || it.status == "ACTIVE_USER" }
    }

    fun countOpenRiskSlots(beSlotUnlockEnabled: Boolean): Int = synchronized(lock) {
        records.count {
            (it.status == "TRACKING" || it.status == "ACTIVE_USER") &&
                !(beSlotUnlockEnabled && it.isInBreakeven())
        }
    }

    fun countOpenBeUnlocked(): Int = synchronized(lock) {
        records.count {
            (it.status == "TRACKING" || it.status == "ACTIVE_USER") && it.isInBreakeven()
        }
    }

    fun countOpenRiskByEngine(engine: String, beSlotUnlockEnabled: Boolean): Int = synchronized(lock) {
        val canon = when (engine) {
            "S1_SHORT", "S1_4H_SQUEEZE" -> "S1_SHORT"
            "TURTLE_C4", "TURTLE_C4_LONG", "4H_TURTLE_C4" -> "TURTLE_C4"
            else -> engine
        }
        records.count {
            (it.status == "TRACKING" || it.status == "ACTIVE_USER") &&
                it.canonicalEngine() == canon &&
                !(beSlotUnlockEnabled && it.isInBreakeven())
        }
    }

    /** All open trades of one engine, break-even ones included (used by the "skip Spot" rule, same as the backtest). */
    fun countOpenByEngine(canonicalEngine: String): Int = synchronized(lock) {
        records.count { (it.status == "TRACKING" || it.status == "ACTIVE_USER") && it.canonicalEngine() == canonicalEngine }
    }

    fun countOpenByDirection(direction: String): Int = synchronized(lock) {
        records.count { (it.status == "TRACKING" || it.status == "ACTIVE_USER") && it.direction == direction }
    }

    private fun closedRecordsByExitTimeLocked(): List<SignalRecord> =
        records
            .filter { it.status == "WIN" || it.status == "LOSS" || it.status == "CLOSED_MANUAL" }
            .sortedWith(compareBy<SignalRecord>({ if (it.exitAt > 0L) it.exitAt else it.createdAt }, { it.createdAt }))

    fun getEngineLearningStates(): Map<String, EngineRiskState> = synchronized(lock) {
        val engines = listOf("S1_SHORT", "TURTLE_C4")
        val tradesMap = HashMap<String, Int>()
        val winsMap = HashMap<String, Int>()
        val lossesMap = HashMap<String, Int>()
        val consecMap = HashMap<String, Int>()
        val sumRMap = HashMap<String, Double>()
        val grossWMap = HashMap<String, Double>()
        val grossLMap = HashMap<String, Double>()

        for (e in engines) {
            tradesMap[e] = 0; winsMap[e] = 0; lossesMap[e] = 0; consecMap[e] = 0
            sumRMap[e] = 0.0; grossWMap[e] = 0.0; grossLMap[e] = 0.0
        }

        for (r in closedRecordsByExitTimeLocked()) {
            val canon = r.canonicalEngine()
            if (canon !in engines) continue
            val isWin = r.status == "WIN" || (r.status == "CLOSED_MANUAL" && r.pnlR > 0.0)
            tradesMap[canon] = (tradesMap[canon] ?: 0) + 1
            sumRMap[canon] = (sumRMap[canon] ?: 0.0) + r.pnlR
            if (isWin) {
                winsMap[canon] = (winsMap[canon] ?: 0) + 1
                grossWMap[canon] = (grossWMap[canon] ?: 0.0) + kotlin.math.abs(r.pnlR)
            } else {
                lossesMap[canon] = (lossesMap[canon] ?: 0) + 1
                grossLMap[canon] = (grossLMap[canon] ?: 0.0) + kotlin.math.abs(r.pnlR)
            }
            val refTs = if (r.exitAt > 0L) r.exitAt else r.createdAt
            if (refTs >= ddResetAt) {
                if (isWin) {
                    consecMap[canon] = 0
                } else if (r.pnlR <= -0.25) {
                    consecMap[canon] = (consecMap[canon] ?: 0) + 1
                }
            }
        }

        val out = LinkedHashMap<String, EngineRiskState>()
        for (e in engines) {
            val n = tradesMap[e] ?: 0
            val w = winsMap[e] ?: 0
            val l = lossesMap[e] ?: 0
            val gw = grossWMap[e] ?: 0.0
            val gl = grossLMap[e] ?: 0.0
            val pf = if (gl > 1e-6) gw / gl else if (gw > 0.0) 9.99 else 0.0
            val wr = if (n > 0) w * 100.0 / n else 0.0
            val cl = consecMap[e] ?: 0
            out[e] = EngineRiskState(
                engine = e,
                trades = n,
                wins = w,
                losses = l,
                consecLosses = cl,
                sumR = sumRMap[e] ?: 0.0,
                pf = pf,
                wr = wr,
                guard3SlActive = cl >= 3
            )
        }
        out
    }

    fun getEngineState(strategy: String): EngineRiskState {
        val canon = when (strategy) {
            "S1_SHORT", "S1_4H_SQUEEZE" -> "S1_SHORT"
            "TURTLE_C4", "TURTLE_C4_LONG", "4H_TURTLE_C4" -> "TURTLE_C4"
            else -> strategy
        }
        return getEngineLearningStates()[canon] ?: EngineRiskState(canon)
    }


    data class CoinMemoryPause(
        val symbol: String,
        val consecSl: Int,
        val expiresAt: Long,
        val daysLeft: Int
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("symbol", symbol)
            put("consecSl", consecSl)
            put("expiresAt", expiresAt)
            put("daysLeft", daysLeft)
        }
    }

    /**
     * Global Coin-Memory (v28.8): pauses a coin across engines when its last `maxConsecSl` (default 2)
     * closed trades within rolling `windowDays` (default 120d) all ended in SL (pnlR <= -0.25).
     * Automatically clears once the oldest loss in that streak ages past `windowDays` or user resets DD/3-SL shield.
     */
    fun getCoinMemoryPausedMap(
        settings: AppSettings,
        nowMs: Long = System.currentTimeMillis()
    ): Map<String, CoinMemoryPause> = synchronized(lock) {
        if (!settings.coinMemoryEnabled) return@synchronized emptyMap()
        val winDays = settings.coinMemoryWindowDays.coerceIn(30, 365)
        val needSl = settings.coinMemoryMaxConsecSl.coerceIn(2, 5)
        val winMs = winDays.toLong() * 86_400_000L
        val cutoff = maxOf(ddResetAt, nowMs - winMs)

        val bySym = HashMap<String, ArrayList<Pair<Long, Double>>>()
        for (r in records) {
            if (r.status != "WIN" && r.status != "LOSS" && r.status != "CLOSED_MANUAL") continue
            val refTs = if (r.exitAt > 0L) r.exitAt else r.createdAt
            if (refTs < cutoff) continue
            val normSym = r.symbol.trim().uppercase(Locale.US).replace("_", "")
            bySym.getOrPut(normSym) { ArrayList() }.add(Pair(refTs, r.pnlR))
        }

        val paused = LinkedHashMap<String, CoinMemoryPause>()
        for ((sym, list) in bySym) {
            if (list.size < needSl) continue
            list.sortBy { it.first }
            val tail = list.takeLast(needSl)
            if (tail.all { it.second <= -0.25 }) {
                val oldestStreakTs = tail.first().first
                val expiresAt = oldestStreakTs + winMs
                if (expiresAt > nowMs) {
                    val daysLeft = kotlin.math.ceil((expiresAt - nowMs).toDouble() / 86_400_000.0).toInt().coerceAtLeast(1)
                    paused[sym] = CoinMemoryPause(sym, needSl, expiresAt, daysLeft)
                }
            }
        }
        paused
    }

    fun isCoinBlockedByMemory(
        symbol: String,
        settings: AppSettings,
        nowMs: Long = System.currentTimeMillis()
    ): Boolean {
        if (!settings.coinMemoryEnabled) return false
        val norm = symbol.trim().uppercase(Locale.US).replace("_", "")
        return getCoinMemoryPausedMap(settings, nowMs).containsKey(norm)
    }

    fun getCoinMemoryPausedJson(
        settings: AppSettings,
        nowMs: Long = System.currentTimeMillis()
    ): JSONArray {
        val arr = JSONArray()
        val paused = getCoinMemoryPausedMap(settings, nowMs).values.sortedByDescending { it.daysLeft }
        for (p in paused) arr.put(p.toJson())
        return arr
    }

    fun getDdBrakeStatus(settings: AppSettings): DdBrakeStatus = synchronized(lock) {
        var peakR = 0.0
        var cumR = 0.0
        var peakPct = 0.0
        var cumPct = 0.0
        for (r in closedRecordsByExitTimeLocked()) {
            val refTs = if (r.exitAt > 0L) r.exitAt else r.createdAt
            if (refTs < ddResetAt) continue
            cumR += r.pnlR
            if (cumR > peakR) peakR = cumR
            cumPct += r.pnlR * RiskManager.baseRiskPct(r.strategy, settings) * (if (r.setupRiskMult > 0.0) r.setupRiskMult else 1.0)
            if (cumPct > peakPct) peakPct = cumPct
        }
        val curDdR = cumR - peakR

        val curMonth = getMonthlyProfitSummary()
        val liveEquityEst = (settings.depositUsdt + curMonth.currentMonthUserUsdt).coerceAtLeast(10.0)
        val peakEquityRef = maxOf(settings.hwmDepositUsdt, settings.depositUsdt, liveEquityEst)
        val ddPctEq = if (peakEquityRef > 0.0) ((peakEquityRef - liveEquityEst) / peakEquityRef) * 100.0 else 0.0
        val ddPctFromR = peakPct - cumPct
        val effectiveDdPct = maxOf(ddPctEq, ddPctFromR * 0.85)

        val (mult, lbl) = when {
            effectiveDdPct >= 25.0 -> Pair(0.50, "ГАЛЬМО ×0.50 (-${String.format(Locale.US, "%.0f", effectiveDdPct)}%)")
            effectiveDdPct >= 15.0 -> Pair(0.75, "ГАЛЬМО ×0.75 (-${String.format(Locale.US, "%.0f", effectiveDdPct)}%)")
            else -> Pair(1.00, "OK (1.0×)")
        }

        DdBrakeStatus(
            ddPctFromHwm = effectiveDdPct,
            ddRFromPeak = curDdR,
            brakeMult = mult,
            brakeLabel = lbl,
            alarm15RActive = curDdR <= -15.0
        )
    }

    /** Newest first; open trades are always included, however old they are. */
    fun getRecentSignals(limit: Int = 60): List<SignalRecord> = synchronized(lock) {
        val from = (records.size - limit).coerceAtLeast(0)
        val olderOpen = records.subList(0, from).filter { it.status == "TRACKING" || it.status == "ACTIVE_USER" }
        (olderOpen + records.subList(from, records.size)).reversed()
    }

    fun findById(id: String): SignalRecord? = synchronized(lock) {
        records.firstOrNull { it.id == id }?.copy()
    }

    fun markMakerFilled(id: String, fillPrice: Double): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.makerFilled) return cur.copy()
        val updated = cur.copy(
            makerFilled = true,
            makerFilledAt = System.currentTimeMillis(),
            makerEntryPrice = if (fillPrice > 0.0) fillPrice else cur.makerEntryPrice
        )
        records[idx] = updated
        persistAllLocked()
        updated.copy()
    }

    fun updateEntryTiming(
        id: String,
        status: String,
        label: String,
        score: Int,
        markAlertSent: Boolean = false
    ): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        val changed = cur.entryTimingStatus != status || cur.entryTimingLabel != label || (markAlertSent && !cur.entryAlertSent)
        if (!changed) return cur.copy()
        val updated = cur.copy(
            entryTimingStatus = status,
            entryTimingLabel = label,
            entryTimingScore = score.coerceIn(0, 100),
            entryAlertSent = cur.entryAlertSent || markAlertSent
        )
        records[idx] = updated
        // v28.12: the label contains the live price deviation, so saving every change rewrote the whole journal file
        // several times per second. Only a real state change goes to disk; the text is rebuilt after a restart.
        if (cur.entryTimingStatus != status || (markAlertSent && !cur.entryAlertSent)) persistAllLocked()
        updated.copy()
    }

    fun markUserEntry(signal: SignalRecord, actualEntryPrice: Double): SignalRecord = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == signal.id }
        val base = if (idx >= 0) records[idx] else signal
        val px = if (actualEntryPrice > 0.0) actualEntryPrice else base.makerEntryPrice
        val updated = base.copy(
            userEntered = true,
            userEntryPrice = px,
            userEnteredAt = System.currentTimeMillis(),
            makerFilled = true,
            makerFilledAt = if (base.makerFilledAt > 0L) base.makerFilledAt else System.currentTimeMillis(),
            status = "ACTIVE_USER",
            tradeAdvisory = "✅ У ПОЗИЦІЇ • Супровід активний",
            note = "User entered @ ${PriceFmt.fmt(px)}"
        )
        if (idx >= 0) records[idx] = updated else records.add(updated)
        persistAllLocked()
        updated.copy()
    }

    fun updateTradeAdvisory(
        id: String,
        advisory: String,
        markTp1Sent: Boolean = false,
        markTp2Sent: Boolean = false,
        markExitWarnSent: Boolean = false
    ): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        val updated = cur.copy(
            tradeAdvisory = advisory,
            tp1AlertSent = cur.tp1AlertSent || markTp1Sent,
            tp2AlertSent = cur.tp2AlertSent || markTp2Sent,
            exitWarnSent = cur.exitWarnSent || markExitWarnSent
        )
        records[idx] = updated
        persistAllLocked()
        updated.copy()
    }

    fun markPartialTpHit(id: String, step: Int, fillPrice: Double): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        val px = if (fillPrice > 0.0) fillPrice else if (step >= 2) cur.tp2Price else cur.tp1Price
        val baseEntry = if (cur.userEntryPrice > 0.0) cur.userEntryPrice else cur.makerEntryPrice
        val updated = if (step >= 2) {
            val newSl = if (cur.tp1Price > 0.0) cur.tp1Price else cur.breakevenPrice.takeIf { it > 0.0 } ?: baseEntry
            cur.copy(
                tp2HitRecorded = true,
                tp2HitPrice = px,
                tp2AlertSent = true,
                slMovedToBe = true,
                activeSlPrice = newSl,
                tradeAdvisory = "💎 TP2 зафіксовано • SL під TP1"
            )
        } else {
            val newSl = cur.breakevenPrice.takeIf { it > 0.0 } ?: baseEntry
            cur.copy(
                tp1HitRecorded = true,
                tp1HitPrice = px,
                tp1AlertSent = true,
                slMovedToBe = true,
                activeSlPrice = newSl,
                tradeAdvisory = "💰 TP1 зафіксовано • SL у БУ (слот вільний 🔓)"
            )
        }
        records[idx] = updated
        persistAllLocked()
        updated.copy()
    }

    fun updateTrailingSl(id: String, newSlPrice: Double, reasonLabel: String): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (!newSlPrice.isFinite() || newSlPrice <= 0.0) return null
        val isL = cur.direction == "LONG"
        val prevSl = cur.effectiveSlPrice()
        val improves = if (isL) newSlPrice > prevSl * 1.0005 else newSlPrice < prevSl * 0.9995
        if (!improves) return null

        val baseIn = if (cur.userEntryPrice > 0.0) cur.userEntryPrice else cur.makerEntryPrice
        val nowInBe = if (isL) newSlPrice >= baseIn else newSlPrice <= baseIn
        val fmtPx = PriceFmt.fmt(newSlPrice)
        val beUnlockTag = if (nowInBe) " • 🔓 Слот вільний" else ""
        val updated = cur.copy(
            activeSlPrice = newSlPrice,
            trailingSlActive = true,
            trailingSlReason = reasonLabel,
            trailingSlUpdatedAt = System.currentTimeMillis(),
            slMovedToBe = cur.slMovedToBe || nowInBe,
            tradeAdvisory = "📈 Трейлінг SL → $fmtPx ($reasonLabel$beUnlockTag)"
        )
        records[idx] = updated
        persistAllLocked()
        updated.copy()
    }

    fun markPyramidTriggered(id: String, addEntryPrice: Double): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.pyramidTriggered) return null
        val fmtPx = PriceFmt.fmt(addEntryPrice)
        val updated = cur.copy(
            pyramidTriggered = true,
            pyramidEntryPrice = addEntryPrice,
            pyramidTriggeredAt = System.currentTimeMillis(),
            tradeAdvisory = "🔥 ПІРАМІДА +0.5R @ $fmtPx • Докинь +50% під спільний трейл SL!"
        )
        records[idx] = updated
        persistAllLocked()
        updated.copy()
    }

    fun markPyramid2Triggered(id: String, addEntryPrice: Double): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (!cur.pyramidTriggered || cur.pyramid2Triggered) return null
        val fmtPx = PriceFmt.fmt(addEntryPrice)
        val updated = cur.copy(
            pyramid2Triggered = true,
            pyramid2EntryPrice = addEntryPrice,
            tradeAdvisory = "🚀 ПІРАМІДА 2 (+35%) @ $fmtPx • Трейл ≥+1R — докинь +35% під спільний SL!"
        )
        records[idx] = updated
        persistAllLocked()
        updated.copy()
    }

    /**
     * For manual user trades (userEntered == true), records that pyramid step 1 or 2 is ready
     * WITHOUT setting pyramidTriggered/pyramid2Triggered so journal PnL is never inflated unless
     * the user explicitly confirms they added size on the exchange.
     */
    fun markPyramidAlertSent(id: String, step: Int, suggestedPx: Double): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (step == 1 && (cur.pyramid1AlertSent || cur.pyramidTriggered)) return null
        if (step >= 2 && (!cur.pyramidTriggered || cur.pyramid2AlertSent || cur.pyramid2Triggered)) return null
        val fmtPx = PriceFmt.fmt(suggestedPx)
        val updated = if (step >= 2) {
            cur.copy(
                pyramid2AlertSent = true,
                tradeAdvisory = "🚀 ПІРАМІДА 2 (+35%) готова @ $fmtPx — додай на біржі й натисни «Підтвердити Пір2»"
            )
        } else {
            cur.copy(
                pyramid1AlertSent = true,
                tradeAdvisory = "🔥 ПІРАМІДА 1 (+50%) готова @ $fmtPx — додай на біржі й натисни «Підтвердити Пір1»"
            )
        }
        records[idx] = updated
        persistAllLocked()
        updated.copy()
    }

    fun exportToCsv(): String = synchronized(lock) {
        val df = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        val sb = StringBuilder()
        sb.append("\uFEFF")
        sb.append("ID,CreatedUTC,ExitUTC,Exchange,Symbol,Direction,Engine,Regime,Session,Status,UserEntered,MakerEntry,UserEntry,ExitPrice,InitialSL,ActiveSL,Pyramided,Leverage,RiskPct,RiskUSDT,PositionUSDT,MarginUSDT,FundingPct,PnLPct,PnLR,PnLUSDT,RiskReason,Note\n")
        fun esc(s: String): String = "\"" + s.replace("\"", "'").replace("\n", " ") + "\""
        fun f(v: Double, dec: Int = 4): String = String.format(Locale.US, "%.${dec}f", if (v.isFinite()) v else 0.0)

        for (r in records) {
            val cTime = if (r.createdAt > 0L) df.format(java.util.Date(r.createdAt)) else ""
            val eTime = if (r.exitAt > 0L) df.format(java.util.Date(r.exitAt)) else ""
            sb.append(esc(r.id)).append(',')
                .append(esc(cTime)).append(',')
                .append(esc(eTime)).append(',')
                .append(esc(ExchangeConfig.displayName(r.exchange))).append(',')
                .append(esc(r.symbol)).append(',')
                .append(esc(r.direction)).append(',')
                .append(esc(r.canonicalEngine())).append(',')
                .append(esc(r.marketRegime)).append(',')
                .append(esc(r.session)).append(',')
                .append(esc(r.status)).append(',')
                .append(if (r.userEntered) "YES" else "NO").append(',')
                .append(PriceFmt.fmt(r.makerEntryPrice)).append(',')
                .append(PriceFmt.fmt(r.userEntryPrice)).append(',')
                .append(PriceFmt.fmt(r.exitPrice)).append(',')
                .append(PriceFmt.fmt(r.slPrice)).append(',')
                .append(PriceFmt.fmt(r.effectiveSlPrice())).append(',')
                .append(if (r.pyramidTriggered) "YES" else "NO").append(',')
                .append(r.aiLeverage).append(',')
                .append(f(r.riskPct, 2)).append(',')
                .append(f(r.riskUsdt, 2)).append(',')
                .append(f(r.positionSizeUsdt, 2)).append(',')
                .append(f(r.marginUsdt, 2)).append(',')
                .append(f(r.accruedFundingPct, 3)).append(',')
                .append(f(r.pnlPct, 3)).append(',')
                .append(f(r.pnlR, 3)).append(',')
                .append(f(r.pnlUsdt, 2)).append(',')
                .append(esc(r.aiRiskReason)).append(',')
                .append(esc(r.note)).append('\n')
        }
        sb.toString()
    }

    fun getDailyLossState(
        depositUsdt: Double,
        limitR: Double,
        limitPct: Double,
        nowMs: Long = System.currentTimeMillis()
    ): DailyLossState = synchronized(lock) {
        val cutoff = maxOf(nowMs - 24L * 3600L * 1000L, dailyLossResetAt)
        var sumR = 0.0
        var sumUsdt = 0.0
        for (r in records) {
            if (r.status == "WIN" || r.status == "LOSS" || r.status == "CLOSED_MANUAL") {
                val ts = if (r.exitAt > 0L) r.exitAt else r.createdAt
                if (ts >= cutoff) {
                    sumR += r.pnlR
                    sumUsdt += r.pnlUsdt
                }
            }
        }
        val safeDep = depositUsdt.coerceAtLeast(10.0)
        val lossPct = if (sumUsdt < 0.0) (-sumUsdt / safeDep) * 100.0 else 0.0
        val hitR = sumR <= -limitR.coerceAtLeast(1.0)
        val hitPct = lossPct >= limitPct.coerceAtLeast(1.0)
        val active = hitR || hitPct
        val reason = when {
            hitR && hitPct -> "Збиток за 24h ${String.format(Locale.US, "%.1f", sumR)}R (-${String.format(Locale.US, "%.1f", lossPct)}%)"
            hitR -> "Досягнуто денний ліміт ${String.format(Locale.US, "%.1f", sumR)}R"
            hitPct -> "Досягнуто денний ліміт -${String.format(Locale.US, "%.1f", lossPct)}% депо"
            else -> ""
        }
        DailyLossState(active, sumR, sumUsdt, lossPct, reason)
    }

    private fun monthKeyUtc(tsMs: Long): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = tsMs }
        return String.format(Locale.US, "%04d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
    }

    private fun prevMonthKeyUtc(tsMs: Long): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = tsMs
            set(Calendar.DAY_OF_MONTH, 1)
            add(Calendar.MONTH, -1)
        }
        return String.format(Locale.US, "%04d-%02d", cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1)
    }

    fun getMonthlyProfitSummary(nowMs: Long = System.currentTimeMillis()): MonthlyProfitSummary = synchronized(lock) {
        val curKey = monthKeyUtc(nowMs)
        val prevKey = prevMonthKeyUtc(nowMs)
        var curUserUsdt = 0.0; var curUserCnt = 0; var curAllUsdt = 0.0
        var prevUserUsdt = 0.0; var prevUserCnt = 0

        for (r in records) {
            if (r.status != "WIN" && r.status != "LOSS" && r.status != "CLOSED_MANUAL") continue
            val ts = if (r.exitAt > 0L) r.exitAt else r.createdAt
            val mk = monthKeyUtc(ts)
            if (mk == curKey) {
                curAllUsdt += r.pnlUsdt
                if (r.userEntered) {
                    curUserUsdt += r.pnlUsdt
                    curUserCnt++
                }
            } else if (mk == prevKey && r.userEntered) {
                prevUserUsdt += r.pnlUsdt
                prevUserCnt++
            }
        }
        MonthlyProfitSummary(
            currentMonthKey = curKey,
            currentMonthUserUsdt = curUserUsdt,
            currentMonthUserTrades = curUserCnt,
            currentMonthAllUsdt = curAllUsdt,
            prevMonthKey = prevKey,
            prevMonthUserUsdt = prevUserUsdt,
            prevMonthUserTrades = prevUserCnt
        )
    }

    fun markOutcome(
        id: String,
        newStatus: String,
        exitPrice: Double,
        pnlPct: Double,
        pnlR: Double,
        markLearned: Boolean,
        note: String = "",
        pnlUsdt: Double = Double.NaN,
        accruedFundingPct: Double = 0.0
    ): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        val computedUsdt = when {
            !pnlUsdt.isNaN() && pnlUsdt.isFinite() -> pnlUsdt
            cur.riskUsdt > 0.0 -> cur.riskUsdt * pnlR
            cur.positionSizeUsdt > 0.0 -> cur.positionSizeUsdt * (pnlPct / 100.0)
            else -> 0.0
        }
        val updated = cur.copy(
            status = newStatus,
            exitPrice = exitPrice,
            exitAt = System.currentTimeMillis(),
            pnlPct = pnlPct,
            pnlR = pnlR,
            pnlUsdt = computedUsdt,
            accruedFundingPct = accruedFundingPct,
            learned = markLearned || cur.learned,
            note = if (note.isNotBlank()) note else cur.note
        )
        records[idx] = updated
        persistAllLocked()
        updated.copy()
    }

    fun applyExactFunding(id: String, settlements: List<Pair<Long, Double>>, priceAt: (Long) -> Double): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.fundingExact || (cur.status != "WIN" && cur.status != "LOSS" && cur.status != "CLOSED_MANUAL")) return cur.copy()
        val updated = cur.withExactFunding(settlements, priceAt)
        records[idx] = updated
        persistAllLocked()
        updated.copy()
    }

    /** Trades closed in the last week whose real funding could not be loaded yet. */
    fun closedWithEstimatedFunding(nowMs: Long = System.currentTimeMillis()): List<SignalRecord> = synchronized(lock) {
        records.filter { !it.fundingExact && it.exitAt > nowMs - 7L * 86_400_000L && (it.status == "WIN" || it.status == "LOSS") }.map { it.copy() }
    }

    fun recalculateOpenRiskPlans(settings: AppSettings) = synchronized(lock) {
        val ddBrake = getDdBrakeStatus(settings)
        val engStates = getEngineLearningStates()
        var changed = false
        for (i in records.indices) {
            val r = records[i]
            // v28.10: a position that is already open keeps the size it was opened with. Re-sizing it after every
            // closed trade (3-SL Guard, new deposit) falsified its USDT result and the monthly settlement.
            val alreadyOpen = (r.userEntered || r.makerFilled) && r.positionSizeUsdt > 0.0
            if ((r.status == "TRACKING" || r.status == "ACTIVE_USER") && !alreadyOpen) {
                val es = engStates[r.canonicalEngine()] ?: EngineRiskState(r.canonicalEngine())
                val plan = RiskManager.calculateForSignal(r, settings, ddBrake, es)
                records[i] = r.withRiskPlan(plan)
                changed = true
            }
        }
        if (changed) persistAllLocked()
    }

    fun importRecords(arr: JSONArray, merge: Boolean): List<SignalRecord> = synchronized(lock) {
        val existingIds = if (merge) records.map { it.id }.toHashSet() else HashSet()
        if (!merge) records.clear()
        val added = mutableListOf<SignalRecord>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rec = SignalRecord.fromJson(o)
            if (rec.id.isNotBlank() && !existingIds.contains(rec.id)) {
                records.add(rec)
                existingIds.add(rec.id)
                added.add(rec)
            }
        }
        // Imported trades used to be appended after newer ones and pushed the open ones out of the "last 50" list
        records.sortBy { it.createdAt }
        if (records.size > maxRecordsInMemory) {
            val trim = records.takeLast(maxRecordsInMemory)
            records.clear()
            records.addAll(trim)
        }
        persistAllLocked()
        added
    }

    fun size(): Int = synchronized(lock) { records.size }

    fun toJsonArray(): JSONArray = synchronized(lock) {
        val arr = JSONArray()
        for (r in records) arr.put(r.toJson())
        arr
    }

    fun getSummaryStats(settings: AppSettings): JSONObject = synchronized(lock) {
        var total = 0; var wins = 0; var losses = 0; var expired = 0
        var userTotal = 0; var userWins = 0
        var sumR = 0.0; var sumPnlUsdt = 0.0
        var openMarginUsdt = 0.0; var openRiskUsdt = 0.0
        var grossWinR = 0.0; var grossLossR = 0.0
        val equityArr = JSONArray()
        var runningR = 0.0
        val exWins = HashMap<String, Int>(); val exLosses = HashMap<String, Int>()
        val exSumR = HashMap<String, Double>(); val exGrossW = HashMap<String, Double>()
        val exGrossL = HashMap<String, Double>(); val exPnlUsdt = HashMap<String, Double>()

        for (r in records) {
            if (r.status == "TRACKING" || r.status == "ACTIVE_USER") {
                val remFrac = r.remainingWeightFrac()
                openMarginUsdt += r.marginUsdt * remFrac
                if (!r.isInBreakeven()) {
                    openRiskUsdt += r.riskUsdt * remFrac
                }
            } else if (r.status == "EXPIRED") {
                expired++
            }
        }
        // Traverse resolved trades strictly in chronological exit order for accurate equity curve & stats
        for (r in closedRecordsByExitTimeLocked()) {
            total++
            val isWin = r.status == "WIN" || (r.status == "CLOSED_MANUAL" && r.pnlR > 0.0)
            if (isWin) {
                wins++; grossWinR += kotlin.math.abs(r.pnlR)
            } else {
                losses++; grossLossR += kotlin.math.abs(r.pnlR)
            }
            sumR += r.pnlR
            sumPnlUsdt += r.pnlUsdt
            val exKey = ExchangeConfig.normalize(r.exchange)
            if (isWin) {
                exWins[exKey] = (exWins[exKey] ?: 0) + 1
                exGrossW[exKey] = (exGrossW[exKey] ?: 0.0) + kotlin.math.abs(r.pnlR)
            } else {
                exLosses[exKey] = (exLosses[exKey] ?: 0) + 1
                exGrossL[exKey] = (exGrossL[exKey] ?: 0.0) + kotlin.math.abs(r.pnlR)
            }
            exSumR[exKey] = (exSumR[exKey] ?: 0.0) + r.pnlR
            exPnlUsdt[exKey] = (exPnlUsdt[exKey] ?: 0.0) + r.pnlUsdt
            runningR += r.pnlR
            equityArr.put(runningR)
            if (r.userEntered) {
                userTotal++
                if (isWin) userWins++
            }
        }
        val wr = if (total > 0) (wins * 100.0 / total) else 0.0
        val userWr = if (userTotal > 0) (userWins * 100.0 / userTotal) else 0.0
        val pf = if (grossLossR > 1e-6) (grossWinR / grossLossR) else if (grossWinR > 0.0) 9.99 else 0.0
        val ddBrake = getDdBrakeStatus(settings)
        val engStates = getEngineLearningStates()

        val eqCompact = JSONArray()
        val eqStart = kotlin.math.max(0, equityArr.length() - 50)
        for (i in eqStart until equityArr.length()) {
            eqCompact.put(equityArr.optDouble(i, 0.0))
        }

        val engObj = JSONObject()
        for ((k, v) in engStates) {
            engObj.put(k, v.toJson())
        }

        JSONObject().apply {
            put("totalSignals", records.size)
            put("replayCapacity", maxRecordsInMemory)
            put("resolved", total)
            put("wins", wins)
            put("losses", losses)
            put("expired", expired)
            put("winrate", wr)
            put("profitFactor", pf)
            put("sumR", sumR)
            put("sumPnlUsdt", sumPnlUsdt)
            put("openMarginUsdt", openMarginUsdt)
            put("openRiskUsdt", openRiskUsdt)
            put("userTrades", userTotal)
            put("userWinrate", userWr)
            put("openTotal", countOpenTotal())
            put("openSlots", countOpenRiskSlots(settings.beSlotUnlockEnabled))
            put("openBeUnlocked", countOpenBeUnlocked())
            put("openLongs", countOpenByDirection("LONG"))
            put("openShorts", countOpenByDirection("SHORT"))
            put("dailyCount24h", countFilledOrConfirmedLast24h())
            put("ddBrake", ddBrake.toJson(settings.ddBrakeEnabled))
            put("currentDdR", ddBrake.ddRFromPeak)
            put("alarm15RActive", ddBrake.alarm15RActive)
            put("engineStats", engObj)
            val exStatsObj = JSONObject()
            for (exCode in listOf(ExchangeConfig.MEXC, ExchangeConfig.BYBIT, ExchangeConfig.BINANCE)) {
                val w = exWins[exCode] ?: 0; val l = exLosses[exCode] ?: 0; val t = w + l
                val gw = exGrossW[exCode] ?: 0.0; val gl = exGrossL[exCode] ?: 0.0
                val epf = if (gl > 1e-6) gw / gl else if (gw > 0.0) 9.99 else 0.0
                exStatsObj.put(exCode, JSONObject().apply {
                    put("wins", w); put("losses", l); put("total", t)
                    put("wr", if (t > 0) (w * 100.0 / t) else 0.0)
                    put("pf", epf)
                    put("sumR", exSumR[exCode] ?: 0.0)
                    put("pnlUsdt", exPnlUsdt[exCode] ?: 0.0)
                })
            }
            put("exchangeStats", exStatsObj)
            put("equityCurve", eqCompact)
            put("logFilePath", logFile.absolutePath)
            put("logFileKb", (logFile.length() / 1024.0))
        }
    }
}
