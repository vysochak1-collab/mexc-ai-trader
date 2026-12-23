package com.mexcai.trader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TradeReplayTest {
    private val h = 3_600_000L
    private fun bar(i: Int, o: Double, hi: Double, lo: Double, c: Double) = Candle(i * h, o, hi, lo, c, 1.0)
    private fun rb(vararg b: Candle) = b.map { ReplayBar(it, h) }

    // SHORT @100, SL 103, price falls, at hour 3 the stop is trailed to 97. Earlier candles traded above 97.
    private val falling = rb(
        bar(0, 100.0, 101.0, 98.0, 98.5), bar(1, 98.5, 99.0, 96.0, 96.5),
        bar(2, 96.5, 97.5, 94.0, 94.5), bar(3, 94.5, 95.5, 93.0, 94.0)
    )

    @Test fun trailedStopIsNotAppliedToOlderCandles() {
        assertNull(TradeReplay.replay(falling, false, 0L, 103.0, 97.0, 3 * h, 82.0))
    }

    @Test fun trailedStopIsAppliedToNewerCandles() {
        val bars = falling + rb(bar(4, 94.0, 97.2, 93.5, 96.0))
        val hit = TradeReplay.replay(bars, false, 0L, 103.0, 97.0, 3 * h, 82.0)
        assertNotNull(hit); assertFalse(hit!!.isTakeProfit); assertTrue(hit.usedTrailedStop); assertEquals(97.0, hit.price, 1e-9)
    }

    @Test fun stopBeforeTakeProfitIsALoss() {
        val bars = rb(bar(0, 100.0, 104.0, 99.0, 101.0), bar(1, 101.0, 101.0, 80.0, 81.0))
        assertFalse(TradeReplay.replay(bars, false, 0L, 103.0, 103.0, 0L, 82.0)!!.isTakeProfit)
    }

    @Test fun gapThroughStopExitsAtOpen() {
        val hit = TradeReplay.replay(rb(bar(0, 105.0, 106.0, 104.0, 105.0)), false, 0L, 103.0, 103.0, 0L, 0.0)
        assertEquals(105.0, hit!!.price, 1e-9)
    }

    @Test fun mergeHasNoOverlapAndNoHole() {
        val h1 = (0 until 10).map { bar(it, 1.0, 1.0, 1.0, 1.0) }
        val m15 = (0 until 20).map { Candle(5 * h + 900_000L + it * 900_000L, 1.0, 1.0, 1.0, 1.0, 1.0) }
        val m = TradeReplay.mergeBars(h1, m15)
        for (i in 1 until m.size) assertEquals(m[i - 1].bar.time + m[i - 1].durationMs, m[i].bar.time)
    }

    @Test fun ratchetKeepsTheTightestLevel() {
        val bars = (0 until 30).map { bar(it, 100.0, 100.5, 99.5, 100.0) } + bar(30, 100.0, 100.0, 90.0, 90.0) + bar(31, 90.0, 95.0, 90.0, 95.0)
        val last = 95.0 + 2.6 * bars.takeLast(14).size.let { TradeReplay.ratchetAtrTrail(bars.takeLast(15), 31 * h, false, 1.0) - 95.0 }
        assertTrue(TradeReplay.ratchetAtrTrail(bars, 30 * h, false, 2.6) < last)
    }

    @Test fun macroCalendar2027() {
        fun utc(y: Int, m: Int, d: Int, hh: Int, mm: Int) = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).run {
            clear(); set(y, m - 1, d, hh, mm, 0); timeInMillis
        }
        assertTrue(MacroNewsGuard.evaluate(utc(2027, 6, 9, 18, 0)).inBlackout)
        assertFalse(MacroNewsGuard.evaluate(utc(2027, 6, 16, 18, 0)).inBlackout)
        assertTrue(MacroNewsGuard.evaluate(utc(2027, 11, 17, 19, 0)).inBlackout)
        assertTrue(MacroNewsGuard.evaluate(utc(2027, 1, 8, 13, 30)).inBlackout)
        assertFalse(MacroNewsGuard.evaluate(utc(2027, 1, 1, 13, 30)).inBlackout)
        assertTrue(MacroNewsGuard.evaluate(utc(2027, 2, 11, 13, 30)).inBlackout)
    }

    @Test fun usdtResultMatchesNotional() {
        // 1000$ short, 100 -> 97.4 stop side 102.6 : -2.6% - 0.04% fees
        val s = SignalRecord(
            id = "x", symbol = "ETHUSDT", mexcSymbol = "ETH_USDT", strategy = "S1_SHORT", direction = "SHORT", session = "",
            aiProb = 0.6, expectedEvR = 0.3, entryPrice = 100.0, makerEntryPrice = 100.0, tpPrice = 84.4, slPrice = 102.6,
            riskUsdt = 26.4, positionSizeUsdt = 1000.0, makerFilled = true
        )
        assertEquals(-26.4, s.computeWeightedOutcome(102.6, true, false).third, 1e-6)
    }

    @Test fun perSymbolMexcTakerFeeAppliedInOutcomeAndRisk() {
        ExchangeConfig.updateMexcContractFees(
            makerFees = mapOf("LINKUSDT" to 0.0),
            takerFees = mapOf("LINKUSDT" to 0.0004)
        )
        assertEquals(0.0004, ExchangeConfig.takerFeeFrac(ExchangeConfig.MEXC, "LINKUSDT"), 1e-9)
        assertEquals(0.0002, ExchangeConfig.takerFeeFrac(ExchangeConfig.MEXC, "ETHUSDT"), 1e-9)

        val s = SignalRecord(
            id = "link1", symbol = "LINKUSDT", mexcSymbol = "LINK_USDT", strategy = "S1_SHORT", direction = "SHORT", session = "",
            aiProb = 0.6, expectedEvR = 0.3, entryPrice = 100.0, makerEntryPrice = 100.0, tpPrice = 84.4, slPrice = 102.6,
            riskUsdt = 26.8, positionSizeUsdt = 1000.0, makerFilled = true
        )
        // -2.6% move - 0.08% (2 x 0.04% taker) = -2.68% -> -$26.80 on $1000 notional
        assertEquals(-26.8, s.computeWeightedOutcome(102.6, true, false).third, 1e-6)

        val planLink = RiskManager.calculate(
            direction = "SHORT", entryPrice = 100.0, tpPrice = 84.4, slPrice = 102.6,
            aiProb = 0.7, expectedEvR = 0.4, settings = AppSettings(depositUsdt = 1000.0, riskS1Pct = 2.2),
            ddBrake = DdBrakeStatus(), engineState = EngineRiskState("S1_SHORT"), strategy = "S1_SHORT", symbol = "LINKUSDT"
        )
        val planEth = RiskManager.calculate(
            direction = "SHORT", entryPrice = 100.0, tpPrice = 84.4, slPrice = 102.6,
            aiProb = 0.7, expectedEvR = 0.4, settings = AppSettings(depositUsdt = 1000.0, riskS1Pct = 2.2),
            ddBrake = DdBrakeStatus(), engineState = EngineRiskState("S1_SHORT"), strategy = "S1_SHORT", symbol = "ETHUSDT"
        )
        assertTrue(planLink.positionSizeUsdt < planEth.positionSizeUsdt)
    }

    @Test fun longGapDownThroughStopExitsAtOpen() {
        val hit = TradeReplay.replay(rb(bar(0, 94.0, 96.0, 93.0, 95.0)), true, 0L, 97.0, 97.0, 0L, 0.0)
        assertNotNull(hit)
        assertFalse(hit!!.isTakeProfit)
        assertEquals(94.0, hit.price, 1e-9)
    }

    @Test fun feeLabelShowsTheRealContractRate() {
        ExchangeConfig.updateMexcContractFees(emptyMap(), mapOf("TIAUSDT" to 0.0004, "ZROUSDT" to 0.0))
        assertEquals("0.04%", ExchangeConfig.takerFeeLabel(ExchangeConfig.MEXC, "TIAUSDT"))
        assertEquals("0%", ExchangeConfig.takerFeeLabel(ExchangeConfig.MEXC, "ZROUSDT"))
        assertEquals("0.02%", ExchangeConfig.takerFeeLabel(ExchangeConfig.MEXC, "ETHUSDT"))
        assertEquals("0.055%", ExchangeConfig.takerFeeLabel(ExchangeConfig.BYBIT, "ETHUSDT"))
    }
}
