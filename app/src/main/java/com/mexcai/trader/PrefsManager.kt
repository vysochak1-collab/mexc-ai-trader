package com.mexcai.trader

import android.content.Context
import org.json.JSONObject
import java.security.SecureRandom
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

class PrefsManager(context: Context) {
    private val prefs = context.getSharedPreferences("mexc_ai_trader_prefs", Context.MODE_PRIVATE)

    private fun generateSecureToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        val sb = StringBuilder(32)
        for (b in bytes) sb.append(String.format(Locale.US, "%02x", b))
        return sb.toString()
    }

    private fun ensurePcAuthToken(): String {
        val existing = prefs.getString("pcAuthToken", "") ?: ""
        if (existing.length >= 16) return existing
        val fresh = generateSecureToken()
        prefs.edit().putString("pcAuthToken", fresh).apply()
        return fresh
    }

    fun regeneratePcAuthToken(): AppSettings {
        val fresh = generateSecureToken()
        prefs.edit().putString("pcAuthToken", fresh).apply()
        return load()
    }

    private fun watchlistKey(exchange: String): String = when (ExchangeConfig.normalize(exchange)) {
        ExchangeConfig.BYBIT -> "watchlistCsv_BYBIT"
        ExchangeConfig.BINANCE -> "watchlistCsv_BINANCE"
        else -> "watchlistCsv"
    }

    private fun loadWatchlistForExchange(exchange: String): String {
        val normEx = ExchangeConfig.normalize(exchange)
        val key = watchlistKey(normEx)
        val defaultWl = ExchangeConfig.defaultWatchlist(normEx)
        val savedWl = prefs.getString(key, "") ?: ""
        return if (savedWl.isBlank()) defaultWl else savedWl
    }

    private fun loadRisk(key: String, fallback: Double): Double {
        val v = if (prefs.contains(key)) prefs.getFloat(key, fallback.toFloat()).toDouble() else fallback
        // A Float turns 2.7 into 2.70000005: keep two decimals
        return if (v.isFinite()) (kotlin.math.round(v * 100.0) / 100.0).coerceIn(0.25, 5.0) else fallback
    }

    fun load(): AppSettings {
        val exchange = ExchangeConfig.normalize(prefs.getString("exchange", ExchangeConfig.MEXC))
        val curUtcYear = Calendar.getInstance(TimeZone.getTimeZone("UTC")).get(Calendar.YEAR)
        if (!prefs.getBoolean("migratedV289Pro3Autonomous", false)) {
            val wlKey = watchlistKey(exchange)
            val existingDep = prefs.getFloat("depositUsdt", 1000.0f).toDouble().coerceIn(10.0, 10_000_000.0)
            val existingHwm = prefs.getFloat("hwmDepositUsdt", existingDep.toFloat()).toDouble().coerceAtLeast(existingDep)
            val tok = ensurePcAuthToken()
            prefs.edit()
                .putFloat("maxRiskPct", 2.20f)
                .putFloat("maxMarginPctPerTrade", 30.0f)
                .putInt("maxSlots", 4)
                .putInt("maxSameDir", 4)
                .putInt("dailyTarget", 6)
                .putBoolean("engineS1ShortEnabled", true)
                .putBoolean("engineQ2LongEnabled", true)
                .putBoolean("useMarketEntry", true)
                .putInt("minS1Breadth4h", AiBrainEngine.S1_MIN_BREADTH)
                .putBoolean("regimeRouterEnabled", true)
                .putFloat("minVolume24hUsd", 5_000_000f)
                .putBoolean("ddBrakeEnabled", false)
                .putBoolean("engine3SlGuardEnabled", true)
                .putBoolean("coinMemoryEnabled", false)
                .putBoolean("beSlotUnlockEnabled", true)
                .putBoolean("pyramidEnabled", false)
                .putBoolean("trailingStopEnabled", true)
                .putBoolean("macroNewsGuardEnabled", true)
                .putBoolean("fundingInPnlEnabled", true)
                .putBoolean("excludeTradFi", true)
                .putBoolean("hotCoinsEnabled", true)
                .putInt("hotCoinsLimit", 150)
                .putBoolean("pcBroadcastEnabled", false)
                .putString("pcAuthToken", tok)
                .putBoolean("weeklyAutoCompoundEnabled", true)
                .putFloat("weeklyCompoundSharePct", 40.0f)
                .putBoolean("annualVaultTransferEnabled", true)
                .putFloat("annualVaultTransferPct", 70.0f)
                .putInt("lastAnnualVaultTransferYear", curUtcYear)
                .putFloat("hwmDepositUsdt", existingHwm.toFloat())
                .putFloat("dailyLossCapR", 4.0f)
                .putFloat("dailyLossCapPct", 10.0f)
                .putString(wlKey, ExchangeConfig.defaultWatchlist(exchange))
                .putBoolean("migratedV287CoinMemory120d", true)
                .putBoolean("migratedV289Pro3Autonomous", true)
                .putBoolean("migratedV289SpotFix22_60_70", true)
                .apply()
        }
        if (!prefs.getBoolean("migratedV289SpotFix22_60_70", false)) {
            val savedYear = prefs.getInt("lastAnnualVaultTransferYear", 0)
            prefs.edit()
                .putFloat("maxRiskPct", 2.20f)
                .putBoolean("weeklyAutoCompoundEnabled", true)
                .putFloat("weeklyCompoundSharePct", 40.0f)
                .putBoolean("annualVaultTransferEnabled", true)
                .putFloat("annualVaultTransferPct", 70.0f)
                .putInt("lastAnnualVaultTransferYear", if (savedYear > 0) savedYear else curUtcYear)
                .putBoolean("migratedV289SpotFix22_60_70", true)
                .apply()
        }
        val savedWl = loadWatchlistForExchange(exchange)
        val dep = prefs.getFloat("depositUsdt", 1000.0f).toDouble().coerceIn(10.0, 10_000_000.0)
        val hwm = prefs.getFloat("hwmDepositUsdt", dep.toFloat()).toDouble().coerceIn(10.0, 10_000_000.0)
        val shareRaw = prefs.getFloat("weeklyCompoundSharePct", 40.0f).toDouble()
        val normShare = if (shareRaw.isFinite()) shareRaw.coerceIn(25.0, 100.0) else 40.0
        val pcTok = ensurePcAuthToken()
        val oldRisk = AppSettings.splitOldRisk(prefs.getFloat("maxRiskPct", 2.20f).toDouble())

        return AppSettings(
            exchange = exchange,
            githubOwner = prefs.getString("githubOwner", "vysochak1-collab") ?: "vysochak1-collab",
            githubRepo = prefs.getString("githubRepo", "mexc-ai-trader") ?: "mexc-ai-trader",
            githubToken = prefs.getString("githubToken", "") ?: "",
            telegramBotToken = prefs.getString("telegramBotToken", "") ?: "",
            telegramChatId = prefs.getString("telegramChatId", "") ?: "",
            telegramEnabled = prefs.getBoolean("telegramEnabled", false),
            depositUsdt = dep,
            vaultUsdt = prefs.getFloat("vaultUsdt", 0.0f).toDouble().coerceIn(0.0, 100_000_000.0),
            hwmDepositUsdt = hwm,
            riskS1Pct = loadRisk("riskS1Pct", oldRisk.first),
            riskC4Pct = loadRisk("riskC4Pct", oldRisk.second),
            maxLeverage = prefs.getInt("maxLeverage", 20).coerceIn(1, 50),
            maxMarginPctPerTrade = prefs.getFloat("maxMarginPctPerTrade", 30.0f).toDouble().coerceIn(5.0, 50.0),
            engineS1ShortEnabled = true,
            engineQ2LongEnabled = true,
            useMarketEntry = true,
            minS1Breadth4h = AiBrainEngine.S1_MIN_BREADTH,
            regimeRouterEnabled = true,
            ddBrakeEnabled = false,
            engine3SlGuardEnabled = true,
            coinMemoryEnabled = false,
            coinMemoryWindowDays = 120,
            coinMemoryMaxConsecSl = 2,
            beSlotUnlockEnabled = true,
            pyramidEnabled = false,
            trailingStopEnabled = true,
            dailyTarget = prefs.getInt("dailyTarget", 6).coerceIn(1, 25),
            maxSlots = prefs.getInt("maxSlots", 4).coerceIn(1, 10),
            maxSameDir = prefs.getInt("maxSameDir", 4).coerceIn(1, 5),
            strictMakerFill = true,
            hotCoinsEnabled = true,
            hotCoinsLimit = 150,
            maxSpreadPct = 0.12,
            minVolume24hUsd = 5_000_000.0,
            excludeTradFi = true,
            dailyLossCapEnabled = prefs.getBoolean("dailyLossCapEnabled", true),
            dailyLossCapR = prefs.getFloat("dailyLossCapR", 4.0f).toDouble().coerceIn(1.0, 12.0),
            dailyLossCapPct = prefs.getFloat("dailyLossCapPct", 10.0f).toDouble().coerceIn(1.0, 25.0),
            weeklyAutoCompoundEnabled = prefs.getBoolean("weeklyAutoCompoundEnabled", true),
            weeklyCompoundSharePct = normShare,
            lastWeeklyCompoundKey = prefs.getString("lastWeeklyCompoundKey", "") ?: "",
            lastWeeklyAddedUsdt = prefs.getFloat("lastWeeklyAddedUsdt", 0.0f).toDouble(),
            lastWeeklyVaultAddedUsdt = prefs.getFloat("lastWeeklyVaultAddedUsdt", 0.0f).toDouble(),
            lastWeeklyCompoundAt = prefs.getLong("lastWeeklyCompoundAt", 0L),
            annualVaultTransferEnabled = prefs.getBoolean("annualVaultTransferEnabled", true),
            annualVaultTransferPct = prefs.getFloat("annualVaultTransferPct", 70.0f).toDouble().coerceIn(0.0, 100.0),
            lastAnnualVaultTransferYear = prefs.getInt("lastAnnualVaultTransferYear", 0),
            lastAnnualVaultMovedUsdt = prefs.getFloat("lastAnnualVaultMovedUsdt", 0.0f).toDouble(),
            maxWorkingDepositUsdt = prefs.getFloat("maxWorkingDepositUsdt", 0.0f).toDouble().coerceIn(0.0, 10_000_000.0),
            macroNewsGuardEnabled = prefs.getBoolean("macroNewsGuardEnabled", true),
            sleepGuardEnabled = prefs.getBoolean("sleepGuardEnabled", false),
            nightAlarmEnabled = prefs.getBoolean("nightAlarmEnabled", true),
            safeProfileEnabled = prefs.getBoolean("safeProfileEnabled", false),
            c4CalmRiskEnabled = prefs.getBoolean("c4CalmRiskEnabled", true),
            nightStopsFrozen = prefs.getBoolean("nightStopsFrozen", true),
            declineRulesEnabled = prefs.getBoolean("declineRulesEnabled", true),
            spotSkipC4Count = prefs.getInt("spotSkipC4Count", AppSettings.DEFAULT_SPOT_SKIP_C4).coerceIn(0, 9),
            fundingInPnlEnabled = prefs.getBoolean("fundingInPnlEnabled", true),
            autoRestartOnBoot = prefs.getBoolean("autoRestartOnBoot", true),
            scanIntervalSec = prefs.getInt("scanIntervalSec", 60).coerceIn(20, 600),
            pcPort = prefs.getInt("pcPort", 8765).coerceIn(1024, 65000),
            pcBroadcastEnabled = prefs.getBoolean("pcBroadcastEnabled", false),
            pcAuthToken = pcTok,
            watchlistCsv = savedWl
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

    fun getSpotSchmittOn(): Boolean = prefs.getBoolean("pro3SpotSchmittOn", false)

    fun setSpotSchmittOn(on: Boolean) {
        prefs.edit().putBoolean("pro3SpotSchmittOn", on).apply()
    }

    /** Active strategy at the last scan, so a change that happened while the app was off is still announced. */
    fun getLastBaton(): String = prefs.getString("pro3LastBaton", "") ?: ""

    fun setLastBaton(baton: String) {
        prefs.edit().putString("pro3LastBaton", baton).apply()
    }

    /** > 0: the running Spot cycle was skipped because that many Turtle-C4 trades were open when it started. */
    fun getSpotSkippedC4(): Int = prefs.getInt("pro3SpotSkippedC4", 0)

    fun setSpotSkippedC4(openC4: Int) {
        prefs.edit().putInt("pro3SpotSkippedC4", openC4).apply()
    }

    fun getLastUpdateCheckMs(): Long = prefs.getLong("lastUpdateCheckMs", 0L)

    fun setLastUpdateCheckMs(ts: Long) {
        prefs.edit().putLong("lastUpdateCheckMs", ts).apply()
    }

    fun getLastNotifiedUpdate(): String = prefs.getString("lastNotifiedUpdate", "") ?: ""

    fun setLastNotifiedUpdate(version: String) {
        prefs.edit().putString("lastNotifiedUpdate", version).apply()
    }

    /** Coins and order plan frozen at the moment the Spot trigger fired (v28.11). */
    fun getSpotHeld(): List<String> =
        (prefs.getString("pro3SpotHeldCsv", "") ?: "").split(",").filter { it.isNotBlank() }

    fun getSpotEntryPlan(): String = prefs.getString("pro3SpotEntryPlan", "") ?: ""

    fun setSpotHeld(symbols: List<String>, entryPlan: String) {
        prefs.edit()
            .putString("pro3SpotHeldCsv", symbols.joinToString(","))
            .putString("pro3SpotEntryPlan", entryPlan)
            .putString("pro3SpotAlertedCsv", "")
            .apply()
    }

    fun getSpotAlerted(): Set<String> =
        (prefs.getString("pro3SpotAlertedCsv", "") ?: "").split(",").filter { it.isNotBlank() }.toSet()

    fun addSpotAlerted(symbols: List<String>) {
        prefs.edit().putString("pro3SpotAlertedCsv", (getSpotAlerted() + symbols).joinToString(",")).apply()
    }

    /** Settings, money and the running Spot cycle for the backup file. Tokens are never written there. */
    fun exportState(): JSONObject = JSONObject().apply {
        put("settings", load().toJson(includeSecrets = false))
        put("spotOn", getSpotSchmittOn())
        put("spotHeld", prefs.getString("pro3SpotHeldCsv", "") ?: "")
        put("spotPlan", getSpotEntryPlan())
        put("spotAlerted", prefs.getString("pro3SpotAlertedCsv", "") ?: "")
        put("spotSkippedC4", getSpotSkippedC4())
    }

    /** Counterpart of [exportState]. The exchange, its coin list and the PC bridge stay as they are on this phone. */
    fun restoreState(state: JSONObject): AppSettings {
        val o = JSONObject((state.optJSONObject("settings") ?: return load()).toString())
        for (k in listOf("exchange", "watchlistCsv", "pcBroadcastEnabled", "pcPort")) o.remove(k)
        val cur = saveFromJson(o.toString())
        prefs.edit()
            .putString("lastWeeklyCompoundKey", o.optString("lastWeeklyCompoundKey", ""))
            .putFloat("lastWeeklyAddedUsdt", o.optDouble("lastWeeklyAddedUsdt", 0.0).toFloat())
            .putFloat("lastWeeklyVaultAddedUsdt", o.optDouble("lastWeeklyVaultAddedUsdt", 0.0).toFloat())
            .putLong("lastWeeklyCompoundAt", o.optLong("lastWeeklyCompoundAt", 0L))
            .putInt("lastAnnualVaultTransferYear", o.optInt("lastAnnualVaultTransferYear", cur.lastAnnualVaultTransferYear))
            .putFloat("lastAnnualVaultMovedUsdt", o.optDouble("lastAnnualVaultMovedUsdt", 0.0).toFloat())
            .putBoolean("pro3SpotSchmittOn", state.optBoolean("spotOn", false))
            .putString("pro3SpotHeldCsv", state.optString("spotHeld", ""))
            .putString("pro3SpotEntryPlan", state.optString("spotPlan", ""))
            .putString("pro3SpotAlertedCsv", state.optString("spotAlerted", ""))
            .putInt("pro3SpotSkippedC4", state.optInt("spotSkippedC4", 0))
            .apply()
        return load()
    }

    /** The deposit typed by hand already contains the result of this month: it must not be booked a second time. */
    fun markMonthSettled(monthKey: String) {
        prefs.edit()
            .putString("lastWeeklyCompoundKey", monthKey)
            .putFloat("lastWeeklyAddedUsdt", 0f)
            .putFloat("lastWeeklyVaultAddedUsdt", 0f)
            .apply()
    }

    fun wasScannerRunning(): Boolean = prefs.getBoolean("wasScannerRunning", false)

    fun updateDeposit(amountUsdt: Double): AppSettings {
        val cur = load()
        val safe = if (amountUsdt.isFinite()) amountUsdt.coerceIn(10.0, 10_000_000.0) else cur.depositUsdt
        val nextHwm = if (safe > cur.hwmDepositUsdt) safe else cur.hwmDepositUsdt
        prefs.edit()
            .putFloat("depositUsdt", safe.toFloat())
            .putFloat("hwmDepositUsdt", nextHwm.toFloat())
            .apply()
        return load()
    }

    private fun normCeiling(raw: Double): Double =
        if (raw.isFinite() && raw >= AppSettings.MIN_DEPOSIT_CEILING) raw.coerceAtMost(10_000_000.0) else 0.0

    fun updateMaxWorkingDeposit(amountUsdt: Double): AppSettings {
        prefs.edit().putFloat("maxWorkingDepositUsdt", normCeiling(amountUsdt).toFloat()).apply()
        return load()
    }

    /**
     * v28.12: books the part of the working deposit above the ceiling into the Safe. The last monthly settlement is
     * shifted by the same amount, so "correct the last month" still starts from the right deposit and Safe.
     */
    fun recordCeilingMove(moved: Double, newDepositUsdt: Double, newVaultUsdt: Double, newHwmUsdt: Double): AppSettings {
        val cur = load()
        val e = prefs.edit()
            .putFloat("depositUsdt", newDepositUsdt.toFloat())
            .putFloat("vaultUsdt", newVaultUsdt.toFloat())
            .putFloat("hwmDepositUsdt", newHwmUsdt.toFloat())
        if (cur.lastWeeklyCompoundKey.isNotBlank()) {
            e.putFloat("lastWeeklyAddedUsdt", (cur.lastWeeklyAddedUsdt - moved).toFloat())
            e.putFloat("lastWeeklyVaultAddedUsdt", (cur.lastWeeklyVaultAddedUsdt + moved).toFloat())
        }
        e.apply()
        return load()
    }

    fun updateReinvestShare(sharePct: Double): AppSettings {
        val norm = if (sharePct.isFinite()) sharePct.coerceIn(25.0, 100.0) else 40.0
        prefs.edit().putFloat("weeklyCompoundSharePct", norm.toFloat()).apply()
        return load()
    }

    fun updateVaultUsdt(vaultUsdt: Double): AppSettings {
        val safe = if (vaultUsdt.isFinite()) vaultUsdt.coerceIn(0.0, 100_000_000.0) else 0.0
        prefs.edit().putFloat("vaultUsdt", safe.toFloat()).apply()
        return load()
    }

    fun updateEngineToggle(engine: String, enabled: Boolean): AppSettings {
        val key = when (engine.uppercase(Locale.US)) {
            "S1_SHORT" -> "engineS1ShortEnabled"
            "Q2_LONG_BO" -> "engineQ2LongEnabled"
            else -> return load()
        }
        prefs.edit().putBoolean(key, enabled).apply()
        return load()
    }

    fun setPcBroadcastEnabled(enabled: Boolean): AppSettings {
        prefs.edit().putBoolean("pcBroadcastEnabled", enabled).apply()
        return load()
    }

    fun resetHwmToCurrentDeposit(): AppSettings {
        val cur = load()
        prefs.edit().putFloat("hwmDepositUsdt", cur.depositUsdt.toFloat()).apply()
        return load()
    }

    fun recordAnnualVaultTransfer(
        year: Int,
        movedUsdt: Double,
        newDepositUsdt: Double,
        newVaultUsdt: Double,
        newHwmUsdt: Double
    ): AppSettings {
        val cur = load()
        val safeDep = if (newDepositUsdt.isFinite()) newDepositUsdt.coerceIn(10.0, 10_000_000.0) else cur.depositUsdt
        val safeVault = if (newVaultUsdt.isFinite()) newVaultUsdt.coerceIn(0.0, 100_000_000.0) else cur.vaultUsdt
        val safeHwm = if (newHwmUsdt.isFinite()) newHwmUsdt.coerceIn(10.0, 10_000_000.0) else maxOf(cur.hwmDepositUsdt, safeDep)
        val safeMoved = if (movedUsdt.isFinite()) movedUsdt.coerceAtLeast(0.0) else 0.0
        prefs.edit()
            .putFloat("depositUsdt", safeDep.toFloat())
            .putFloat("vaultUsdt", safeVault.toFloat())
            .putFloat("hwmDepositUsdt", safeHwm.toFloat())
            .putInt("lastAnnualVaultTransferYear", year)
            .putFloat("lastAnnualVaultMovedUsdt", safeMoved.toFloat())
            .apply()
        return load()
    }

    fun recordMonthlyHwmCompound(
        monthKey: String,
        addedToDepositUsdt: Double,
        addedToVaultUsdt: Double,
        newDepositUsdt: Double,
        newVaultUsdt: Double,
        newHwmUsdt: Double
    ): AppSettings {
        val safeDep = if (newDepositUsdt.isFinite()) newDepositUsdt.coerceIn(10.0, 10_000_000.0) else load().depositUsdt
        val safeVault = if (newVaultUsdt.isFinite()) newVaultUsdt.coerceIn(0.0, 100_000_000.0) else load().vaultUsdt
        val safeHwm = if (newHwmUsdt.isFinite()) newHwmUsdt.coerceIn(10.0, 10_000_000.0) else safeDep
        prefs.edit()
            .putFloat("depositUsdt", safeDep.toFloat())
            .putFloat("vaultUsdt", safeVault.toFloat())
            .putFloat("hwmDepositUsdt", safeHwm.toFloat())
            .putString("lastWeeklyCompoundKey", monthKey)
            .putFloat("lastWeeklyAddedUsdt", addedToDepositUsdt.toFloat())
            .putFloat("lastWeeklyVaultAddedUsdt", addedToVaultUsdt.toFloat())
            .putLong("lastWeeklyCompoundAt", System.currentTimeMillis())
            .apply()
        return load()
    }

    fun resetToDefaultWatchlist(): AppSettings {
        val ex = ExchangeConfig.normalize(prefs.getString("exchange", ExchangeConfig.MEXC))
        prefs.edit()
            .putString(watchlistKey(ex), ExchangeConfig.defaultWatchlist(ex))
            .putBoolean("excludeTradFi", true)
            .apply()
        return load()
    }

    private fun readRisk(o: JSONObject, key: String, fallback: Double): Double {
        val v = o.optDouble(key, fallback)
        return if (v.isFinite() && v > 0.0) (kotlin.math.round(v * 100.0) / 100.0).coerceIn(0.25, 5.0) else fallback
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
        val nextDep = o.optDouble("depositUsdt", cur.depositUsdt).coerceIn(10.0, 10_000_000.0)
        val nextVault = o.optDouble("vaultUsdt", cur.vaultUsdt).coerceIn(0.0, 100_000_000.0)
        val nextHwm = o.optDouble("hwmDepositUsdt", maxOf(cur.hwmDepositUsdt, nextDep)).coerceIn(10.0, 10_000_000.0)
        val rawShare = o.optDouble("weeklyCompoundSharePct", cur.weeklyCompoundSharePct)
        val normShare = if (rawShare.isFinite()) rawShare.coerceIn(25.0, 100.0) else cur.weeklyCompoundSharePct
        val rawAnnPct = o.optDouble("annualVaultTransferPct", cur.annualVaultTransferPct)
        val normAnnPct = if (rawAnnPct.isFinite()) rawAnnPct.coerceIn(0.0, 100.0) else cur.annualVaultTransferPct
        val rawMaxWork = o.optDouble("maxWorkingDepositUsdt", cur.maxWorkingDepositUsdt)
        val normMaxWork = normCeiling(rawMaxWork)
        // A backup of v28.12 still holds the single risk number
        val oldRisk = if (o.has("maxRiskPct")) AppSettings.splitOldRisk(o.optDouble("maxRiskPct", 2.2)) else null

        val updated = AppSettings(
            exchange = nextExchange,
            githubOwner = o.optString("githubOwner", cur.githubOwner).trim(),
            githubRepo = o.optString("githubRepo", cur.githubRepo).trim(),
            githubToken = o.optString("githubToken", cur.githubToken).trim(),
            telegramBotToken = o.optString("telegramBotToken", cur.telegramBotToken).filterNot { it.isWhitespace() }.let { t ->
                if (t.startsWith("bot", true) && t.length > 10 && t[3].isDigit()) t.substring(3) else t
            },
            telegramChatId = o.optString("telegramChatId", cur.telegramChatId).filterNot { it.isWhitespace() },
            telegramEnabled = o.optBoolean("telegramEnabled", cur.telegramEnabled),
            depositUsdt = nextDep,
            vaultUsdt = nextVault,
            hwmDepositUsdt = nextHwm,
            riskS1Pct = readRisk(o, "riskS1Pct", oldRisk?.first ?: cur.riskS1Pct),
            riskC4Pct = readRisk(o, "riskC4Pct", oldRisk?.second ?: cur.riskC4Pct),
            maxLeverage = o.optInt("maxLeverage", cur.maxLeverage).coerceIn(1, 50),
            maxMarginPctPerTrade = o.optDouble("maxMarginPctPerTrade", cur.maxMarginPctPerTrade).coerceIn(5.0, 50.0),
            engineS1ShortEnabled = o.optBoolean("engineS1ShortEnabled", cur.engineS1ShortEnabled),
            engineQ2LongEnabled = o.optBoolean("engineQ2LongEnabled", cur.engineQ2LongEnabled),
            useMarketEntry = o.optBoolean("useMarketEntry", cur.useMarketEntry),
            minS1Breadth4h = cur.minS1Breadth4h, // part of the strategy: a backup of an older version must not bring its 3 back
            regimeRouterEnabled = o.optBoolean("regimeRouterEnabled", cur.regimeRouterEnabled),
            ddBrakeEnabled = o.optBoolean("ddBrakeEnabled", cur.ddBrakeEnabled),
            engine3SlGuardEnabled = o.optBoolean("engine3SlGuardEnabled", cur.engine3SlGuardEnabled),
            coinMemoryEnabled = o.optBoolean("coinMemoryEnabled", cur.coinMemoryEnabled),
            coinMemoryWindowDays = o.optInt("coinMemoryWindowDays", cur.coinMemoryWindowDays).coerceIn(30, 365),
            coinMemoryMaxConsecSl = o.optInt("coinMemoryMaxConsecSl", cur.coinMemoryMaxConsecSl).coerceIn(2, 5),
            beSlotUnlockEnabled = o.optBoolean("beSlotUnlockEnabled", cur.beSlotUnlockEnabled),
            pyramidEnabled = o.optBoolean("pyramidEnabled", cur.pyramidEnabled),
            trailingStopEnabled = o.optBoolean("trailingStopEnabled", cur.trailingStopEnabled),
            dailyTarget = o.optInt("dailyTarget", cur.dailyTarget).coerceIn(1, 25),
            maxSlots = o.optInt("maxSlots", cur.maxSlots).coerceIn(1, 10),
            maxSameDir = o.optInt("maxSameDir", cur.maxSameDir).coerceIn(1, 5),
            strictMakerFill = o.optBoolean("strictMakerFill", cur.strictMakerFill),
            hotCoinsEnabled = o.optBoolean("hotCoinsEnabled", cur.hotCoinsEnabled),
            hotCoinsLimit = o.optInt("hotCoinsLimit", cur.hotCoinsLimit).coerceIn(0, 200),
            maxSpreadPct = o.optDouble("maxSpreadPct", cur.maxSpreadPct).coerceIn(0.03, 0.50),
            minVolume24hUsd = o.optDouble("minVolume24hUsd", cur.minVolume24hUsd).coerceIn(1_000_000.0, 200_000_000.0),
            excludeTradFi = o.optBoolean("excludeTradFi", cur.excludeTradFi),
            dailyLossCapEnabled = o.optBoolean("dailyLossCapEnabled", cur.dailyLossCapEnabled),
            dailyLossCapR = o.optDouble("dailyLossCapR", cur.dailyLossCapR).coerceIn(1.0, 12.0),
            dailyLossCapPct = o.optDouble("dailyLossCapPct", cur.dailyLossCapPct).coerceIn(1.0, 25.0),
            weeklyAutoCompoundEnabled = o.optBoolean("weeklyAutoCompoundEnabled", cur.weeklyAutoCompoundEnabled),
            weeklyCompoundSharePct = normShare,
            lastWeeklyCompoundKey = cur.lastWeeklyCompoundKey,
            lastWeeklyAddedUsdt = cur.lastWeeklyAddedUsdt,
            lastWeeklyVaultAddedUsdt = cur.lastWeeklyVaultAddedUsdt,
            lastWeeklyCompoundAt = cur.lastWeeklyCompoundAt,
            annualVaultTransferEnabled = o.optBoolean("annualVaultTransferEnabled", cur.annualVaultTransferEnabled),
            annualVaultTransferPct = normAnnPct,
            lastAnnualVaultTransferYear = cur.lastAnnualVaultTransferYear,
            lastAnnualVaultMovedUsdt = cur.lastAnnualVaultMovedUsdt,
            maxWorkingDepositUsdt = normMaxWork,
            macroNewsGuardEnabled = o.optBoolean("macroNewsGuardEnabled", cur.macroNewsGuardEnabled),
            sleepGuardEnabled = o.optBoolean("sleepGuardEnabled", cur.sleepGuardEnabled),
            nightAlarmEnabled = o.optBoolean("nightAlarmEnabled", cur.nightAlarmEnabled),
            safeProfileEnabled = o.optBoolean("safeProfileEnabled", cur.safeProfileEnabled),
            c4CalmRiskEnabled = o.optBoolean("c4CalmRiskEnabled", cur.c4CalmRiskEnabled),
            nightStopsFrozen = o.optBoolean("nightStopsFrozen", cur.nightStopsFrozen),
            declineRulesEnabled = o.optBoolean("declineRulesEnabled", cur.declineRulesEnabled),
            spotSkipC4Count = o.optInt("spotSkipC4Count", cur.spotSkipC4Count).coerceIn(0, 9),
            fundingInPnlEnabled = o.optBoolean("fundingInPnlEnabled", cur.fundingInPnlEnabled),
            autoRestartOnBoot = o.optBoolean("autoRestartOnBoot", cur.autoRestartOnBoot),
            scanIntervalSec = o.optInt("scanIntervalSec", cur.scanIntervalSec).coerceIn(20, 600),
            pcPort = o.optInt("pcPort", cur.pcPort).coerceIn(1024, 65000),
            pcBroadcastEnabled = o.optBoolean("pcBroadcastEnabled", cur.pcBroadcastEnabled),
            pcAuthToken = cur.pcAuthToken,
            watchlistCsv = resolvedWl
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
            .putFloat("vaultUsdt", updated.vaultUsdt.toFloat())
            .putFloat("hwmDepositUsdt", updated.hwmDepositUsdt.toFloat())
            .putFloat("riskS1Pct", updated.riskS1Pct.toFloat())
            .putFloat("riskC4Pct", updated.riskC4Pct.toFloat())
            .putInt("maxLeverage", updated.maxLeverage)
            .putFloat("maxMarginPctPerTrade", updated.maxMarginPctPerTrade.toFloat())
            .putBoolean("engineS1ShortEnabled", updated.engineS1ShortEnabled)
            .putBoolean("engineQ2LongEnabled", updated.engineQ2LongEnabled)
            .putBoolean("useMarketEntry", updated.useMarketEntry)
            .putInt("minS1Breadth4h", updated.minS1Breadth4h)
            .putBoolean("regimeRouterEnabled", updated.regimeRouterEnabled)
            .putBoolean("ddBrakeEnabled", updated.ddBrakeEnabled)
            .putBoolean("engine3SlGuardEnabled", updated.engine3SlGuardEnabled)
            .putBoolean("coinMemoryEnabled", updated.coinMemoryEnabled)
            .putInt("coinMemoryWindowDays", updated.coinMemoryWindowDays)
            .putInt("coinMemoryMaxConsecSl", updated.coinMemoryMaxConsecSl)
            .putBoolean("beSlotUnlockEnabled", updated.beSlotUnlockEnabled)
            .putBoolean("pyramidEnabled", updated.pyramidEnabled)
            .putBoolean("trailingStopEnabled", updated.trailingStopEnabled)
            .putInt("dailyTarget", updated.dailyTarget)
            .putInt("maxSlots", updated.maxSlots)
            .putInt("maxSameDir", updated.maxSameDir)
            .putBoolean("strictMakerFill", updated.strictMakerFill)
            .putBoolean("hotCoinsEnabled", updated.hotCoinsEnabled)
            .putInt("hotCoinsLimit", updated.hotCoinsLimit)
            .putFloat("maxSpreadPct", updated.maxSpreadPct.toFloat())
            .putFloat("minVolume24hUsd", updated.minVolume24hUsd.toFloat())
            .putBoolean("excludeTradFi", updated.excludeTradFi)
            .putBoolean("dailyLossCapEnabled", updated.dailyLossCapEnabled)
            .putFloat("dailyLossCapR", updated.dailyLossCapR.toFloat())
            .putFloat("dailyLossCapPct", updated.dailyLossCapPct.toFloat())
            .putBoolean("weeklyAutoCompoundEnabled", updated.weeklyAutoCompoundEnabled)
            .putFloat("weeklyCompoundSharePct", updated.weeklyCompoundSharePct.toFloat())
            .putBoolean("annualVaultTransferEnabled", updated.annualVaultTransferEnabled)
            .putFloat("annualVaultTransferPct", updated.annualVaultTransferPct.toFloat())
            .putFloat("maxWorkingDepositUsdt", updated.maxWorkingDepositUsdt.toFloat())
            .putBoolean("macroNewsGuardEnabled", updated.macroNewsGuardEnabled)
            .putBoolean("sleepGuardEnabled", updated.sleepGuardEnabled)
            .putBoolean("nightAlarmEnabled", updated.nightAlarmEnabled)
            .putBoolean("safeProfileEnabled", updated.safeProfileEnabled)
            .putBoolean("c4CalmRiskEnabled", updated.c4CalmRiskEnabled)
            .putBoolean("nightStopsFrozen", updated.nightStopsFrozen)
            .putBoolean("declineRulesEnabled", updated.declineRulesEnabled)
            .putInt("spotSkipC4Count", updated.spotSkipC4Count)
            .putBoolean("fundingInPnlEnabled", updated.fundingInPnlEnabled)
            .putBoolean("autoRestartOnBoot", updated.autoRestartOnBoot)
            .putInt("scanIntervalSec", updated.scanIntervalSec)
            .putInt("pcPort", updated.pcPort)
            .putBoolean("pcBroadcastEnabled", updated.pcBroadcastEnabled)
            .putString(watchlistKey(updated.exchange), updated.watchlistCsv)
            .apply()
        return updated
    }
}
