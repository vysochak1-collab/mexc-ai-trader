package com.mexcai.trader

import android.content.Context
import org.json.JSONObject
import java.util.Locale

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("mexc_ai_trader_prefs", Context.MODE_PRIVATE)

    private fun watchlistKey(exchange: String): String = when (ExchangeConfig.normalize(exchange)) {
        ExchangeConfig.BYBIT -> "watchlistCsv_BYBIT"
        ExchangeConfig.BINANCE -> "watchlistCsv_BINANCE"
        else -> "watchlistCsv"
    }

    private fun loadWatchlistForExchange(exchange: String): String {
        val normEx = ExchangeConfig.normalize(exchange)
        val key = watchlistKey(normEx)
        val defaultWl = ExchangeConfig.defaultWatchlist(normEx)
        var savedWl = prefs.getString(key, null) ?: defaultWl

        if (normEx == ExchangeConfig.MEXC && (
                savedWl == AppSettings.LEGACY_MAJOR_WATCHLIST ||
                    (savedWl.startsWith("BTCUSDT,ETHUSDT,SOLUSDT") && !prefs.getBoolean("migratedMidCapWl", false)) ||
                    (savedWl == AppSettings.LEGACY_35_WATCHLIST && !prefs.getBoolean("migratedOpt75Wl", false)) ||
                    (savedWl == AppSettings.LEGACY_45_WATCHLIST && !prefs.getBoolean("migratedOpt75Wl", false))
                )
        ) {
            savedWl = defaultWl
            prefs.edit()
                .putString(key, savedWl)
                .putBoolean("migratedMidCapWl", true)
                .putBoolean("migratedOpt45Wl", true)
                .putBoolean("migratedOpt75Wl", true)
                .apply()
        }
        if (savedWl.contains("MKRUSDT", ignoreCase = true) || savedWl.contains("FTMUSDT", ignoreCase = true) || savedWl.contains("EOSUSDT", ignoreCase = true)) {
            val cleaned = savedWl.split(",")
                .map { it.trim().uppercase(Locale.US) }
                .filter { it.isNotBlank() && !AssetFilter.isDelisted(it) }
                .toMutableList()
            if (!cleaned.contains("SKYUSDT")) cleaned.add("SKYUSDT")
            savedWl = cleaned.distinct().joinToString(",")
            prefs.edit().putString(key, savedWl).apply()
        }
        return if (savedWl.isBlank()) defaultWl else savedWl
    }

    fun load(): AppSettings {
        val exchange = ExchangeConfig.normalize(prefs.getString("exchange", ExchangeConfig.MEXC))
        if (!prefs.getBoolean("migratedP4V280", false)) {
            val wlKey = watchlistKey(exchange)
            prefs.edit()
                .putFloat("maxRiskPct", 1.50f)
                .putInt("maxSlots", 4)
                .putInt("maxSameDir", 2)
                .putInt("dailyTarget", 4)
                .putBoolean("hotCoinsEnabled", true)
                .putInt("hotCoinsLimit", 150)
                .putFloat("minVolume24hUsd", 2_000_000f)
                .putString("minSignalGrade", "ALL")
                .putBoolean("ddShieldEnabled", false)
                .putBoolean("aiAutoRiskScaleEnabled", false)
                .putBoolean("m15KnifeGuardEnabled", false)
                .putBoolean("sniperBypassEnabled", false)
                .putBoolean("recovery2xEnabled", false)
                .putBoolean("pyramidEnabled", true)
                .putBoolean("trailingStopEnabled", true)
                .putBoolean("sleepGuardEnabled", true)
                .putBoolean("macroNewsGuardEnabled", true)
                .putBoolean("weeklyAutoCompoundEnabled", true)
                .putFloat("weeklyCompoundSharePct", 100.0f)
                .putString(wlKey, ExchangeConfig.defaultWatchlist(exchange))
                .putBoolean("migratedOptimalRiskV269", true)
                .putBoolean("migratedAntiOvertradeV270", true)
                .putBoolean("migratedAutoRegime", true)
                .putBoolean("migratedMidCapWl", true)
                .putBoolean("migratedOpt45Wl", true)
                .putBoolean("migratedOpt75Wl", true)
                .putBoolean("migratedP4V280", true)
                .apply()
        }
        val savedWl = loadWatchlistForExchange(exchange)

        return AppSettings(
            exchange = exchange,
            githubOwner = prefs.getString("githubOwner", "vysochak1-collab") ?: "vysochak1-collab",
            githubRepo = prefs.getString("githubRepo", "mexc-ai-trader") ?: "mexc-ai-trader",
            githubToken = prefs.getString("githubToken", "") ?: "",
            telegramBotToken = prefs.getString("telegramBotToken", "") ?: "",
            telegramChatId = prefs.getString("telegramChatId", "") ?: "",
            telegramEnabled = prefs.getBoolean("telegramEnabled", false),
            depositUsdt = prefs.getFloat("depositUsdt", 500.0f).toDouble().coerceIn(10.0, 10_000_000.0),
            maxRiskPct = run {
                val raw = prefs.getFloat("maxRiskPct", 2.0f).toDouble()
                if (!prefs.getBoolean("migratedOptimalRiskV269", false)) {
                    val optMax = if (raw > 2.5 || raw < 0.75) 2.0 else raw
                    prefs.edit()
                        .putFloat("maxRiskPct", optMax.toFloat())
                        .putFloat("aiAutoRiskMaxPct", 2.75f)
                        .putFloat("dailyLossCapPct", 5.0f)
                        .putFloat("weeklyCompoundSharePct", 25.0f)
                        .putBoolean("recovery2xEnabled", false)
                        .putBoolean("ddShieldEnabled", true)
                        .putBoolean("migratedOptimalRiskV269", true)
                        .apply()
                    optMax
                } else raw.coerceIn(0.25, 5.0)
            },
            maxLeverage = prefs.getInt("maxLeverage", 20).coerceIn(1, 50),
            maxMarginPctPerTrade = prefs.getFloat("maxMarginPctPerTrade", 25.0f).toDouble().coerceIn(5.0, 50.0),
            rrMode = run {
                val raw = prefs.getString("rrMode", "AUTO") ?: "AUTO"
                if (raw == "HYBRID" && !prefs.getBoolean("migratedAutoRegime", false)) {
                    prefs.edit().putString("rrMode", "AUTO").putBoolean("migratedAutoRegime", true).apply()
                    "AUTO"
                } else if (raw == "P_S86" || raw == "HYBRID" || raw == "AUTO") raw else "AUTO"
            },
            s2TargetRr = prefs.getFloat("s2TargetRr", 3.0f).toDouble().coerceIn(2.5, 4.5),
            pDirThreshold = run {
                val raw = prefs.getFloat("pDirThreshold", 0.59f).toDouble()
                if (!prefs.getBoolean("migratedAntiOvertradeV270", false)) {
                    val vThr = maxOf(0.59, raw).coerceIn(0.45, 0.85)
                    prefs.edit()
                        .putFloat("pDirThreshold", vThr.toFloat())
                        .putInt("dailyTarget", 4)
                        .putInt("maxSlots", 4)
                        .putInt("maxSameDir", 2)
                        .putBoolean("migratedAntiOvertradeV270", true)
                        .apply()
                    vThr
                } else raw.coerceIn(0.45, 0.85)
            },
            nyOpenBoost = prefs.getFloat("nyOpenBoost", 0.075f).toDouble(),
            dailyTarget = prefs.getInt("dailyTarget", 4),
            maxSlots = prefs.getInt("maxSlots", 4),
            maxSameDir = prefs.getInt("maxSameDir", 2),
            ddShieldEnabled = prefs.getBoolean("ddShieldEnabled", true),
            strictMakerFill = prefs.getBoolean("strictMakerFill", true),
            sniperBypassEnabled = prefs.getBoolean("sniperBypassEnabled", true),
            liqSweepEnabled = prefs.getBoolean("liqSweepEnabled", true),
            liqSlShieldEnabled = prefs.getBoolean("liqSlShieldEnabled", true),
            hotCoinsEnabled = prefs.getBoolean("hotCoinsEnabled", true),
            hotCoinsLimit = prefs.getInt("hotCoinsLimit", 150).coerceIn(0, 200),
            m15KnifeGuardEnabled = prefs.getBoolean("m15KnifeGuardEnabled", true),
            maxSpreadPct = prefs.getFloat("maxSpreadPct", 0.12f).toDouble().coerceIn(0.03, 0.50),
            minVolume24hUsd = prefs.getFloat("minVolume24hUsd", 2_000_000f).toDouble().coerceIn(1_000_000.0, 200_000_000.0),
            excludeMajorsAndTradFi = prefs.getBoolean("excludeMajorsAndTradFi", true),
            btcCorrGuardEnabled = prefs.getBoolean("btcCorrGuardEnabled", true),
            wsBtcIntraGuardEnabled = prefs.getBoolean("wsBtcIntraGuardEnabled", true),
            maxDirBtcBeta = prefs.getFloat("maxDirBtcBeta", 2.65f).toDouble().coerceIn(1.2, 6.0),
            scanIntervalSec = prefs.getInt("scanIntervalSec", 60),
            pcPort = prefs.getInt("pcPort", 8765),
            pcBroadcastEnabled = prefs.getBoolean("pcBroadcastEnabled", true),
            makerDiscountPct = prefs.getFloat("makerDiscountPct", 0.0012f).toDouble(),
            watchlistCsv = savedWl,
            minSignalGrade = (prefs.getString("minSignalGrade", "B_PLUS") ?: "B_PLUS").let {
                if (it == "A_ONLY" || it == "B_PLUS" || it == "ALL") it else "ALL"
            },
            dailyLossCapEnabled = prefs.getBoolean("dailyLossCapEnabled", true),
            dailyLossCapR = prefs.getFloat("dailyLossCapR", 3.0f).toDouble().coerceIn(1.0, 10.0),
            dailyLossCapPct = prefs.getFloat("dailyLossCapPct", 5.0f).toDouble().coerceIn(1.0, 15.0),
            recovery2xEnabled = prefs.getBoolean("recovery2xEnabled", false),
            aiAutoRiskScaleEnabled = prefs.getBoolean("aiAutoRiskScaleEnabled", true),
            aiAutoRiskMaxPct = prefs.getFloat("aiAutoRiskMaxPct", 2.75f).toDouble().coerceIn(1.0, 3.0),
            aiAutoRiskMinTrades = prefs.getInt("aiAutoRiskMinTrades", 30).coerceIn(10, 150),
            weeklyAutoCompoundEnabled = prefs.getBoolean("weeklyAutoCompoundEnabled", true),
            weeklyCompoundSharePct = prefs.getFloat("weeklyCompoundSharePct", 100.0f).toDouble().coerceIn(10.0, 100.0),
            lastWeeklyCompoundKey = prefs.getString("lastWeeklyCompoundKey", "") ?: "",
            lastWeeklyAddedUsdt = prefs.getFloat("lastWeeklyAddedUsdt", 0.0f).toDouble(),
            lastWeeklyCompoundAt = prefs.getLong("lastWeeklyCompoundAt", 0L),
            trailingStopEnabled = prefs.getBoolean("trailingStopEnabled", true),
            macroNewsGuardEnabled = prefs.getBoolean("macroNewsGuardEnabled", true),
            autoRestartOnBoot = prefs.getBoolean("autoRestartOnBoot", true),
            fundingInPnlEnabled = prefs.getBoolean("fundingInPnlEnabled", true),
            sleepGuardEnabled = prefs.getBoolean("sleepGuardEnabled", true),
            pyramidEnabled = prefs.getBoolean("pyramidEnabled", true)
        )
    }

    fun updateExchange(exchangeCode: String): AppSettings {
        val norm = ExchangeConfig.normalize(exchangeCode)
        prefs.edit().putString("exchange", norm).apply()
        return load()
    }

    fun setScannerRunningPersisted(running: Boolean) {
        prefs.edit().putBoolean("wasScannerRunning", running).apply()
    }

    fun wasScannerRunning(): Boolean = prefs.getBoolean("wasScannerRunning", false)

    fun updateDeposit(amountUsdt: Double): AppSettings {
        val safe = if (amountUsdt.isFinite()) amountUsdt.coerceIn(10.0, 10_000_000.0) else 500.0
        prefs.edit().putFloat("depositUsdt", safe.toFloat()).apply()
        return load()
    }

    fun updateMinSignalGrade(grade: String): AppSettings {
        val norm = grade.trim().uppercase(Locale.US).let { if (it == "A_ONLY" || it == "B_PLUS") it else "ALL" }
        prefs.edit().putString("minSignalGrade", norm).apply()
        return load()
    }

    fun recordWeeklyCompound(weekKey: String, addedUsdt: Double, newDepositUsdt: Double): AppSettings {
        val safeDep = if (newDepositUsdt.isFinite()) newDepositUsdt.coerceIn(10.0, 10_000_000.0) else load().depositUsdt
        val safeAdded = if (addedUsdt.isFinite()) addedUsdt else 0.0
        prefs.edit()
            .putFloat("depositUsdt", safeDep.toFloat())
            .putString("lastWeeklyCompoundKey", weekKey)
            .putFloat("lastWeeklyAddedUsdt", safeAdded.toFloat())
            .putLong("lastWeeklyCompoundAt", System.currentTimeMillis())
            .apply()
        return load()
    }

    fun resetToMidCapWatchlist(): AppSettings {
        val ex = ExchangeConfig.normalize(prefs.getString("exchange", ExchangeConfig.MEXC))
        prefs.edit()
            .putString(watchlistKey(ex), ExchangeConfig.defaultWatchlist(ex))
            .putBoolean("excludeMajorsAndTradFi", true)
            .putBoolean("migratedMidCapWl", true)
            .apply()
        return load()
    }

    fun saveFromJson(jsonStr: String): AppSettings {
        val o = JSONObject(jsonStr)
        val cur = load()
        val nextExchange = ExchangeConfig.normalize(o.optString("exchange", cur.exchange))
        val exchangeChanged = nextExchange != cur.exchange
        val incomingWl = o.optString("watchlistCsv", "").uppercase(Locale.US).replace(" ", "")
        val resolvedWl = when {
            exchangeChanged -> loadWatchlistForExchange(nextExchange)
            incomingWl.isNotBlank() -> incomingWl
            else -> cur.watchlistCsv
        }
        val updated = AppSettings(
            exchange = nextExchange,
            githubOwner = o.optString("githubOwner", cur.githubOwner).trim(),
            githubRepo = o.optString("githubRepo", cur.githubRepo).trim(),
            githubToken = o.optString("githubToken", cur.githubToken).trim(),
            telegramBotToken = o.optString("telegramBotToken", cur.telegramBotToken).filterNot { it.isWhitespace() }.let { t -> if (t.startsWith("bot", true) && t.length > 10 && t[3].isDigit()) t.substring(3) else t },
            telegramChatId = o.optString("telegramChatId", cur.telegramChatId).filterNot { it.isWhitespace() },
            telegramEnabled = o.optBoolean("telegramEnabled", cur.telegramEnabled),
            depositUsdt = o.optDouble("depositUsdt", cur.depositUsdt).coerceIn(10.0, 10_000_000.0),
            maxRiskPct = o.optDouble("maxRiskPct", cur.maxRiskPct).coerceIn(0.25, 5.0),
            maxLeverage = o.optInt("maxLeverage", cur.maxLeverage).coerceIn(1, 50),
            maxMarginPctPerTrade = o.optDouble("maxMarginPctPerTrade", cur.maxMarginPctPerTrade).coerceIn(5.0, 50.0),
            rrMode = o.optString("rrMode", cur.rrMode).uppercase(Locale.US).let { if (it == "P_S86" || it == "HYBRID" || it == "AUTO") it else "AUTO" },
            s2TargetRr = o.optDouble("s2TargetRr", cur.s2TargetRr).coerceIn(2.5, 4.5),
            pDirThreshold = o.optDouble("pDirThreshold", cur.pDirThreshold).coerceIn(0.45, 0.85),
            nyOpenBoost = o.optDouble("nyOpenBoost", cur.nyOpenBoost).coerceIn(0.0, 0.15),
            dailyTarget = o.optInt("dailyTarget", cur.dailyTarget).coerceIn(1, 25),
            maxSlots = o.optInt("maxSlots", cur.maxSlots).coerceIn(1, 12),
            maxSameDir = o.optInt("maxSameDir", cur.maxSameDir).coerceIn(1, 6),
            ddShieldEnabled = o.optBoolean("ddShieldEnabled", cur.ddShieldEnabled),
            strictMakerFill = o.optBoolean("strictMakerFill", cur.strictMakerFill),
            sniperBypassEnabled = o.optBoolean("sniperBypassEnabled", cur.sniperBypassEnabled),
            liqSweepEnabled = o.optBoolean("liqSweepEnabled", cur.liqSweepEnabled),
            liqSlShieldEnabled = o.optBoolean("liqSlShieldEnabled", cur.liqSlShieldEnabled),
            hotCoinsEnabled = o.optBoolean("hotCoinsEnabled", cur.hotCoinsEnabled),
            hotCoinsLimit = o.optInt("hotCoinsLimit", cur.hotCoinsLimit).coerceIn(0, 200),
            m15KnifeGuardEnabled = o.optBoolean("m15KnifeGuardEnabled", cur.m15KnifeGuardEnabled),
            maxSpreadPct = o.optDouble("maxSpreadPct", cur.maxSpreadPct).coerceIn(0.03, 0.50),
            minVolume24hUsd = o.optDouble("minVolume24hUsd", cur.minVolume24hUsd).coerceIn(1_000_000.0, 200_000_000.0),
            excludeMajorsAndTradFi = o.optBoolean("excludeMajorsAndTradFi", cur.excludeMajorsAndTradFi),
            btcCorrGuardEnabled = o.optBoolean("btcCorrGuardEnabled", cur.btcCorrGuardEnabled),
            wsBtcIntraGuardEnabled = o.optBoolean("wsBtcIntraGuardEnabled", cur.wsBtcIntraGuardEnabled),
            maxDirBtcBeta = o.optDouble("maxDirBtcBeta", cur.maxDirBtcBeta).coerceIn(1.2, 6.0),
            scanIntervalSec = o.optInt("scanIntervalSec", cur.scanIntervalSec).coerceIn(20, 600),
            pcPort = o.optInt("pcPort", cur.pcPort).coerceIn(1024, 65000),
            pcBroadcastEnabled = o.optBoolean("pcBroadcastEnabled", cur.pcBroadcastEnabled),
            makerDiscountPct = o.optDouble("makerDiscountPct", cur.makerDiscountPct).coerceIn(0.0, 0.01),
            watchlistCsv = resolvedWl,
            minSignalGrade = o.optString("minSignalGrade", cur.minSignalGrade).uppercase(Locale.US).let {
                if (it == "A_ONLY" || it == "B_PLUS" || it == "ALL") it else "ALL"
            },
            dailyLossCapEnabled = o.optBoolean("dailyLossCapEnabled", cur.dailyLossCapEnabled),
            dailyLossCapR = o.optDouble("dailyLossCapR", cur.dailyLossCapR).coerceIn(1.0, 10.0),
            dailyLossCapPct = o.optDouble("dailyLossCapPct", cur.dailyLossCapPct).coerceIn(1.0, 15.0),
            recovery2xEnabled = o.optBoolean("recovery2xEnabled", cur.recovery2xEnabled),
            aiAutoRiskScaleEnabled = o.optBoolean("aiAutoRiskScaleEnabled", cur.aiAutoRiskScaleEnabled),
            aiAutoRiskMaxPct = o.optDouble("aiAutoRiskMaxPct", cur.aiAutoRiskMaxPct).coerceIn(1.0, 3.0),
            aiAutoRiskMinTrades = o.optInt("aiAutoRiskMinTrades", cur.aiAutoRiskMinTrades).coerceIn(10, 150),
            weeklyAutoCompoundEnabled = o.optBoolean("weeklyAutoCompoundEnabled", cur.weeklyAutoCompoundEnabled),
            weeklyCompoundSharePct = o.optDouble("weeklyCompoundSharePct", cur.weeklyCompoundSharePct).coerceIn(10.0, 100.0),
            lastWeeklyCompoundKey = cur.lastWeeklyCompoundKey,
            lastWeeklyAddedUsdt = cur.lastWeeklyAddedUsdt,
            lastWeeklyCompoundAt = cur.lastWeeklyCompoundAt,
            trailingStopEnabled = o.optBoolean("trailingStopEnabled", cur.trailingStopEnabled),
            macroNewsGuardEnabled = o.optBoolean("macroNewsGuardEnabled", cur.macroNewsGuardEnabled),
            autoRestartOnBoot = o.optBoolean("autoRestartOnBoot", cur.autoRestartOnBoot),
            fundingInPnlEnabled = o.optBoolean("fundingInPnlEnabled", cur.fundingInPnlEnabled),
            sleepGuardEnabled = o.optBoolean("sleepGuardEnabled", cur.sleepGuardEnabled),
            pyramidEnabled = o.optBoolean("pyramidEnabled", cur.pyramidEnabled)
        )
        prefs.edit()
            .putString("exchange", updated.exchange)
            .putString("githubOwner", updated.githubOwner)
            .putString("githubRepo", updated.githubRepo)
            .putString("githubToken", updated.githubToken)
            .putString("telegramBotToken", updated.telegramBotToken)
            .putString("telegramChatId", updated.telegramChatId)
            .putBoolean("telegramEnabled", updated.telegramEnabled)
            .putFloat("depositUsdt", updated.depositUsdt.toFloat())
            .putFloat("maxRiskPct", updated.maxRiskPct.toFloat())
            .putInt("maxLeverage", updated.maxLeverage)
            .putFloat("maxMarginPctPerTrade", updated.maxMarginPctPerTrade.toFloat())
            .putString("rrMode", updated.rrMode)
            .putBoolean("migratedAutoRegime", true)
            .putFloat("s2TargetRr", updated.s2TargetRr.toFloat())
            .putFloat("pDirThreshold", updated.pDirThreshold.toFloat())
            .putFloat("nyOpenBoost", updated.nyOpenBoost.toFloat())
            .putInt("dailyTarget", updated.dailyTarget)
            .putInt("maxSlots", updated.maxSlots)
            .putInt("maxSameDir", updated.maxSameDir)
            .putBoolean("ddShieldEnabled", updated.ddShieldEnabled)
            .putBoolean("strictMakerFill", updated.strictMakerFill)
            .putBoolean("sniperBypassEnabled", updated.sniperBypassEnabled)
            .putBoolean("liqSweepEnabled", updated.liqSweepEnabled)
            .putBoolean("liqSlShieldEnabled", updated.liqSlShieldEnabled)
            .putBoolean("hotCoinsEnabled", updated.hotCoinsEnabled)
            .putInt("hotCoinsLimit", updated.hotCoinsLimit)
            .putBoolean("migratedOpt75Wl", true)
            .putBoolean("m15KnifeGuardEnabled", updated.m15KnifeGuardEnabled)
            .putFloat("maxSpreadPct", updated.maxSpreadPct.toFloat())
            .putFloat("minVolume24hUsd", updated.minVolume24hUsd.toFloat())
            .putBoolean("excludeMajorsAndTradFi", updated.excludeMajorsAndTradFi)
            .putBoolean("btcCorrGuardEnabled", updated.btcCorrGuardEnabled)
            .putBoolean("wsBtcIntraGuardEnabled", updated.wsBtcIntraGuardEnabled)
            .putFloat("maxDirBtcBeta", updated.maxDirBtcBeta.toFloat())
            .putBoolean("migratedOpt45Wl", true)
            .putInt("scanIntervalSec", updated.scanIntervalSec)
            .putInt("pcPort", updated.pcPort)
            .putBoolean("pcBroadcastEnabled", updated.pcBroadcastEnabled)
            .putFloat("makerDiscountPct", updated.makerDiscountPct.toFloat())
            .putString(watchlistKey(updated.exchange), updated.watchlistCsv)
            .putString("minSignalGrade", updated.minSignalGrade)
            .putBoolean("dailyLossCapEnabled", updated.dailyLossCapEnabled)
            .putFloat("dailyLossCapR", updated.dailyLossCapR.toFloat())
            .putFloat("dailyLossCapPct", updated.dailyLossCapPct.toFloat())
            .putBoolean("recovery2xEnabled", updated.recovery2xEnabled)
            .putBoolean("aiAutoRiskScaleEnabled", updated.aiAutoRiskScaleEnabled)
            .putFloat("aiAutoRiskMaxPct", updated.aiAutoRiskMaxPct.toFloat())
            .putInt("aiAutoRiskMinTrades", updated.aiAutoRiskMinTrades)
            .putBoolean("weeklyAutoCompoundEnabled", updated.weeklyAutoCompoundEnabled)
            .putFloat("weeklyCompoundSharePct", updated.weeklyCompoundSharePct.toFloat())
            .putBoolean("trailingStopEnabled", updated.trailingStopEnabled)
            .putBoolean("macroNewsGuardEnabled", updated.macroNewsGuardEnabled)
            .putBoolean("autoRestartOnBoot", updated.autoRestartOnBoot)
            .putBoolean("fundingInPnlEnabled", updated.fundingInPnlEnabled)
            .putBoolean("sleepGuardEnabled", updated.sleepGuardEnabled)
            .putBoolean("pyramidEnabled", updated.pyramidEnabled)
            .putBoolean("migratedMidCapWl", true)
            .apply()
        return updated
    }
}
