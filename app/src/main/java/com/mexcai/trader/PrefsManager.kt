package com.mexcai.trader

import android.content.Context
import org.json.JSONObject
import java.util.Locale

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("mexc_ai_trader_prefs", Context.MODE_PRIVATE)

    fun load(): AppSettings {
        var savedWl = prefs.getString("watchlistCsv", AppSettings.DEFAULT_WATCHLIST)
            ?: AppSettings.DEFAULT_WATCHLIST

        if (savedWl == AppSettings.LEGACY_MAJOR_WATCHLIST ||
            (savedWl.startsWith("BTCUSDT,ETHUSDT,SOLUSDT") && !prefs.getBoolean("migratedMidCapWl", false))
        ) {
            savedWl = AppSettings.DEFAULT_WATCHLIST
            prefs.edit()
                .putString("watchlistCsv", savedWl)
                .putBoolean("migratedMidCapWl", true)
                .apply()
        }

        return AppSettings(
            githubOwner = prefs.getString("githubOwner", "vysochak1-collab") ?: "vysochak1-collab",
            githubRepo = prefs.getString("githubRepo", "mexc-ai-trader") ?: "mexc-ai-trader",
            githubToken = prefs.getString("githubToken", "") ?: "",
            telegramBotToken = prefs.getString("telegramBotToken", "") ?: "",
            telegramChatId = prefs.getString("telegramChatId", "") ?: "",
            telegramEnabled = prefs.getBoolean("telegramEnabled", false),
            depositUsdt = prefs.getFloat("depositUsdt", 500.0f).toDouble().coerceIn(10.0, 10_000_000.0),
            maxRiskPct = prefs.getFloat("maxRiskPct", 2.0f).toDouble().coerceIn(0.25, 5.0),
            maxLeverage = prefs.getInt("maxLeverage", 20).coerceIn(1, 50),
            maxMarginPctPerTrade = prefs.getFloat("maxMarginPctPerTrade", 25.0f).toDouble().coerceIn(5.0, 50.0),
            pDirThreshold = prefs.getFloat("pDirThreshold", 0.55f).toDouble(),
            nyOpenBoost = prefs.getFloat("nyOpenBoost", 0.035f).toDouble(),
            dailyTarget = prefs.getInt("dailyTarget", 7),
            maxSlots = prefs.getInt("maxSlots", 6),
            maxSameDir = prefs.getInt("maxSameDir", 3),
            ddShieldEnabled = prefs.getBoolean("ddShieldEnabled", true),
            strictMakerFill = prefs.getBoolean("strictMakerFill", true),
            sniperBypassEnabled = prefs.getBoolean("sniperBypassEnabled", true),
            excludeMajorsAndTradFi = prefs.getBoolean("excludeMajorsAndTradFi", true),
            btcCorrGuardEnabled = prefs.getBoolean("btcCorrGuardEnabled", true),
            scanIntervalSec = prefs.getInt("scanIntervalSec", 60),
            pcPort = prefs.getInt("pcPort", 8765),
            pcBroadcastEnabled = prefs.getBoolean("pcBroadcastEnabled", true),
            makerDiscountPct = prefs.getFloat("makerDiscountPct", 0.0012f).toDouble(),
            watchlistCsv = savedWl
        )
    }

    fun updateDeposit(amountUsdt: Double): AppSettings {
        val safe = if (amountUsdt.isFinite()) amountUsdt.coerceIn(10.0, 10_000_000.0) else 500.0
        prefs.edit().putFloat("depositUsdt", safe.toFloat()).apply()
        return load()
    }

    fun resetToMidCapWatchlist(): AppSettings {
        prefs.edit()
            .putString("watchlistCsv", AppSettings.DEFAULT_WATCHLIST)
            .putBoolean("excludeMajorsAndTradFi", true)
            .putBoolean("migratedMidCapWl", true)
            .apply()
        return load()
    }

    fun saveFromJson(jsonStr: String): AppSettings {
        val o = JSONObject(jsonStr)
        val cur = load()
        val updated = AppSettings(
            githubOwner = o.optString("githubOwner", cur.githubOwner).trim(),
            githubRepo = o.optString("githubRepo", cur.githubRepo).trim(),
            githubToken = o.optString("githubToken", cur.githubToken).trim(),
            telegramBotToken = o.optString("telegramBotToken", cur.telegramBotToken).trim(),
            telegramChatId = o.optString("telegramChatId", cur.telegramChatId).trim(),
            telegramEnabled = o.optBoolean("telegramEnabled", cur.telegramEnabled),
            depositUsdt = o.optDouble("depositUsdt", cur.depositUsdt).coerceIn(10.0, 10_000_000.0),
            maxRiskPct = o.optDouble("maxRiskPct", cur.maxRiskPct).coerceIn(0.25, 5.0),
            maxLeverage = o.optInt("maxLeverage", cur.maxLeverage).coerceIn(1, 50),
            maxMarginPctPerTrade = o.optDouble("maxMarginPctPerTrade", cur.maxMarginPctPerTrade).coerceIn(5.0, 50.0),
            pDirThreshold = o.optDouble("pDirThreshold", cur.pDirThreshold).coerceIn(0.45, 0.85),
            nyOpenBoost = o.optDouble("nyOpenBoost", cur.nyOpenBoost).coerceIn(0.0, 0.15),
            dailyTarget = o.optInt("dailyTarget", cur.dailyTarget).coerceIn(1, 25),
            maxSlots = o.optInt("maxSlots", cur.maxSlots).coerceIn(1, 12),
            maxSameDir = o.optInt("maxSameDir", cur.maxSameDir).coerceIn(1, 6),
            ddShieldEnabled = o.optBoolean("ddShieldEnabled", cur.ddShieldEnabled),
            strictMakerFill = o.optBoolean("strictMakerFill", cur.strictMakerFill),
            sniperBypassEnabled = o.optBoolean("sniperBypassEnabled", cur.sniperBypassEnabled),
            excludeMajorsAndTradFi = o.optBoolean("excludeMajorsAndTradFi", cur.excludeMajorsAndTradFi),
            btcCorrGuardEnabled = o.optBoolean("btcCorrGuardEnabled", cur.btcCorrGuardEnabled),
            scanIntervalSec = o.optInt("scanIntervalSec", cur.scanIntervalSec).coerceIn(20, 600),
            pcPort = o.optInt("pcPort", cur.pcPort).coerceIn(1024, 65000),
            pcBroadcastEnabled = o.optBoolean("pcBroadcastEnabled", cur.pcBroadcastEnabled),
            makerDiscountPct = o.optDouble("makerDiscountPct", cur.makerDiscountPct).coerceIn(0.0, 0.01),
            watchlistCsv = o.optString("watchlistCsv", cur.watchlistCsv).uppercase(Locale.US).replace(" ", "")
        )
        prefs.edit()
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
            .putFloat("pDirThreshold", updated.pDirThreshold.toFloat())
            .putFloat("nyOpenBoost", updated.nyOpenBoost.toFloat())
            .putInt("dailyTarget", updated.dailyTarget)
            .putInt("maxSlots", updated.maxSlots)
            .putInt("maxSameDir", updated.maxSameDir)
            .putBoolean("ddShieldEnabled", updated.ddShieldEnabled)
            .putBoolean("strictMakerFill", updated.strictMakerFill)
            .putBoolean("sniperBypassEnabled", updated.sniperBypassEnabled)
            .putBoolean("excludeMajorsAndTradFi", updated.excludeMajorsAndTradFi)
            .putBoolean("btcCorrGuardEnabled", updated.btcCorrGuardEnabled)
            .putInt("scanIntervalSec", updated.scanIntervalSec)
            .putInt("pcPort", updated.pcPort)
            .putBoolean("pcBroadcastEnabled", updated.pcBroadcastEnabled)
            .putFloat("makerDiscountPct", updated.makerDiscountPct.toFloat())
            .putString("watchlistCsv", updated.watchlistCsv)
            .putBoolean("migratedMidCapWl", true)
            .apply()
        return updated
    }
}
