package com.mexcai.trader

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

data class DailyLossState(
    val active: Boolean,
    val sumR24h: Double,
    val pnlUsdt24h: Double,
    val trades24h: Int
) {
    fun toJson(settings: AppSettings): JSONObject = JSONObject().apply {
        put("enabled", settings.dailyLossCapEnabled)
        put("active", active && settings.dailyLossCapEnabled)
        put("sumR24h", sumR24h)
        put("pnlUsdt24h", pnlUsdt24h)
        put("trades24h", trades24h)
        put("capR", settings.dailyLossCapR)
        put("capPct", settings.dailyLossCapPct)
    }
}

data class WeeklyProfitSummary(
    val currentWeekKey: String,
    val currentWeekUserUsdt: Double,
    val currentWeekUserTrades: Int,
    val currentWeekAllUsdt: Double,
    val prevWeekKey: String,
    val prevWeekUserUsdt: Double,
    val prevWeekUserTrades: Int
) {
    fun toJson(settings: AppSettings): JSONObject = JSONObject().apply {
        put("enabled", settings.weeklyAutoCompoundEnabled)
        put("sharePct", settings.weeklyCompoundSharePct)
        put("currentWeekKey", currentWeekKey)
        put("currentWeekUserUsdt", currentWeekUserUsdt)
        put("currentWeekUserTrades", currentWeekUserTrades)
        put("currentWeekAllUsdt", currentWeekAllUsdt)
        put("prevWeekKey", prevWeekKey)
        put("prevWeekUserUsdt", prevWeekUserUsdt)
        put("prevWeekUserTrades", prevWeekUserTrades)
        put("lastAddedWeekKey", settings.lastWeeklyCompoundKey)
        put("lastAddedUsdt", settings.lastWeeklyAddedUsdt)
        put("lastCompoundAt", settings.lastWeeklyCompoundAt)
    }
}

class SignalJournal(context: Context) {
    private val aiDir = File(context.filesDir, "ai").apply { mkdirs() }
    val logFile = File(aiDir, "ai_experience_log.jsonl")
    private val metaFile = File(aiDir, "journal_meta.json")

    private val lock = Any()
    private val records = ArrayList<SignalRecord>()
    private val maxRecordsInMemory = 25_000 // Expanded Replay Buffer for android:largeHeap="true"
    private var ddShieldResetAt: Long = 0L
    private var dailyLossResetAt: Long = 0L

    init {
        loadMeta()
        loadFromDisk()
        purgeInvalidLegacyTracking()
    }

    private fun purgeInvalidLegacyTracking() = synchronized(lock) {
        val before = records.size
        records.removeAll { r ->
            r.status == "TRACKING" && !r.userEntered && r.targetRr > 0.0 && r.targetRr < 0.98 && r.marketRegime != "STORM_PANIC"
        }
        if (records.size != before) {
            persistAllLocked()
        }
    }

    private fun loadMeta() = synchronized(lock) {
        if (!metaFile.exists()) return
        try {
            val o = JSONObject(metaFile.readText())
            ddShieldResetAt = o.optLong("ddShieldResetAt", 0L)
            dailyLossResetAt = o.optLong("dailyLossResetAt", 0L)
        } catch (_: Exception) {
        }
    }

    private fun saveMetaLocked() {
        try {
            val o = JSONObject().put("ddShieldResetAt", ddShieldResetAt).put("dailyLossResetAt", dailyLossResetAt)
            metaFile.writeText(o.toString())
        } catch (_: Exception) {
        }
    }

    fun resetDrawdownShield(): Long = synchronized(lock) {
        ddShieldResetAt = System.currentTimeMillis()
        dailyLossResetAt = ddShieldResetAt
        saveMetaLocked()
        ddShieldResetAt
    }

