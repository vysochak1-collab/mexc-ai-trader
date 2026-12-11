package com.mexcai.trader

import android.content.Context
import org.json.JSONObject

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("mexc_ai_trader_prefs", Context.MODE_PRIVATE)

    fun load(): AppSettings {
        return AppSettings(
            githubOwner = prefs.getString("githubOwner", "vysochak1-collab") ?: "vysochak1-collab",
            githubRepo = prefs.getString("githubRepo", "mexc-ai-trader") ?: "mexc-ai-trader",
            githubToken = prefs.getString("githubToken", "") ?: "",
            telegramBotToken = prefs.getString("telegramBotToken", "") ?: "",
            telegramChatId = prefs.getString("telegramChatId", "") ?: "",
            telegramEnabled = prefs.getBoolean("telegramEnabled", false),
            pDirThreshold = prefs.getFloat("pDirThreshold", 0.55f).toDouble(),
            nyOpenBoost = prefs.getFloat("nyOpenBoost", 0.035f).toDouble(),
            dailyTarget = prefs.getInt("dailyTarget", 7),
            maxSlots = prefs.getInt("maxSlots", 6),
            maxSameDir = prefs.getInt("maxSameDir", 3),
            ddShieldEnabled = prefs.getBoolean("ddShieldEnabled", true),
            strictMakerFill = prefs.getBoolean("strictMakerFill", true),
            scanIntervalSec = prefs.getInt("scanIntervalSec", 60),
            pcPort = prefs.getInt("pcPort", 8765),
            pcBroadcastEnabled = prefs.getBoolean("pcBroadcastEnabled", true),
            makerDiscountPct = prefs.getFloat("makerDiscountPct", 0.0012f).toDouble(),
            watchlistCsv = prefs.getString("watchlistCsv", AppSettings.DEFAULT_WATCHLIST)
                ?: AppSettings.DEFAULT_WATCHLIST
        )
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
            pDirThreshold = o.optDouble("pDirThreshold", cur.pDirThreshold).coerceIn(0.45, 0.85),
            nyOpenBoost = o.optDouble("nyOpenBoost", cur.nyOpenBoost).coerceIn(0.0, 0.15),
            dailyTarget = o.optInt("dailyTarget", cur.dailyTarget).coerceIn(1, 25),
            maxSlots = o.optInt("maxSlots", cur.maxSlots).coerceIn(1, 12),
            maxSameDir = o.optInt("maxSameDir", cur.maxSameDir).coerceIn(1, 6),
            ddShieldEnabled = o.optBoolean("ddShieldEnabled", cur.ddShieldEnabled),
            strictMakerFill = o.optBoolean("strictMakerFill", cur.strictMakerFill),
            scanIntervalSec = o.optInt("scanIntervalSec", cur.scanIntervalSec).coerceIn(20, 600),
            pcPort = o.optInt("pcPort", cur.pcPort).coerceIn(1024, 65000),
            pcBroadcastEnabled = o.optBoolean("pcBroadcastEnabled", cur.pcBroadcastEnabled),
            makerDiscountPct = o.optDouble("makerDiscountPct", cur.makerDiscountPct).coerceIn(0.0, 0.01),
            watchlistCsv = o.optString("watchlistCsv", cur.watchlistCsv).uppercase().replace(" ", "")
        )
        prefs.edit()
            .putString("githubOwner", updated.githubOwner)
            .putString("githubRepo", updated.githubRepo)
            .putString("githubToken", updated.githubToken)
            .putString("telegramBotToken", updated.telegramBotToken)
            .putString("telegramChatId", updated.telegramChatId)
            .putBoolean("telegramEnabled", updated.telegramEnabled)
            .putFloat("pDirThreshold", updated.pDirThreshold.toFloat())
            .putFloat("nyOpenBoost", updated.nyOpenBoost.toFloat())
            .putInt("dailyTarget", updated.dailyTarget)
            .putInt("maxSlots", updated.maxSlots)
            .putInt("maxSameDir", updated.maxSameDir)
            .putBoolean("ddShieldEnabled", updated.ddShieldEnabled)
            .putBoolean("strictMakerFill", updated.strictMakerFill)
            .putInt("scanIntervalSec", updated.scanIntervalSec)
            .putInt("pcPort", updated.pcPort)
            .putBoolean("pcBroadcastEnabled", updated.pcBroadcastEnabled)
            .putFloat("makerDiscountPct", updated.makerDiscountPct.toFloat())
            .putString("watchlistCsv", updated.watchlistCsv)
            .apply()
        return updated
    }
}
