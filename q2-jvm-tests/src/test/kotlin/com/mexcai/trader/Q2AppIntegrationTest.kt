package com.mexcai.trader

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Зміни в існуючих файлах застосунку: налаштування, ризик, журнал, Telegram, допоміжні методи сигналу. */
class Q2AppIntegrationTest {
    // ------------------------------------------------------------------ SharedPreferences у пам'яті
    private class MemPrefs : SharedPreferences {
        val m = HashMap<String, Any?>()
        override fun getString(key: String, defValue: String?): String? = (m[key] as String?) ?: defValue
        override fun getBoolean(key: String, defValue: Boolean): Boolean = (m[key] as Boolean?) ?: defValue
        override fun getInt(key: String, defValue: Int): Int = (m[key] as Int?) ?: defValue
        override fun getLong(key: String, defValue: Long): Long = (m[key] as Long?) ?: defValue
        override fun getFloat(key: String, defValue: Float): Float = (m[key] as Float?) ?: defValue
        override fun contains(key: String): Boolean = m.containsKey(key)
        override fun getAll(): MutableMap<String, *> = HashMap(m)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            val pending = HashMap<String, Any?>()
            val removed = HashSet<String>()
            override fun putString(key: String, value: String?) = apply { pending[key] = value }
            override fun putBoolean(key: String, value: Boolean) = apply { pending[key] = value }
            override fun putInt(key: String, value: Int) = apply { pending[key] = value }
            override fun putLong(key: String, value: Long) = apply { pending[key] = value }
            override fun putFloat(key: String, value: Float) = apply { pending[key] = value }
            override fun remove(key: String) = apply { removed.add(key) }
            override fun clear() = apply { m.clear() }
            override fun commit(): Boolean { flush(); return true }
            override fun apply() { flush() }
            private fun flush() { for (k in removed) m.remove(k); m.putAll(pending) }
        }
    }

    private class MemContext(val dir: File) : Context() {
        val prefs = MemPrefs()
        override fun getFilesDir(): File = dir
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = prefs
    }

    private fun tmpDir(): File = Files.createTempDirectory("q2journal").toFile().also { it.deleteOnExit() }

    private val sigObj = Q2Signal("SOL_USDT", 1_700_000_000L, 0.1, 100.0, 0.02, 97.9216, 3.5, 5e6, 2.0, 1e9, 3)

    private fun record(sym: String = "SOLUSDT", mexc: String = "SOL_USDT", now: Long = System.currentTimeMillis()): SignalRecord =
        Q2SignalFactory.build(sigObj.copy(mexcSymbol = mexc), 100.0, null, 0.03, AppSettings(), DdBrakeStatus(), emptyMap(), "SIDEWAYS_CHOP", "LONDON", now)
            .also { assertEquals(sym, it.symbol) }

    // ------------------------------------------------------------------ налаштування
    @Test
    fun q2IsOffByDefaultAndOtherEnginesStayOn() {
        val s = AppSettings()
        assertFalse(s.engineQ2LongEnabled)
        assertFalse(s.toJson().getBoolean("engineQ2LongEnabled"))
        val loaded = PrefsManager(MemContext(tmpDir())).load()
        assertFalse(loaded.engineQ2LongEnabled)
        assertTrue(loaded.engineS1ShortEnabled && loaded.engineFlagLongEnabled && loaded.engineB2FlushEnabled)
    }

    @Test
    fun toggleIsPersistedAcrossInstancesAndDoesNotTouchOtherEngines() {
        val ctx = MemContext(tmpDir())
        val p = PrefsManager(ctx)
        val on = p.updateEngineToggle("Q2_LONG_BO", true)
        assertTrue(on.engineQ2LongEnabled)
        assertTrue(on.engineS1ShortEnabled && on.engineFlagLongEnabled && on.engineB2FlushEnabled)
        assertTrue("новий екземпляр бачить збережене", PrefsManager(ctx).load().engineQ2LongEnabled)
        assertFalse(p.updateEngineToggle("q2_long_bo", false).engineQ2LongEnabled)
        assertFalse(PrefsManager(ctx).load().engineQ2LongEnabled)
        // інші двигуни вмикаються/вимикаються як раніше
        assertFalse(p.updateEngineToggle("S1_SHORT", false).engineS1ShortEnabled)
        assertFalse(p.load().engineQ2LongEnabled)
        // невідомий двигун нічого не змінює
        assertEquals(p.load(), p.updateEngineToggle("NOPE", true))
    }

    @Test
    fun settingsJsonRoundTripKeepsQ2Flag() {
        val ctx = MemContext(tmpDir())
        val p = PrefsManager(ctx)
        p.updateEngineToggle("Q2_LONG_BO", true)
        val json = p.load().toJson().toString()
        assertTrue(JSONObject(json).getBoolean("engineQ2LongEnabled"))
        assertTrue("повний JSON налаштувань не скидає прапорець", p.saveFromJson(json).engineQ2LongEnabled)
        assertTrue("часткове оновлення без ключа лишає значення", p.saveFromJson("{\"depositUsdt\":1500}").engineQ2LongEnabled)
        assertFalse("явне вимкнення з інтерфейсу", p.saveFromJson("{\"engineQ2LongEnabled\":false}").engineQ2LongEnabled)
        assertFalse(PrefsManager(ctx).load().engineQ2LongEnabled)
    }

    // ------------------------------------------------------------------ ризик-менеджер
    @Test
    fun engineMultipliersOfOtherEnginesAreUnchanged() {
        assertEquals(1.15, RiskManager.engineAsymmetryMult("S1_SHORT"), 0.0)
        assertEquals(1.15, RiskManager.engineAsymmetryMult("S1_4H_SQUEEZE"), 0.0)
        assertEquals(0.85, RiskManager.engineAsymmetryMult("FLAG_CONT_4H"), 0.0)
        assertEquals(0.85, RiskManager.engineAsymmetryMult("B2_FLUSH_TOP60"), 0.0)
        assertEquals(0.85, RiskManager.engineAsymmetryMult("Q2_LONG_BO"), 0.0)
        assertEquals(1.0, RiskManager.engineAsymmetryMult("ANY_OTHER"), 0.0)
        assertEquals("Q2", RiskManager.engineShortTag("Q2_LONG_BO"))
        assertEquals("S1", RiskManager.engineShortTag("S1_SHORT"))
        assertEquals("FLUSH", RiskManager.engineShortTag("B2_FLUSH_TOP60"))
    }

    @Test
    fun estimatedProfitOfOtherEnginesIsUnchanged() {
        val st = AppSettings(depositUsdt = 1000.0, maxRiskPct = 1.0)
        fun plan(strategy: String) = RiskManager.calculate("SHORT", 100.0, 90.0, 102.0, 0.6, 0.3, st, DdBrakeStatus(), EngineRiskState(strategy), strategy)
        assertEquals(plan("S1_SHORT").riskUsdt * 3.2, plan("S1_SHORT").estProfitUsdt, 1e-9)
        assertEquals(plan("FLAG_CONT_4H").riskUsdt * 3.2, plan("FLAG_CONT_4H").estProfitUsdt, 1e-9)
        assertEquals(plan("B2_FLUSH_TOP60").riskUsdt * 1.8, plan("B2_FLUSH_TOP60").estProfitUsdt, 1e-9)
        assertEquals(plan("Q2_LONG_BO").riskUsdt * 0.3, plan("Q2_LONG_BO").estProfitUsdt, 1e-9)
        assertEquals("A+ S1 SHORT", plan("S1_SHORT").riskGrade)
        assertEquals("A FLAG LONG", plan("FLAG_CONT_4H").riskGrade)
        assertEquals("A FLUSH 24H", plan("B2_FLUSH_TOP60").riskGrade)
        assertEquals("B Q2 LONG", plan("Q2_LONG_BO").riskGrade)
    }

    // ------------------------------------------------------------------ допоміжні методи запису сигналу
    @Test
    fun strategyHelpersSeparateQ2FromOtherEngines() {
        val q2 = record()
        assertTrue(q2.isOpenTrailStrategy() && q2.isMarketEntryStrategy() && !q2.pyramidAllowed() && !q2.isFlush24hStrategy())
        for (st in listOf("S1_SHORT", "S1_4H_SQUEEZE", "FLAG_CONT_4H")) {
            val r = q2.copy(strategy = st)
            assertTrue(st, r.isOpenTrailStrategy() && !r.isMarketEntryStrategy() && r.pyramidAllowed())
        }
        val b2 = q2.copy(strategy = "B2_FLUSH_TOP60")
        assertTrue(!b2.isOpenTrailStrategy() && !b2.isMarketEntryStrategy() && b2.pyramidAllowed() && b2.isFlush24hStrategy())
        assertEquals("Q2_LONG_BO", q2.canonicalEngine())
        assertEquals("S1_SHORT", q2.copy(strategy = "S1_4H_SQUEEZE").canonicalEngine())
    }

    @Test
    fun signalRecordSurvivesJsonRoundTrip() {
        val r = record(now = 1_700_000_100_000L)
        val back = SignalRecord.fromJson(JSONObject(r.toJson().toString()))
        assertEquals(r, back)
        assertEquals("MARKET_ENTRY", back.entryTimingStatus)
        assertTrue(back.makerFilled && back.entryAlertSent)
    }

    // ------------------------------------------------------------------ журнал сигналів
    @Test
    fun q2SignalOnBtcIsNotPurgedAtJournalStartButOtherExcludedOnesAre() {
        val dir = tmpDir()
        val ctx = MemContext(dir)
        val j = SignalJournal(ctx)
        val btc = record("BTCUSDT", "BTC_USDT")
        val btcOld = btc.copy(id = "BTCUSDT_S1_SHORT_1", strategy = "S1_SHORT")        // інші двигуни BTC не торгують: запис видаляється, як і раніше
        val spx = record("SPXUSDT", "SPX_USDT")
        val sol = record()
        for (r in listOf(btc, btcOld, spx, sol)) j.addOrUpdateSignal(r)
        val reopened = SignalJournal(ctx)                                               // перезапуск застосунку
        val ids = reopened.getOpenForTracking().map { it.id }.toSet()
        assertTrue("Q2 по BTC лишається у відстеженні", btc.id in ids)
        assertTrue("Q2 по SOL лишається", sol.id in ids)
        assertFalse("S1 по BTC, як і раніше, прибирається", btcOld.id in ids)
        assertFalse("TradFi-запис прибирається", spx.id in ids)
    }

    @Test
    fun cooldownAfterQ2ExitIsEightHours() {
        val ctx = MemContext(tmpDir())
        val j = SignalJournal(ctx)
        val now = System.currentTimeMillis()
        val open = record(now = now)
        j.addOrUpdateSignal(open)
        assertTrue("відкритий сигнал блокує новий", j.hasRecentSignal("SOLUSDT"))
        assertFalse(j.hasRecentSignal("ETHUSDT"))
        j.addOrUpdateSignal(open.copy(status = "LOSS", pnlR = -1.0, exitAt = now - 7L * 3600_000L))
        assertTrue("7 год після виходу — ще cooldown", j.hasRecentSignal("SOLUSDT"))
        j.addOrUpdateSignal(open.copy(status = "LOSS", pnlR = -1.0, exitAt = now - 9L * 3600_000L))
        assertFalse("9 год після виходу — можна знову", j.hasRecentSignal("SOLUSDT"))
    }

    @Test
    fun engineLearningStatsIncludeQ2() {
        val ctx = MemContext(tmpDir())
        val j = SignalJournal(ctx)
        val now = System.currentTimeMillis()
        val base = record(now = now)
        j.addOrUpdateSignal(base.copy(id = "a", status = "WIN", pnlR = 2.0, exitAt = now))
        j.addOrUpdateSignal(base.copy(id = "b", status = "LOSS", pnlR = -1.0, exitAt = now))
        j.addOrUpdateSignal(base.copy(id = "c", status = "LOSS", pnlR = -1.0, exitAt = now))
        val st = j.getEngineLearningStates()
        assertTrue("двигуни: ${st.keys}", st.keys.containsAll(listOf("S1_SHORT", "FLAG_CONT_4H", "B2_FLUSH_TOP60", "Q2_LONG_BO")))
        val q2 = st.getValue("Q2_LONG_BO")
        assertEquals(3, q2.trades)
        assertEquals(1, q2.wins)
        assertEquals(2, q2.losses)
        assertEquals(1.0, q2.pf, 1e-9)                       // валовий виграш 2R / валовий збиток 2R
        assertEquals(0, st.getValue("S1_SHORT").trades)
    }

    // ------------------------------------------------------------------ Telegram
    @Test
    fun telegramMessageForQ2ExplainsMarketEntryAndNoPyramid() {
        val msg = TelegramNotifier().buildNewSignalHtml(AppSettings(), record())
        assertTrue(msg, msg.contains("Ринковий вхід ЗАРАЗ"))
        assertTrue(msg, msg.contains("Q2_LONG_BO") && msg.contains("B Q2 LONG"))
        assertTrue(msg, msg.contains("≈38%") && msg.contains("≈ +0.22R") && msg.contains("не прогноз"))
        assertTrue(msg, msg.contains("до 1.5 год після закриття 4H"))
        assertFalse(msg, msg.contains("Піраміда"))
        assertFalse(msg, msg.contains("TTL лімітки"))
        assertFalse(msg, msg.contains("Maker Вхід"))
        assertTrue(msg, msg.contains("трейлінг-стоп <b>2.6 ATR</b> (до 240h)"))
    }

    @Test
    fun telegramMessageForOtherEnginesIsUnchanged() {
        val s1 = record().copy(strategy = "S1_SHORT", direction = "SHORT", entryTimingLabel = "", slReason = "ATR", riskGrade = "A+ S1 SHORT", aiRiskReason = "S1 ×1.15")
        val msg = TelegramNotifier().buildNewSignalHtml(AppSettings(), s1)
        assertTrue(msg, msg.contains("Maker Вхід (0% Web/App)"))
        assertTrue(msg, msg.contains("Піраміда +0.5R"))
        assertTrue(msg, msg.contains("TTL лімітки: 60 хв (1H бар)"))
        assertFalse(msg, msg.contains("Ринковий вхід ЗАРАЗ") || msg.contains("Q2*"))
        // піраміду можна вимкнути в налаштуваннях і для S1
        assertFalse(TelegramNotifier().buildNewSignalHtml(AppSettings(pyramidEnabled = false), s1).contains("Піраміда"))
    }

    // ------------------------------------------------------------------ фільтри активів
    @Test
    fun assetFiltersKeepBtcForQ2ButDropTradFiAndFollowResearchDeviations() {
        assertFalse("BTC має бути в кандидатах як індикатор режиму та торгований актив", AssetFilter.isTradFi("BTC_USDT") || AssetFilter.isDelisted("BTC_USDT"))
        assertTrue("але інші двигуни BTC не торгують", AssetFilter.isExcluded("BTCUSDT"))
        // відомі відхилення від дослідження: SPX і USTC застосунок вважає TradFi, EOS і OMG — знятими з торгів, хоча всі вони входять до 241 монети
        assertTrue(AssetFilter.isTradFi("SPX_USDT"))
        assertTrue(AssetFilter.isTradFi("USTC_USDT"))
        assertTrue(AssetFilter.isDelisted("EOS_USDT"))
        assertTrue(AssetFilter.isDelisted("OMG_USDT"))
        assertTrue(setOf("SPX", "USTC", "EOS", "OMG").all { it in Q2Engine.UNIVERSE })
        val deviation = Q2Engine.UNIVERSE.filter { AssetFilter.isTradFi("${it}_USDT") || AssetFilter.isDelisted("${it}_USDT") }.toSortedSet()
        assertEquals("перелік монет дослідження, яких застосунок не торгує", setOf("EOS", "OMG", "SPX", "USTC"), deviation)
        assertNotEquals(0, Q2Engine.UNIVERSE.size)
    }
}