    fun resetDailyLossCap(): Long = synchronized(lock) {
        dailyLossResetAt = System.currentTimeMillis()
        saveMetaLocked()
        dailyLossResetAt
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

    fun hasRecentSignal(symbol: String, cooldownMs: Long = 8L * 3600L * 1000L): Boolean = synchronized(lock) {
        val now = System.currentTimeMillis()
        records.any {
            val refTs = if (it.exitAt > 0L) it.exitAt else it.createdAt
            it.symbol == symbol &&
                (it.status == "TRACKING" || it.status == "ACTIVE_USER" ||
                    (it.status != "EXPIRED" && now - refTs < cooldownMs))
        }
    }

    /**
     * v26.9 Entry Guard:
     * 1) 12h same-direction cooldown after a LOSS on the same symbol
     * 2) 90m anti-chase after EXPIRED (blocks worse price than expired Maker)
     * 3) Portfolio BTC-Correlation Lock (blocks opposing high-BTC-corr >= 0.65 trade)
     */
    fun checkV269EntryBlockReason(cand: SignalRecord, nowMs: Long = System.currentTimeMillis()): String? {
        if (cand.isOpenTrailStrategy()) return null
        synchronized(lock) {
            val lossCdMs = 12L * 3600L * 1000L
            val expChaseMs = 90L * 60L * 1000L
            val isL = cand.direction == "LONG"

            for (r in records) {
                val refTs = if (r.exitAt > 0L) r.exitAt else r.createdAt
                if (r.symbol == cand.symbol && r.direction == cand.direction) {
                    if (r.status == "LOSS" && (nowMs - refTs) < lossCdMs) {
                        return "Кулдаун 12h після стопу по ${cand.symbol} (${cand.direction})"
                    }
                    if (r.status == "EXPIRED" && (nowMs - refTs) < expChaseMs && r.makerEntryPrice > 0.0 && cand.makerEntryPrice > 0.0) {
                        val chasing = if (isL) cand.makerEntryPrice > r.makerEntryPrice * 1.001 else cand.makerEntryPrice < r.makerEntryPrice * 0.999
                        if (chasing) {
                            return "Анти-погоня після EXPIRED (${cand.symbol} гірше минулого Maker)"
                        }
                    }
                }
                if ((r.status == "ACTIVE_USER" || (r.status == "TRACKING" && r.makerFilled)) && r.direction != cand.direction) {
                    if (r.effectiveBtcCorr() >= 0.65 && cand.effectiveBtcCorr() >= 0.65) {
                        return "BTC-лок портфеля: уже відкрито ${r.symbol} (${r.direction}, r=${String.format(Locale.US, "%.2f", r.effectiveBtcCorr())})"
                    }
                }
            }
            return null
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
        if (cur.status != "TRACKING" || cur.userEntered) return null
        if (cur.entryTimingStatus == status && cur.entryTimingLabel == label && (!markAlertSent || cur.entryAlertSent)) {
            return cur
        }
        val updated = cur.copy(
            entryTimingStatus = status,
            entryTimingLabel = label,
            entryTimingScore = score.coerceIn(0, 100),
            entryAlertSent = cur.entryAlertSent || markAlertSent
        )
        records[idx] = updated
        persistAllLocked()
        updated
    }

    fun markUserEntry(signal: SignalRecord, actualEntryPrice: Double): SignalRecord = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == signal.id }
        val realEntry = if (actualEntryPrice.isFinite() && actualEntryPrice > 0.0) actualEntryPrice else signal.entryPrice
        val beBuf = (2.2 * ExchangeConfig.makerFeeFrac(signal.exchange)) + 0.0005
        val recalcBe = if (signal.tp1Price > 0.0 && realEntry > 0.0) {
            if (signal.direction == "LONG") realEntry * (1.0 + beBuf) else realEntry * (1.0 - beBuf)
        } else signal.breakevenPrice
        val nowMs = System.currentTimeMillis()
        val updated = signal.copy(
            status = "ACTIVE_USER",
            makerFilled = true,
            makerFilledAt = if (signal.makerFilledAt > 0L) signal.makerFilledAt else nowMs,
            userEntered = true,
            userEntryPrice = realEntry,
            userEnteredAt = nowMs,
            breakevenPrice = recalcBe,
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
        markTp2Sent: Boolean = false,
        markExitWarnSent: Boolean = false
    ): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.tradeAdvisory == advisory &&
            (!markTp1Sent || cur.tp1AlertSent) &&
            (!markTp2Sent || cur.tp2AlertSent) &&
            (!markExitWarnSent || cur.exitWarnSent)
        ) {
            return cur
        }
        val updated = cur.copy(
            tradeAdvisory = advisory,
            tp1AlertSent = cur.tp1AlertSent || markTp1Sent,
            tp2AlertSent = cur.tp2AlertSent || markTp2Sent,
            exitWarnSent = cur.exitWarnSent || markExitWarnSent
        )
        records[idx] = updated
        persistAllLocked()
        updated
    }

    fun markPartialTpHit(id: String, step: Int, fillPrice: Double): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.status != "TRACKING" && cur.status != "ACTIVE_USER") return null

        val baseEntry = if (cur.userEntryPrice > 0.0) cur.userEntryPrice else cur.makerEntryPrice
        val bePx = if (cur.breakevenPrice > 0.0) cur.breakevenPrice else baseEntry
        val updated = if (step >= 2 && cur.tp2Price > 0.0) {
            val fill2 = if (fillPrice > 0.0) fillPrice else cur.tp2Price
            val fill1 = if (cur.tp1FillPrice > 0.0) cur.tp1FillPrice else cur.tp1Price
            val newSl = if (cur.tp1Price > 0.0) cur.tp1Price else bePx
            cur.copy(
                status = "ACTIVE_USER",
                userEntered = true,
                userEntryPrice = if (cur.userEntryPrice > 0.0) cur.userEntryPrice else baseEntry,
                userEnteredAt = if (cur.userEnteredAt > 0L) cur.userEnteredAt else System.currentTimeMillis(),
                makerFilled = true,
                tp1HitRecorded = cur.tp1Price > 0.0,
                tp1FillPrice = fill1,
                tp1AlertSent = true,
                tp2HitRecorded = true,
                tp2FillPrice = fill2,
                tp2AlertSent = true,
                slMovedToBe = true,
                activeSlPrice = newSl,
                tradeAdvisory = "💎 TP2 зафіксовано • SL під TP1",
                note = "Partial TP2 Recorded @ $fill2"
            )
        } else {
            val fill1 = if (fillPrice > 0.0) fillPrice else if (cur.tp1Price > 0.0) cur.tp1Price else baseEntry
            cur.copy(
                status = "ACTIVE_USER",
                userEntered = true,
                userEntryPrice = if (cur.userEntryPrice > 0.0) cur.userEntryPrice else baseEntry,
                userEnteredAt = if (cur.userEnteredAt > 0L) cur.userEnteredAt else System.currentTimeMillis(),
                makerFilled = true,
                tp1HitRecorded = cur.tp1Price > 0.0,
                tp1FillPrice = fill1,
                tp1AlertSent = true,
                slMovedToBe = true,
                activeSlPrice = bePx,
                tradeAdvisory = "💰 TP1 зафіксовано • SL→БУ",
                note = "Partial TP1 Recorded @ $fill1 (SL->BE)"
            )
        }
        records[idx] = updated
        persistAllLocked()
        updated
    }

    /**
     * Auto-records structural TP1 (-> SL to BE) and TP2 (-> SL under TP1) for background TRACKING
     * signals ONLY (never flips userEntered=true), so auto-eval Journal PF & AI learning match v25.9 reality!
     */
    fun markAutoPartialTpHit(id: String, step: Int, fillPrice: Double): SignalRecord? = synchronized(lock) {
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.status != "TRACKING" || cur.userEntered) return null

        val baseEntry = if (cur.makerEntryPrice > 0.0) cur.makerEntryPrice else cur.entryPrice
        val bePx = if (cur.breakevenPrice > 0.0) cur.breakevenPrice else baseEntry
        val updated = if (step >= 2 && cur.tp2Price > 0.0 && !cur.tp2HitRecorded) {
            val fill2 = if (fillPrice > 0.0) fillPrice else cur.tp2Price
            val fill1 = if (cur.tp1FillPrice > 0.0) cur.tp1FillPrice else cur.tp1Price
            val newSl = if (cur.tp1Price > 0.0) cur.tp1Price else bePx
            cur.copy(
                tp1HitRecorded = cur.tp1Price > 0.0,
                tp1FillPrice = fill1,
                tp2HitRecorded = true,
                tp2FillPrice = fill2,
                slMovedToBe = true,
                activeSlPrice = newSl
            )
        } else if (step == 1 && cur.tp1Price > 0.0 && !cur.tp1HitRecorded) {
            val fill1 = if (fillPrice > 0.0) fillPrice else cur.tp1Price
            cur.copy(
                tp1HitRecorded = true,
                tp1FillPrice = fill1,
                slMovedToBe = true,
                activeSlPrice = bePx
            )
        } else {
            return cur
        }
        records[idx] = updated
        persistAllLocked()
        updated
    }

    fun updateTrailingSl(id: String, newSlPrice: Double, reasonLabel: String): SignalRecord? = synchronized(lock) {
        if (!newSlPrice.isFinite() || newSlPrice <= 0.0) return null
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.status != "TRACKING" && cur.status != "ACTIVE_USER") return null
        val curSl = cur.effectiveSlPrice()
        val isBetter = if (cur.direction == "LONG") {
            newSlPrice > curSl * 1.0012
        } else {
            newSlPrice < curSl * 0.9988
        }
        if (!isBetter) return null
        val pxStr = if (newSlPrice >= 1000.0) String.format(Locale.US, "%.2f", newSlPrice)
        else if (newSlPrice >= 1.0) String.format(Locale.US, "%.4f", newSlPrice)
        else String.format(Locale.US, "%.6f", newSlPrice)
        val baseIn = if (cur.userEntryPrice > 0.0) cur.userEntryPrice else if (cur.makerEntryPrice > 0.0) cur.makerEntryPrice else cur.entryPrice
        val reachedBe = baseIn > 0.0 && (if (cur.direction == "LONG") newSlPrice >= baseIn else newSlPrice <= baseIn)
        val pyrTag = if (cur.pyramidTriggered) " [Пір.+0.5R]" else ""
        val updated = cur.copy(
            slMovedToBe = cur.slMovedToBe || reachedBe,
            trailingSlActive = true,
            activeSlPrice = newSlPrice,
            tradeAdvisory = "📈 Трейлінг SL ($reasonLabel$pyrTag) → $pxStr"
        )
        records[idx] = updated
        persistAllLocked()
        updated
    }

    fun markPyramidTriggered(id: String, addEntryPrice: Double): SignalRecord? = synchronized(lock) {
        if (!addEntryPrice.isFinite() || addEntryPrice <= 0.0) return null
        val idx = records.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val cur = records[idx]
        if (cur.pyramidTriggered || (cur.status != "TRACKING" && cur.status != "ACTIVE_USER")) return null
        val pxStr = if (addEntryPrice >= 1000.0) String.format(Locale.US, "%.2f", addEntryPrice)
        else if (addEntryPrice >= 1.0) String.format(Locale.US, "%.4f", addEntryPrice)
        else String.format(Locale.US, "%.6f", addEntryPrice)
        val updated = cur.copy(
            pyramidTriggered = true,
            pyramidEntryPrice = addEntryPrice,
            tradeAdvisory = "🔥 ПІРАМІДА +0.5R @ $pxStr (трейл у БУ!)"
        )
        records[idx] = updated
        persistAllLocked()
        updated
    }

    fun exportToCsv(): String = synchronized(lock) {
        val sb = StringBuilder()
        sb.append('\uFEFF')
        sb.append("ID,DateUTC,Exchange,Symbol,Direction,Strategy,Session,Grade,Status,UserEntered,Entry,Maker,TP1,TP2,FinalTP,SL,ActiveSL,TP1Hit,TP2Hit,SLtoBE,Trailing,FundingBps,AccruedFundPct,Leverage,MarginUSDT,PosSizeUSDT,RiskPct,NetPnLPct,NetPnLR,NetPnLUSDT,Note\n")
        val sdf = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
        }
        fun esc(s: String): String = "\"" + s.replace("\"", "'").replace("\n", " ") + "\""
        fun f(v: Double, dec: Int = 4): String = String.format(Locale.US, "%.${dec}f", if (v.isFinite()) v else 0.0)
        for (r in records) {
            val dt = sdf.format(java.util.Date(r.createdAt))
            val ent = if (r.userEntryPrice > 0.0) r.userEntryPrice else r.entryPrice
            sb.append(esc(r.id)).append(',')
            sb.append(esc(dt)).append(',')
            sb.append(esc(r.exchange)).append(',')
            sb.append(esc(r.symbol)).append(',')
            sb.append(r.direction).append(',')
            sb.append(esc(r.strategy)).append(',')
            sb.append(r.session).append(',')
            sb.append(esc(r.riskGrade)).append(',')
            sb.append(r.status).append(',')
            sb.append(r.userEntered).append(',')
            sb.append(f(ent, 6)).append(',')
            sb.append(f(r.makerEntryPrice, 6)).append(',')
            sb.append(f(r.tp1Price, 6)).append(',')
            sb.append(f(r.tp2Price, 6)).append(',')
            sb.append(f(r.tpPrice, 6)).append(',')
            sb.append(f(r.slPrice, 6)).append(',')
            sb.append(f(r.effectiveSlPrice(), 6)).append(',')
            sb.append(r.tp1HitRecorded).append(',')
            sb.append(r.tp2HitRecorded).append(',')
            sb.append(r.slMovedToBe).append(',')
            sb.append(r.trailingSlActive).append(',')
            sb.append(f(r.fundingBps, 2)).append(',')
            sb.append(f(r.accruedFundingPct, 3)).append(',')
            sb.append(r.aiLeverage).append(',')
            sb.append(f(r.marginUsdt, 2)).append(',')
            sb.append(f(r.positionSizeUsdt, 2)).append(',')
            sb.append(f(r.riskPct, 2)).append(',')
            sb.append(f(r.pnlPct, 3)).append(',')
            sb.append(f(r.pnlR, 3)).append(',')
            sb.append(f(r.pnlUsdt, 2)).append(',')
            sb.append(esc(r.note)).append('\n')
        }
        sb.toString()
    }

    fun getDailyLossState(
        depositUsdt: Double,
        capR: Double,
        capPct: Double,
        nowMs: Long = System.currentTimeMillis()
    ): DailyLossState = synchronized(lock) {
        val cutoff = maxOf(nowMs - 24L * 3600L * 1000L, dailyLossResetAt)
        var sumR = 0.0
        var sumUsdt = 0.0
        var cnt = 0
        for (r in records) {
            if (r.status == "WIN" || r.status == "LOSS" || r.status == "CLOSED_MANUAL") {
                val ts = if (r.exitAt > 0L) r.exitAt else r.createdAt
                if (ts >= cutoff) {
                    sumR += r.pnlR
                    sumUsdt += r.pnlUsdt
                    cnt++
                }
            }
        }
        val hitR = sumR <= -capR.coerceIn(1.0, 10.0)
        val hitPct = depositUsdt > 0.0 && sumUsdt <= -(depositUsdt * capPct.coerceIn(1.0, 15.0) / 100.0)
        DailyLossState(hitR || hitPct, sumR, sumUsdt, cnt)
    }

    /**
     * Tracks consecutive stop-losses specifically on A / A+ signals:
     * 1st SL -> streak=1 (2x active), 2nd SL -> streak=2 (2x active), 3rd SL -> resets to 0 (1x), any WIN -> resets to 0 (1x).
     */
    fun getRecovery2xState(): Pair<Int, Boolean> = synchronized(lock) {
        var streak = 0
        for (r in records) {
            val ts = if (r.exitAt > 0L) r.exitAt else r.createdAt
            if (ts < ddShieldResetAt) continue
            if (r.status != "WIN" && r.status != "LOSS" && r.status != "CLOSED_MANUAL") continue
            if (!r.riskGrade.startsWith("A")) continue
            val isWin = r.status == "WIN" || (r.status == "CLOSED_MANUAL" && r.pnlPct > 0.0)
            if (isWin) {
                streak = 0
            } else if (r.pnlR <= -0.25 || r.status == "LOSS") {
                streak++
                if (streak >= 3) streak = 0
            }
        }
        Pair(streak, streak in 1..2)
    }

    private fun bucketEdgeMultiplier(wins: Int, losses: Int, sumR: Double, minN: Int, lowCap: Double, highCap: Double): Double {
        val tot = wins + losses
        if (tot < minN) return 1.0
        val avgR = sumR / tot.toDouble()
        val shrink = tot.toDouble() / (tot.toDouble() + 15.0)
        val raw = 1.0 + shrink * avgR * 0.90
        return raw.coerceIn(lowCap, highCap)
    }

    fun buildAiRiskProfile(
        strategy: String,
        session: String,
        exchange: String,
        settings: AppSettings,
        brainJson: JSONObject
    ): AiRiskProfile = synchronized(lock) {
        var resolved = 0
        var wins = 0
        var grossW = 0.0
        var grossL = 0.0
        var sumR = 0.0

        val normEx = ExchangeConfig.normalize(exchange)
        var exW = 0; var exL = 0; var exSumR = 0.0

        for (r in records) {
            if (r.status == "WIN" || r.status == "LOSS" || r.status == "CLOSED_MANUAL") {
                resolved++
                val isWin = r.status == "WIN" || (r.status == "CLOSED_MANUAL" && r.pnlPct > 0.0)
                if (isWin) {
                    wins++
                    grossW += kotlin.math.abs(r.pnlR)
                } else {
                    grossL += kotlin.math.abs(r.pnlR)
                }
                sumR += r.pnlR
                if (ExchangeConfig.normalize(r.exchange) == normEx) {
                    if (isWin) exW++ else exL++
                    exSumR += r.pnlR
                }
            }
        }

        val pf = if (grossL > 1e-6) grossW / grossL else if (grossW > 0.0) 2.0 else 0.0
        val wr = if (resolved > 0) (wins * 100.0 / resolved) else 0.0
        val (ddActive, _, _) = getDrawdownShieldState()
        val dailyLoss = getDailyLossState(settings.depositUsdt, settings.dailyLossCapR, settings.dailyLossCapPct)
        val (recStreak, recActive) = getRecovery2xState()

        val minReq = settings.aiAutoRiskMinTrades.coerceIn(10, 150)
        val ready = resolved >= minReq && pf >= 1.15 && sumR >= 3.0 && !ddActive && !(settings.dailyLossCapEnabled && dailyLoss.active)
        val sampleRamp = if (resolved >= minReq) ((resolved - minReq).toDouble() / 45.0).coerceIn(0.25, 1.0) else 0.0
        val pfRamp = ((pf - 1.12) / 0.30).coerceIn(0.0, 1.0)
        val readinessScore = if (ready) (0.55 * sampleRamp + 0.45 * pfRamp).coerceIn(0.20, 1.0) else 0.0

        val stratObj = brainJson.optJSONObject("strategyStats")?.optJSONObject(strategy)
        val stratMult = if (stratObj != null) {
            bucketEdgeMultiplier(
                stratObj.optInt("wins", 0),
                stratObj.optInt("losses", 0),
                stratObj.optDouble("sumR", 0.0),
                minN = 12, lowCap = 0.72, highCap = 1.25
            )
        } else 1.0

        val sessObj = brainJson.optJSONObject("sessionStats")?.optJSONObject(session)
        val sessMult = if (sessObj != null) {
            bucketEdgeMultiplier(
                sessObj.optInt("wins", 0),
                sessObj.optInt("losses", 0),
                sessObj.optDouble("sumR", 0.0),
                minN = 12, lowCap = 0.78, highCap = 1.18
            )
        } else 1.0

        val exMult = bucketEdgeMultiplier(exW, exL, exSumR, minN = 10, lowCap = 0.82, highCap = 1.15)

        AiRiskProfile(
            dataReady = ready,
            closedTrades = resolved,
            minTradesRequired = minReq,
            livePf = pf,
            liveWr = wr,
            liveSumR = sumR,
            readinessScore = readinessScore,
            recoveryStreak = recStreak,
            recoveryActive = recActive,
            strategyEdgeMult = stratMult,
            sessionEdgeMult = sessMult,
            exchangeEdgeMult = exMult
        )
    }

    private fun isoWeekKey(tsMs: Long): String {
        val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            firstDayOfWeek = Calendar.MONDAY
            minimalDaysInFirstWeek = 4
            timeInMillis = tsMs
        }
        val wk = cal.get(Calendar.WEEK_OF_YEAR)
        var yr = cal.get(Calendar.YEAR)
        val mo = cal.get(Calendar.MONTH)
        if (mo == Calendar.DECEMBER && wk == 1) yr += 1
        else if (mo == Calendar.JANUARY && wk >= 52) yr -= 1
        return String.format(Locale.US, "%04d-W%02d", yr, wk)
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

    fun getWeeklyProfitSummary(nowMs: Long = System.currentTimeMillis()): WeeklyProfitSummary = synchronized(lock) {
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
        WeeklyProfitSummary(
            currentWeekKey = curKey,
            currentWeekUserUsdt = curUserUsdt,
            currentWeekUserTrades = curUserCnt,
            currentWeekAllUsdt = curAllUsdt,
            prevWeekKey = prevKey,
            prevWeekUserUsdt = prevUserUsdt,
            prevWeekUserTrades = prevUserCnt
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
        if (cur.status == "WIN" || cur.status == "LOSS" || cur.status == "EXPIRED" || cur.status == "CLOSED_MANUAL") {
            return null
        }
        val badSlipEntry = cur.userEntered && cur.makerEntryPrice > 0.0 && cur.userEntryPrice > 0.0 &&
            (kotlin.math.abs(cur.userEntryPrice - cur.makerEntryPrice) / cur.makerEntryPrice) > 0.0065
        val effectiveLearn = markLearned && cur.setupValid && !badSlipEntry
        val updated = cur.copy(
            status = newStatus,
            exitPrice = exitPrice,
            exitAt = System.currentTimeMillis(),
            pnlPct = pnlPct,
            pnlR = pnlR,
            pnlUsdt = if (pnlUsdt.isFinite()) pnlUsdt else (if (cur.positionSizeUsdt > 0.0 && pnlPct.isFinite()) cur.positionSizeUsdt * (pnlPct / 100.0) else if (cur.riskUsdt > 0.0) cur.riskUsdt * pnlR else 0.0),
            accruedFundingPct = accruedFundingPct,
            learned = effectiveLearn || cur.learned,
            note = if (note.isNotBlank()) note else cur.note
        )
        records[idx] = updated
        persistAllLocked()
        updated
    }


    fun recalculateOpenRiskPlans(settings: AppSettings, brainJson: JSONObject = JSONObject()) = synchronized(lock) {
        val (ddActive, _, _) = getDrawdownShieldState()
        val openCnt = countOpenSlots()
        var changed = false
        for (i in records.indices) {
            val r = records[i]
            if (r.status == "TRACKING" && !r.userEntered) {
                val prof = buildAiRiskProfile(r.strategy, r.session, r.exchange, settings, brainJson)
                val plan = RiskManager.calculateForSignal(r, settings, ddActive, openCnt, prof)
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
        val exWins = HashMap<String, Int>()
        val exLosses = HashMap<String, Int>()
        val exSumR = HashMap<String, Double>()
        val exGrossW = HashMap<String, Double>()
        val exGrossL = HashMap<String, Double>()
        val exPnlUsdt = HashMap<String, Double>()

        for (r in records) {
            if (r.status == "TRACKING" || r.status == "ACTIVE_USER") {
                val remFrac = r.remainingWeightFrac()
                openMarginUsdt += r.marginUsdt * remFrac
                if (!r.slMovedToBe) {
                    openRiskUsdt += r.riskUsdt * remFrac
                }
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
            val exStatsObj = JSONObject()
            for (exCode in listOf(ExchangeConfig.MEXC, ExchangeConfig.BYBIT, ExchangeConfig.BINANCE)) {
                val w = exWins[exCode] ?: 0
                val l = exLosses[exCode] ?: 0
                val t = w + l
                val gw = exGrossW[exCode] ?: 0.0
                val gl = exGrossL[exCode] ?: 0.0
                val epf = if (gl > 1e-6) gw / gl else if (gw > 0.0) 9.99 else 0.0
                exStatsObj.put(exCode, JSONObject().apply {
                    put("wins", w)
                    put("losses", l)
                    put("total", t)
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
