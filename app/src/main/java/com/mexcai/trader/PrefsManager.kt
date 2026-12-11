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
            (savedWl.startsWith("BTCUSDT,ETHUSDT,SOLUSDT") && !prefs.getBoolean("migratedMidCapWl", false)) ||
            (savedWl == AppSettings.LEGACY_35_WATCHLIST && !prefs.getBoolean("migratedOpt75Wl", false)) ||
            (savedWl == AppSettings.LEGACY_45_WATCHLIST && !prefs.getBoolean("migratedOpt75Wl", false))
        ) {
            savedWl = AppSettings.DEFAULT_WATCHLIST
            prefs.edit()
                .putString("watchlistCsv", savedWl)
                .putBoolean("migratedMidCapWl", true)
                .putBoolean("migratedOpt45Wl", true)
                .putBoolean("migratedOpt75Wl", true)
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
            rrMode = run {
                val raw = prefs.getString("rrMode", "AUTO") ?: "AUTO"
                if (raw == "HYBRID" && !prefs.getBoolean("migratedAutoRegime", false)) {
                    prefs.edit().putString("rrMode", "AUTO").putBoolean("migratedAutoRegime", true).apply()
                    "AUTO"
                } else if (raw == "P_S86" || raw == "HYBRID" || raw == "AUTO") raw else "AUTO"
            },
            s2TargetRr = prefs.getFloat("s2TargetRr", 3.0f).toDouble().coerceIn(2.5, 4.5),
            pDirThreshold = prefs.getFloat("pDirThreshold", 0.55f).toDouble(),
            nyOpenBoost = prefs.getFloat("nyOpenBoost", 0.035f).toDouble(),
            dailyTarget = prefs.getInt("dailyTarget", 7),
            maxSlots = prefs.getInt("maxSlots", 6),
            maxSameDir = prefs.getInt("maxSameDir", 3),
            ddShieldEnabled = prefs.getBoolean("ddShieldEnabled", true),
            strictMakerFill = prefs.getBoolean("strictMakerFill", true),
            sniperBypassEnabled = prefs.getBoolean("sniperBypassEnabled", true),
            liqSweepEnabled = prefs.getBoolean("liqSweepEnabled", true),
            liqSlShieldEnabled = prefs.getBoolean("liqSlShieldEnabled", true),
            hotCoinsEnabled = prefs.getBoolean("hotCoinsEnabled", true),
            hotCoinsLimit = prefs.getInt("hotCoinsLimit", 25).coerceIn(0, 40),
            m15KnifeGuardEnabled = prefs.getBoolean("m15KnifeGuardEnabled", true),
            maxSpreadPct = prefs.getFloat("maxSpreadPct", 0.12f).toDouble().coerceIn(0.03, 0.50),
            minVolume24hUsd = prefs.getFloat("minVolume24hUsd", 15_000_000f).toDouble().coerceIn(1_000_000.0, 200_000_000.0),
            excludeMajorsAndTradFi = prefs.getBoolean("excludeMajorsAndTradFi", true),
            btcCorrGuardEnabled = prefs.getBoolean("btcCorrGuardEnabled", true),
            wsBtcIntraGuardEnabled = prefs.getBoolean("wsBtcIntraGuardEnabled", true),
            maxDirBtcBeta = prefs.getFloat("maxDirBtcBeta", 2.65f).toDouble().coerceIn(1.2, 6.0),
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
            hotCoinsLimit = o.optInt("hotCoinsLimit", cur.hotCoinsLimit).coerceIn(0, 40),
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
            .putString("watchlistCsv", updated.watchlistCsv)
            .putBoolean("migratedMidCapWl", true)
            .apply()
        return updated
    }
}
