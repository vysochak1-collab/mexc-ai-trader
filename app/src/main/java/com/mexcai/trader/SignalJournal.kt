package com.mexcai.trader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class SignalJournal(context: Context) {
    private val aiDir = File(context.filesDir, "ai").apply { mkdirs() }
    val logFile = File(aiDir, "ai_experience_log.jsonl")

    private val lock = Any()
    private val records = ArrayList<SignalRecord>()

    init {
        loadFromDisk()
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
            tmp.renameTo(logFile)
        } catch (_: Exception) {
        }
    }

    fun addOrUpdateSignal(record: SignalRecord) = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == record.id }
        if (idx >= 0) {
            records[idx] = record
        } else {
            records.add(record)
            if (records.size > 5000) {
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

    fun countSignalsLast24h(nowMs: Long = System.currentTimeMillis()): Int = synchronized(lock) {
        val cutoff = nowMs - 24L * 3600L * 1000L
        records.count { it.createdAt >= cutoff && it.status != "EXPIRED" }
    }

    fun countOpenSlots(): Int = synchronized(lock) {
        records.count { it.status == "TRACKING" || it.status == "ACTIVE_USER" }
    }

    fun countOpenByDirection(direction: String): Int = synchronized(lock) {
        records.count { (it.status == "TRACKING" || it.status == "ACTIVE_USER") && it.direction == direction }
    }

    /**
     * Drawdown Shield state (v22.0 core): activates if recent realized drawdown <= -3.5R or >= 3 consecutive losses.
     */
    fun getDrawdownShieldState(): Triple<Boolean, Double, Int> = synchronized(lock) {
        val closed = records.filter { it.status == "WIN" || it.status == "LOSS" || it.status == "CLOSED_MANUAL" }
        var peakR = 0.0
        var cumR = 0.0
        var consecutiveLosses = 0
        for (r in closed.takeLast(15)) {
            cumR += r.pnlR
            if (cumR > peakR) peakR = cumR
            val isWin = r.status == "WIN" || (r.status == "CLOSED_MANUAL" && r.pnlPct > 0.0)
            consecutiveLosses = if (isWin) 0 else consecutiveLosses + 1
        }
        val currentDdR = cumR - peakR
        val active = currentDdR <= -3.5 || consecutiveLosses >= 3
        Triple(active, currentDdR, consecutiveLosses)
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

    /**
     * Atomically resolves a signal; returns null if already resolved (prevents double-close / double-learning).
     */
    fun markOutcome(
        id: String,
        newStatus: String,
        exitPrice: Double,
        pnlPct: Double,
        pnlR: Double,
        markLearned: Boolean,
        note: String = ""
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
            learned = markLearned || cur.learned,
            note = if (note.isNotBlank()) note else cur.note
        )
        records[idx] = updated
        persistAllLocked()
        updated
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
        while (records.size > 5000) records.removeAt(0)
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
        var grossWinR = 0.0
        var grossLossR = 0.0
        val equityArr = JSONArray()
        var runningR = 0.0

        for (r in records) {
            if (r.status == "EXPIRED") {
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

        // Keep last 40 points of equity curve for compact sparkline
        val eqCompact = JSONArray()
        val eqStart = kotlin.math.max(0, equityArr.length() - 40)
        for (i in eqStart until equityArr.length()) {
            eqCompact.put(equityArr.optDouble(i, 0.0))
        }

        JSONObject().apply {
            put("totalSignals", records.size)
            put("resolved", total)
            put("wins", wins)
            put("losses", losses)
            put("expired", expired)
            put("winrate", wr)
            put("profitFactor", pf)
            put("sumR", sumR)
            put("userTrades", userTotal)
            put("userWinrate", userWr)
            put("openSlots", countOpenSlots())
            put("openLongs", countOpenByDirection("LONG"))
            put("openShorts", countOpenByDirection("SHORT"))
            put("dailyCount24h", countSignalsLast24h())
            put("ddShieldActive", ddActive)
            put("currentDdR", ddR)
            put("consecutiveLosses", consLoss)
            put("equityCurve", eqCompact)
            put("logFilePath", logFile.absolutePath)
            put("logFileKb", (logFile.length() / 1024.0))
        }
    }
}
