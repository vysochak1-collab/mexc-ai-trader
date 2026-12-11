package com.mexcai.trader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class SignalJournal(context: Context) {
    private val aiDir = File(context.filesDir, "ai").apply { mkdirs() }
    val logFile = File(aiDir, "ai_experience_log.jsonl")
    private val metaFile = File(aiDir, "journal_meta.json")

    private val lock = Any()
    private val records = ArrayList<SignalRecord>()
    private val maxRecordsInMemory = 25_000 // Expanded Replay Buffer for android:largeHeap="true"
    private var ddShieldResetAt: Long = 0L

    init {
        loadMeta()
        loadFromDisk()
    }

    private fun loadMeta() = synchronized(lock) {
        if (!metaFile.exists()) return
        try {
            val o = JSONObject(metaFile.readText())
            ddShieldResetAt = o.optLong("ddShieldResetAt", 0L)
        } catch (_: Exception) {
        }
    }

    private fun saveMetaLocked() {
        try {
            val o = JSONObject().put("ddShieldResetAt", ddShieldResetAt)
            metaFile.writeText(o.toString())
        } catch (_: Exception) {
        }
    }

    fun resetDrawdownShield(): Long = synchronized(lock) {
        ddShieldResetAt = System.currentTimeMillis()
        saveMetaLocked()
        ddShieldResetAt
    }

    /**
     * Clears signal journal & resets DD Shield / 24h counters WITHOUT wiping Telegram, Deposit, GitHub settings or AI weights!
     */
    fun clearJournalPreserveAi(): Int = synchronized(lock) {
        val removed = records.size
        records.clear()
        ddShieldResetAt = System.currentTimeMillis()
        saveMetaLocked()
        persistAllLocked()
        removed
    }

    private fun loadFromDisk() = synchronized(lock) {
        records.clear()
        if (!logFile.exists()) return
        try {
            logFile.forEachLine { line ->
                val trimmed = line.trim()
                if (trimmed.isNotEmpty()) {
                    try {
                        records.add(SignalRecord.fromJson(JSONObject(trimmed)))
                    } catch (_: Exception) {
                    }
                }
            }
            while (records.size > maxRecordsInMemory) {
                records.removeAt(0)
            }
        } catch (_: Exception) {
        }
    }

    private fun persistAllLocked() {
        try {
            val tmp = File(aiDir, "ai_experience_log.jsonl.tmp")
            tmp.bufferedWriter().use { w ->
                for (r in records) {
                    w.write(r.toJson().toString())
                    w.newLine()
                }
            }
            if (!tmp.renameTo(logFile)) {
                tmp.copyTo(logFile, overwrite = true)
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

    fun hasRecentSignal(symbol: String, cooldownMs: Long = 3L * 3600L * 1000L): Boolean = synchronized(lock) {
        val now = System.currentTimeMillis()
        records.any {
            it.symbol == symbol &&
                (it.status == "TRACKING" || it.status == "ACTIVE_USER" ||
                    (it.status != "EXPIRED" && now - it.createdAt < cooldownMs))
        }
    }

    fun getOpenForTracking(): List<SignalRecord> = synchronized(lock) {
        records.filter { it.status == "TRACKING" || it.status == "ACTIVE_USER" }.map { it.copy() }
    }

    fun getActiveUserTrades(): List<SignalRecord> = synchronized(lock) {
        records.filter { it.status == "ACTIVE_USER" }.reversed()
    }

    fun getResolvedForGbdtTraining(limit: Int = 4000): List<SignalRecord> = synchronized(lock) {
        records.filter { it.status == "WIN" || it.status == "LOSS" || it.status == "CLOSED_MANUAL" }
            .takeLast(limit)
            .map { it.copy() }
    }

    /**
     * Smart Daily Cap (v25.1): counts ONLY filled (Maker Fill) or user-confirmed signals in the last 24h.
     * Unfilled TRACKING and EXPIRED signals do NOT waste your daily quota!
     */
    fun countFilledOrConfirmedLast24h(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val cutoff = nowMs - 24L * 3600L * 1000L
        records.count {
            it.createdAt >= cutoff &&
                it.status != "EXPIRED" &&
                (it.userEntered || it.makerFilled || it.status == "WIN" || it.status == "LOSS" || it.status == "CLOSED_MANUAL")
        }
    }

    fun countSniperBypassLast24h(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val cutoff = nowMs - 24L * 3600L * 1000L
        records.count { it.createdAt >= cutoff && it.sniperBypass && it.status != "EXPIRED" }
    }

    fun countSignalsLast24h(nowMs: Long = System.currentTimeMillis()): Int = countFilledOrConfirmedLast24h(nowMs)

    fun countOpenSlots(): Int = synchronized(lock) {
        records.count { it.status == "TRACKING" || it.status == "ACTIVE_USER" }
    }

    fun countOpenByDirection(direction: String): Int = synchronized(lock) {
        records.count { (it.status == "TRACKING" || it.status == "ACTIVE_USER") && it.direction == direction }
    }

    fun sumOpenBtcBetaByDirection(direction: String): Double = synchronized(lock) {
        records
            .filter { (it.status == "TRACKING" || it.status == "ACTIVE_USER") && it.direction == direction }
            .sumOf { it.btcPortfolioExposure() }
    }

    /**
     * Refined Drawdown Shield (v25.1):
     * - Respects manual reset timestamp (ddShieldResetAt)
     * - Ignores tiny scratch manual exits (pnlR > -0.25) when counting consecutive stop-outs
     */
    /**
     * Hybrid-Aware Drawdown Shield (v25.2):
     * - Respects manual reset timestamp (ddShieldResetAt) & ignores tiny scratch exits (pnlR > -0.25)
     * - Separates P_S86 short-TP losses (3L trigger) from S2 Hybrid 1:3/1:4 swing losses (6L trigger)
     * - Uses -4.5R rolling drawdown cap when swing trades are present (-3.5R for pure P_S86)
     */
    fun getDrawdownShieldState(): Triple<Boolean, Double, Int> = synchronized(lock) {
        val closed = records.filter {
            (it.status == "WIN" || it.status == "LOSS" || it.status == "CLOSED_MANUAL") &&
                (it.exitAt >= ddShieldResetAt || (it.exitAt == 0L && it.createdAt >= ddShieldResetAt))
        }
        val window = closed.takeLast(15)
        var peakR = 0.0
        var cumR = 0.0
        var consShortTpLosses = 0
        var consSwingLosses = 0
        var hasSwing = false
        for (r in window) {
            val isSwing = r.targetRr >= 1.5
            if (isSwing) hasSwing = true
            cumR += r.pnlR
            if (cumR > peakR) peakR = cumR
            val isWin = r.status == "WIN" || (r.status == "CLOSED_MANUAL" && r.pnlPct > 0.0)
            val isMeaningfulLoss = !isWin && (r.pnlR <= -0.25 || r.status == "LOSS")
            if (isWin) {
                consShortTpLosses = 0
                consSwingLosses = 0
            } else if (isMeaningfulLoss) {
                if (isSwing) {
                    consSwingLosses++
                } else {
                    consShortTpLosses++
                }
            }
        }
        val currentDdR = cumR - peakR
        val ddLimitR = if (hasSwing) -4.5 else -3.5
        val active = currentDdR <= ddLimitR || consShortTpLosses >= 3 || consSwingLosses >= 6
        val reportLosses = if (consSwingLosses >= 6) consSwingLosses else consShortTpLosses
        Triple(active, currentDdR, reportLosses)
    }

    fun getRecentSignals(limit: Int = 60): List<SignalRecord> = synchronized(lock) {
        records.takeLast(limit).reversed()
    }

    fun findById(id: String): SignalRecord? = synchronized(lock) {
        records.firstOrNull { it.id == id }?.copy()
    }

    fun markMakerFilled(id: String, fillPrice: Double): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.makerFilled || (cur.status != "TRACKING" && cur.status != "ACTIVE_USER")) return cur
        val updated = cur.copy(
            makerFilled = true,
            makerFilledAt = System.currentTimeMillis(),
            note = if (cur.note.isBlank()) "Strict Maker Filled @ $fillPrice" else cur.note
        )
        records[idx] = updated
        persistAllLocked()
        updated
    }

    fun markUserEntry(signal: SignalRecord, actualEntryPrice: Double): SignalRecord = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == signal.id }
        val updated = signal.copy(
            status = "ACTIVE_USER",
            makerFilled = true,
            makerFilledAt = if (signal.makerFilledAt > 0L) signal.makerFilledAt else System.currentTimeMillis(),
            userEntered = true,
            userEntryPrice = if (actualEntryPrice > 0.0) actualEntryPrice else signal.entryPrice,
            userEnteredAt = System.currentTimeMillis(),
            note = "User Confirmed Entry (${signal.strategy} | ${signal.session})"
        )
        if (idx >= 0) {
            records[idx] = updated
        } else {
            records.add(updated)
        }
        persistAllLocked()
        updated
    }


    fun updateTradeAdvisory(
        id: String,
        advisory: String,
        markTp1Sent: Boolean = false,
        markExitWarnSent: Boolean = false
    ): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.tradeAdvisory == advisory &&
            (!markTp1Sent || cur.tp1AlertSent) &&
            (!markExitWarnSent || cur.exitWarnSent)
        ) {
            return cur
        }
        val updated = cur.copy(
            tradeAdvisory = advisory,
            tp1AlertSent = cur.tp1AlertSent || markTp1Sent,
            exitWarnSent = cur.exitWarnSent || markExitWarnSent
        )
        records[idx] = updated
        persistAllLocked()
        updated
    }

    fun markOutcome(
        id: String,
        newStatus: String,
        exitPrice: Double,
        pnlPct: Double,
        pnlR: Double,
        markLearned: Boolean,
        note: String = "",
        pnlUsdt: Double = Double.NaN
    ): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.status == "WIN" || cur.status == "LOSS" || cur.status == "EXPIRED" || cur.status == "CLOSED_MANUAL") {
            return null
        }
        val updated = cur.copy(
            status = newStatus,
            exitPrice = exitPrice,
            exitAt = System.currentTimeMillis(),
            pnlPct = pnlPct,
            pnlR = pnlR,
            pnlUsdt = if (pnlUsdt.isFinite()) pnlUsdt else (if (cur.riskUsdt > 0.0) cur.riskUsdt * pnlR else 0.0),
            learned = markLearned || cur.learned,
            note = if (note.isNotBlank()) note else cur.note
        )
        records[idx] = updated
        persistAllLocked()
        updated
    }


    fun recalculateOpenRiskPlans(settings: AppSettings) = synchronized(lock) {
        val (ddActive, _, _) = getDrawdownShieldState()
        val openCnt = countOpenSlots()
        var changed = false
        for (i in records.indices) {
            val r = records[i]
            if (r.status == "TRACKING" || r.status == "ACTIVE_USER") {
                val plan = RiskManager.calculateForSignal(r, settings, ddActive, openCnt)
                records[i] = r.withRiskPlan(plan)
                changed = true
            }
        }
        if (changed) persistAllLocked()
    }

    fun importRecords(arr: JSONArray, merge: Boolean): List<SignalRecord> = synchronized(lock) {
        val newlyAdded = ArrayList<SignalRecord>()
        if (!merge) {
            records.clear()
        }
        val existingIds = records.map { it.id }.toHashSet()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rec = SignalRecord.fromJson(obj)
            if (rec.id.isNotBlank() && !existingIds.contains(rec.id)) {
                records.add(rec)
                existingIds.add(rec.id)
                newlyAdded.add(rec)
            }
        }
        while (records.size > maxRecordsInMemory) records.removeAt(0)
        persistAllLocked()
        newlyAdded
    }

    fun toJsonArray(): JSONArray = synchronized(lock) {
        val arr = JSONArray()
        for (r in records) arr.put(r.toJson())
        arr
    }

    fun getSummaryStats(): JSONObject = synchronized(lock) {
        var total = 0
        var wins = 0
        var losses = 0
        var expired = 0
        var userTotal = 0
        var userWins = 0
        var sumR = 0.0
        var sumPnlUsdt = 0.0
        var openMarginUsdt = 0.0
        var openRiskUsdt = 0.0
        var grossWinR = 0.0
        var grossLossR = 0.0
        val equityArr = JSONArray()
        var runningR = 0.0

        for (r in records) {
            if (r.status == "TRACKING" || r.status == "ACTIVE_USER") {
                openMarginUsdt += r.marginUsdt
                openRiskUsdt += r.riskUsdt
            } else if (r.status == "EXPIRED") {
                expired++
            } else if (r.status == "WIN" || r.status == "LOSS" || r.status == "CLOSED_MANUAL") {
                total++
                val isWin = r.status == "WIN" || (r.status == "CLOSED_MANUAL" && r.pnlPct > 0.0)
                if (isWin) {
                    wins++
                    grossWinR += kotlin.math.abs(r.pnlR)
                } else {
                    losses++
                    grossLossR += kotlin.math.abs(r.pnlR)
                }
                sumR += r.pnlR
                sumPnlUsdt += r.pnlUsdt
                runningR += r.pnlR
                equityArr.put(runningR)
                if (r.userEntered) {
                    userTotal++
                    if (isWin) userWins++
                }
            }
        }
        val wr = if (total > 0) (wins * 100.0 / total) else 0.0
        val userWr = if (userTotal > 0) (userWins * 100.0 / userTotal) else 0.0
        val pf = if (grossLossR > 1e-6) (grossWinR / grossLossR) else if (grossWinR > 0.0) 9.99 else 0.0
        val (ddActive, ddR, consLoss) = getDrawdownShieldState()

        val eqCompact = JSONArray()
        val eqStart = kotlin.math.max(0, equityArr.length() - 40)
        for (i in eqStart until equityArr.length()) {
            eqCompact.put(equityArr.optDouble(i, 0.0))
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
            put("openSlots", countOpenSlots())
            put("openLongs", countOpenByDirection("LONG"))
            put("openShorts", countOpenByDirection("SHORT"))
            put("openLongBeta", sumOpenBtcBetaByDirection("LONG"))
            put("openShortBeta", sumOpenBtcBetaByDirection("SHORT"))
            put("dailyCount24h", countFilledOrConfirmedLast24h())
            put("sniperBypass24h", countSniperBypassLast24h())
            put("ddShieldActive", ddActive)
            put("currentDdR", ddR)
            put("consecutiveLosses", consLoss)
            put("equityCurve", eqCompact)
            put("logFilePath", logFile.absolutePath)
            put("logFileKb", (logFile.length() / 1024.0))
        }
    }
}
