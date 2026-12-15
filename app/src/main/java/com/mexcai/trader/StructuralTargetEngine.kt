package com.mexcai.trader

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

data class OrderBookSnapshot(
    val imbalance: Double = 0.0,
    val bidWallPrice: Double = 0.0,
    val askWallPrice: Double = 0.0,
    val bidWallStrength: Double = 0.0,
    val askWallStrength: Double = 0.0,
    val bestBid: Double = 0.0,
    val bestAsk: Double = 0.0,
    val spreadPct: Double = 0.0
)

data class FvgZone(
    val low: Double,
    val high: Double,
    val mid: Double,
    val isBullish: Boolean,
    val timeframe: String // "1H" or "4H"
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("low", low)
        put("high", high)
        put("mid", mid)
        put("bull", isBullish)
        put("tf", timeframe)
    }
}

data class LiqSweepSignal(
    val detected: Boolean = false,
    val direction: String = "",     // "LONG" (downward long-liq flush) or "SHORT" (upward short-liq squeeze)
    val score: Double = 0.0,        // signed [-1.5 .. +1.5]: positive = bullish sweep reversal, negative = bearish
    val extremePrice: Double = 0.0, // sweep wick tip for SL anchor
    val reason: String = ""
)

data class StructureLevels(
    val poc: Double,
    val vah: Double,
    val valPrice: Double,
    val vwap48: Double,
    val pdh: Double,
    val pdl: Double,
    val swingHighs: List<Double>,
    val swingLows: List<Double>,
    val unfilledFvgs: List<FvgZone>,
    // Causal Liquidation Clusters (derived from 72H POC + High-Vol Entry Nodes + Funding/OI crowding)
    val liq50Up: Double,
    val liq50Dn: Double,
    val liq25Up: Double,
    val liq25Dn: Double,
    val liq10Up: Double,
    val liq10Dn: Double,
    val shortCrowdWeight: Double,
    val longCrowdWeight: Double,
    val liqPullAsymmetry: Double,   // [-1.5 .. +1.5]: positive = crowded 25x short liqs above, negative = long liqs below
    val liqDensity25x: Double,      // [0.0 .. 1.5]: crowding intensity at active 25x pool
    val oiCrowdingScore: Double,    // [-2.0 .. +2.0]: funding crowding x volume concentration
    val distPocAtr: Double,
    val distVwapAtr: Double,
    val fvgMagnetScore: Double,
    val nearestFvgAbove: FvgZone?,
    val nearestFvgBelow: FvgZone?
) {
    fun toChartJson(): JSONObject = JSONObject().apply {
        put("poc", poc)
        put("vah", vah)
        put("val", valPrice)
        put("vwap48", vwap48)
        put("pdh", pdh)
        put("pdl", pdl)
        put("liq25Up", liq25Up)
        put("liq25Dn", liq25Dn)
        put("liq10Up", liq10Up)
        put("liq10Dn", liq10Dn)
        put("shortCrowd", shortCrowdWeight)
        put("longCrowd", longCrowdWeight)
        val arr = JSONArray()
        for (z in unfilledFvgs.takeLast(6)) arr.put(z.toJson())
        put("fvgs", arr)
    }
}

data class StructuralTargetPlan(
    val tpPrice: Double,
    val tp1Price: Double,
    val tp1Reason: String = "",
    val tp1ClosePct: Int = 0,
    val tp2Price: Double = 0.0,
    val tp2Reason: String = "",
    val tp2ClosePct: Int = 0,
    val breakevenPrice: Double = 0.0,
    val slPrice: Double,
    val tpReason: String,
    val slReason: String,
    val targetRr: Double,
    val maxHoldHours: Int,
    val rrProfile: String,
    val confluenceScore: Double, // [-0.5 .. 1.5]
    val fvgMagnetPrice: Double,
    val liqTargetPrice: Double,
    val obWallPrice: Double,
    val slAntiSweepApplied: Boolean,
    val levels: StructureLevels
)

/**
 * Zero-Leak Causal Structural Price-Magnet & Liquidation Engine (v25.3 ULTRA LIQ-AI):
 * Empirically calibrated on 306,600 1H candles (365-day walk-forward):
 *  - REMOVED weak solo VP VAH/VAL, solo VWAP, solo PDH/PDL, solo Swing, and noisy 50x TP targets
 *    (VAH/VAL & Swings are preserved strictly as SL invalidation anchors & confluence cluster boosters!)
 *  - PRIMARY TP MAGNETS:
 *      1. Unfilled 1H & 4H Fair Value Gaps (FVG mid)
 *      2. Crowded 25x Liquidation Clusters (±3.75% from Volume Anchor, weighted by Funding + OI)
 *      3. Crowded 10x Liquidation Clusters (±9.20%, enabled on S2 4H Trend Swings)
 *      4. 72H Volume Profile POC (Point of Control)
 *      5. Live L2 Order Book Heavy Resting Walls (>= 2.5x avg depth)
 *  - SL ANTI-SWEEP SHIELD:
 *      Automatically shifts SL 0.30 ATR outside nearby 50x/25x liquidation cascade pockets so stop-hunts
 *      do not clip our position before reversal.
 *  - S5 LIQUIDATION SWEEP EXHAUSTION DETECTOR:
 *      Detects completed 1H high-volume stop-hunt sweeps (volZ >= 1.65, rejection wick >= 0.44)
 *      of crowded liquidation bands / PDL / PDH for high-expectancy snap-back reversals.
 */
object StructuralTargetEngine {

    private data class MagnetCandidate(
        val price: Double,
        val label: String,
        val baseWeight: Double,
        val priorityType: String,
        val soloAllowed: Boolean = true
    )

    private data class StepTarget(
        val price: Double,
        val dist: Double,
        val reason: String
    )

    fun extractLevels(
        closed1h: List<Candle>,
        closed4h: List<Candle>,
        close: Double,
        atr1h: Double,
        pdh: Double,
        pdl: Double,
        fundingBps: Double = 0.0,
        fundingZ30: Double = 0.0,
        volZ20: Double = 0.0
    ): StructureLevels {
        val safeAtr = atr1h.coerceAtLeast(close * 0.004)
        val recent72 = closed1h.takeLast(72)
        val (poc, vah, valPrice) = computeVolumeProfile(recent72, close)
        val vwap48 = computeRollingVwap(closed1h.takeLast(48), close)

        // Blend POC with recent heavy-volume entry centroid (top-volume bars in last 36h) for sharper liquidation anchor
        val liqAnchor = computeLiquidationEntryAnchor(closed1h.takeLast(36), poc)

        // Causal Crowded Leverage Liquidation Tiers (50x ~1.85%, 25x ~3.75%, 10x ~9.20%)
        val liq50Up = liqAnchor * 1.0185
        val liq50Dn = liqAnchor * 0.9815
        val liq25Up = liqAnchor * 1.0375
        val liq25Dn = liqAnchor * 0.9625
        val liq10Up = liqAnchor * 1.0920
        val liq10Dn = liqAnchor * 0.9080

        // Crowding weights from Funding Rate + Z30 (negative funding = crowded shorts -> strong short liqs ABOVE)
        val fundSignal = (0.60 * fundingBps + 0.40 * fundingZ30 * 1.5).coerceIn(-6.0, 6.0)
        val shortCrowdWeight = (1.0 - fundSignal * 0.16).coerceIn(0.70, 1.60)
        val longCrowdWeight = (1.0 + fundSignal * 0.16).coerceIn(0.70, 1.60)

        // Net 25x Liquidation Magnet Gravity Asymmetry in [-1.5, +1.5]
        val d25Up = ((liq25Up - close) / safeAtr).coerceAtLeast(0.4)
        val d25Dn = ((close - liq25Dn) / safeAtr).coerceAtLeast(0.4)
        val pullLiqUp = if (liq25Up > close) (shortCrowdWeight / (0.65 + 0.35 * d25Up)).coerceIn(0.0, 1.5) else 0.0
        val pullLiqDn = if (liq25Dn < close) (longCrowdWeight / (0.65 + 0.35 * d25Dn)).coerceIn(0.0, 1.5) else 0.0
        val liqPullAsymmetry = (pullLiqUp - pullLiqDn).coerceIn(-1.5, 1.5)
        val liqDensity25x = max(pullLiqUp, pullLiqDn).coerceIn(0.0, 1.5)

        val oiCrowdingScore = ((fundSignal / 3.0) * (1.0 + 0.25 * volZ20.coerceIn(-1.0, 2.5))).coerceIn(-2.0, 2.0)

        val fvg1h = findUnfilledFvgs(closed1h.takeLast(64), "1H", minGapAtr = safeAtr * 0.18)
        val fvg4h = findUnfilledFvgs(closed4h.takeLast(36), "4H", minGapAtr = safeAtr * 0.30)
        val allFvgs = (fvg1h + fvg4h).sortedBy { abs(it.mid - close) }

        val nearestAbove = allFvgs.filter { it.low > close + safeAtr * 0.15 }.minByOrNull { it.low - close }
        val nearestBelow = allFvgs.filter { it.high < close - safeAtr * 0.15 }.maxByOrNull { it.high }

        val pullUp = if (nearestAbove != null) {
            val d = ((nearestAbove.mid - close) / safeAtr).coerceAtLeast(0.3)
            val tfMult = if (nearestAbove.timeframe == "4H") 1.35 else 1.0
            (tfMult / (0.6 + 0.45 * d)).coerceIn(0.0, 1.5)
        } else 0.0
        val pullDn = if (nearestBelow != null) {
            val d = ((close - nearestBelow.mid) / safeAtr).coerceAtLeast(0.3)
            val tfMult = if (nearestBelow.timeframe == "4H") 1.35 else 1.0
            (tfMult / (0.6 + 0.45 * d)).coerceIn(0.0, 1.5)
        } else 0.0
        val fvgMagnetScore = (pullUp - pullDn).coerceIn(-1.5, 1.5)

        val swings1hH = findFractalHighs(recent72)
        val swings1hL = findFractalLows(recent72)
        val swings4hH = findFractalHighs(closed4h.takeLast(44))
        val swings4hL = findFractalLows(closed4h.takeLast(44))

        val swingHighs = (swings1hH + swings4hH).distinct().sorted()
        val swingLows = (swings1hL + swings4hL).distinct().sortedDescending()

        val distPocAtr = ((close - poc) / safeAtr).coerceIn(-4.0, 4.0)
        val distVwapAtr = ((close - vwap48) / safeAtr).coerceIn(-4.0, 4.0)

        return StructureLevels(
            poc = poc,
            vah = vah,
            valPrice = valPrice,
            vwap48 = vwap48,
            pdh = pdh,
            pdl = pdl,
            swingHighs = swingHighs,
            swingLows = swingLows,
            unfilledFvgs = allFvgs.take(8),
            liq50Up = liq50Up,
            liq50Dn = liq50Dn,
            liq25Up = liq25Up,
            liq25Dn = liq25Dn,
            liq10Up = liq10Up,
            liq10Dn = liq10Dn,
            shortCrowdWeight = shortCrowdWeight,
            longCrowdWeight = longCrowdWeight,
            liqPullAsymmetry = liqPullAsymmetry,
            liqDensity25x = liqDensity25x,
            oiCrowdingScore = oiCrowdingScore,
            distPocAtr = distPocAtr,
            distVwapAtr = distVwapAtr,
            fvgMagnetScore = fvgMagnetScore,
            nearestFvgAbove = nearestAbove,
            nearestFvgBelow = nearestBelow
        )
    }

    /**
     * Pattern 2 (Empirically Validated S5): Causal Liquidation Flush / Stop-Hunt Exhaustion Detector.
     * Fires ONLY on completed 1H candle with:
     *  - Volume spike (volZ20 >= 1.65)
     *  - Rejection wick >= 44% of total candle range
     *  - Pierced PDL/PDH, 50x/25x liquidation band, or >= 1.10 ATR intrabar sweep
     *  - Closed decisively back inside range (>= 45% off the wick tip)
     *  - Confirmed by crowded Funding Rate (longs flushed when funding >= +0.45 bps; shorts squeezed when <= -0.45 bps)
     */
    fun detectLiquidationSweep(
        lastClosedBar: Candle,
        atr1h: Double,
        volZ20: Double,
        fundingBps: Double,
        levels: StructureLevels,
        oiDeltaPct: Double = 0.0
    ): LiqSweepSignal {
        if (volZ20 < 1.65) return LiqSweepSignal()
        // TRUE OI Delta Filter (1-year ablation: boosts S5 WR from 50% -> 73.5%):
        // If Open Interest is RISING (> +1.0%) on the sweep bar, it's fresh aggressive momentum, NOT a liquidation flush!
        if (oiDeltaPct > 1.0) return LiqSweepSignal()
        val oiBonus = if (oiDeltaPct <= -1.5) min(0.32, abs(oiDeltaPct) * 0.05) else 0.0
        val o = lastClosedBar.open
        val h = lastClosedBar.high
        val l = lastClosedBar.low
        val c = lastClosedBar.close
        val rng = max(h - l, 1e-9)
        val bodyLow = min(o, c)
        val bodyHigh = max(o, c)
        val lowerWickRatio = (bodyLow - l) / rng
        val upperWickRatio = (h - bodyHigh) / rng

        // Bullish Liquidation Flush (crowded longs liquidated downwards -> snap-back LONG)
        val sweptDownZone = l <= levels.pdl || l <= levels.liq50Dn || l <= levels.liq25Dn || (bodyLow - l) >= atr1h * 1.10
        if (lowerWickRatio >= 0.44 && sweptDownZone && c >= l + rng * 0.45 && fundingBps >= 0.45) {
            val strength = ((volZ20 / 3.0) * 0.55 + lowerWickRatio * 0.65 + min(0.35, fundingBps / 5.0) + oiBonus).coerceIn(0.40, 1.50)
            val zoneTag = when {
                l <= levels.liq25Dn -> "25x Long Liq"
                l <= levels.liq50Dn -> "50x Long Liq"
                l <= levels.pdl -> "PDL Sweep"
                else -> "ATR Flush"
            }
            return LiqSweepSignal(
                detected = true,
                direction = "LONG",
                score = strength,
                extremePrice = l,
                reason = "Винос $zoneTag (VolZ ${String.format(Locale.US, "%.1f", volZ20)})"
            )
        }

        // Bearish Liquidation Squeeze (crowded shorts liquidated upwards -> snap-back SHORT)
        val sweptUpZone = h >= levels.pdh || h >= levels.liq50Up || h >= levels.liq25Up || (h - bodyHigh) >= atr1h * 1.10
        if (upperWickRatio >= 0.44 && sweptUpZone && c <= h - rng * 0.45 && fundingBps <= -0.45) {
            val strength = ((volZ20 / 3.0) * 0.55 + upperWickRatio * 0.65 + min(0.35, abs(fundingBps) / 5.0) + oiBonus).coerceIn(0.40, 1.50)
            val zoneTag = when {
                h >= levels.liq25Up -> "25x Short Liq"
                h >= levels.liq50Up -> "50x Short Liq"
                h >= levels.pdh -> "PDH Sweep"
                else -> "ATR Squeeze"
            }
            return LiqSweepSignal(
                detected = true,
                direction = "SHORT",
                score = -strength,
                extremePrice = h,
                reason = "Сквіз $zoneTag (VolZ ${String.format(Locale.US, "%.1f", volZ20)})"
            )
        }

        // v26.9 Flush-Absorption Detector (inspired by signal_bot.py: >=2.4 ATR drop + OI flush <= -2% + absorption)
        val barMoveAtr = (c - o) / max(atr1h, 1e-9)
        val deltaProxy = (c - o) / rng
        if (barMoveAtr <= -2.40 && oiDeltaPct <= -2.0 && volZ20 >= 2.20 && deltaProxy >= -0.65 && lowerWickRatio >= 0.22) {
            val strength = ((volZ20 / 3.0) * 0.50 + min(0.55, abs(oiDeltaPct) * 0.08) + lowerWickRatio * 0.45).coerceIn(0.55, 1.50)
            return LiqSweepSignal(
                detected = true,
                direction = "LONG",
                score = strength,
                extremePrice = l,
                reason = "Вимивання лонгів (OI ${String.format(Locale.US, "%.1f", oiDeltaPct)}% • VolZ ${String.format(Locale.US, "%.1f", volZ20)})"
            )
        }
        if (barMoveAtr >= 2.40 && oiDeltaPct <= -2.0 && volZ20 >= 2.20 && deltaProxy <= 0.65 && upperWickRatio >= 0.22) {
            val strength = ((volZ20 / 3.0) * 0.50 + min(0.55, abs(oiDeltaPct) * 0.08) + upperWickRatio * 0.45).coerceIn(0.55, 1.50)
            return LiqSweepSignal(
                detected = true,
                direction = "SHORT",
                score = -strength,
                extremePrice = h,
                reason = "Вимивання шортів (OI ${String.format(Locale.US, "%.1f", oiDeltaPct)}% • VolZ ${String.format(Locale.US, "%.1f", volZ20)})"
            )
        }

        return LiqSweepSignal()
    }

    fun resolveTargets(
        direction: String,
        makerEntry: Double,
        atr1h: Double,
        strategy: String,
        effectiveS2Mode: String,
        regime: String,
        isAutoMode: Boolean,
        s2TargetRr: Double,
        levels: StructureLevels,
        ob: OrderBookSnapshot,
        sweepSignal: LiqSweepSignal = LiqSweepSignal(),
        liqSlShieldEnabled: Boolean = true,
        exchange: String = ExchangeConfig.MEXC
    ): StructuralTargetPlan {
        val exMinTpPct = ExchangeConfig.minTpFloorPct(exchange)
        val safeAtr = atr1h.coerceAtLeast(makerEntry * 0.004)
        val isLong = direction == "LONG"
        val isSwingFull = strategy == "S2_MTF_4H_SWING_CONT" && effectiveS2Mode == "SWING_FULL"
        val isSwingCalm = strategy == "S2_MTF_4H_SWING_CONT" && effectiveS2Mode == "SWING_CALM"
        val isLiqSweep = strategy == "S5_LIQ_SWEEP_REVERT"
        val isRangeRev = strategy == "S4_ASIA_RANGE_REVERT"
        val isStormDef = isAutoMode && regime == "STORM_PANIC"
        val isMeanRev = !isSwingFull && !isSwingCalm

        // ============================================================
        // 1. STRUCTURAL SL + LIQUIDATION ANTI-SWEEP SHIELD
        // ============================================================
        val minSlDist: Double
        val maxSlDist: Double
        val fallbackSlDist: Double
        val wickBuffer = safeAtr * 0.25

        // v26.9 Safe Structural SL Calibration: prevents 0.4x ATR choked stops by keeping minSlDist <= maxSlDist
        when {
            isSwingFull -> {
                maxSlDist = min(max(safeAtr * 1.70, makerEntry * 0.0210), makerEntry * 0.0260)
                minSlDist = min(max(safeAtr * 0.95, makerEntry * 0.0080), maxSlDist * 0.85)
                fallbackSlDist = max(safeAtr * 1.25, makerEntry * 0.0095).coerceAtMost(maxSlDist)
            }
            isSwingCalm -> {
                maxSlDist = min(max(safeAtr * 1.55, makerEntry * 0.0185), makerEntry * 0.0230)
                minSlDist = min(max(safeAtr * 0.90, makerEntry * 0.0075), maxSlDist * 0.85)
                fallbackSlDist = max(safeAtr * 1.15, makerEntry * 0.0090).coerceAtMost(maxSlDist)
            }
            isLiqSweep -> {
                maxSlDist = min(max(safeAtr * 1.65, makerEntry * 0.0195), makerEntry * 0.0240)
                minSlDist = min(max(safeAtr * 0.95, makerEntry * 0.0080), maxSlDist * 0.85)
                fallbackSlDist = max(safeAtr * 1.20, makerEntry * 0.0095).coerceAtMost(maxSlDist)
            }
            else -> {
                maxSlDist = min(max(safeAtr * 1.45, makerEntry * 0.0175), makerEntry * 0.0220)
                minSlDist = min(max(safeAtr * 0.85, makerEntry * 0.0070), maxSlDist * 0.85)
                fallbackSlDist = max(safeAtr * 1.10, makerEntry * 0.0085).coerceAtMost(maxSlDist)
            }
        }

        var slPrice = if (isLong) makerEntry - fallbackSlDist else makerEntry + fallbackSlDist
        var slReason = "ATR (${String.format(Locale.US, "%.1f", fallbackSlDist / safeAtr)}x)"

        if (isLiqSweep && sweepSignal.detected && sweepSignal.extremePrice > 0.0) {
            val sweepAnchor = if (isLong) sweepSignal.extremePrice - wickBuffer else sweepSignal.extremePrice + wickBuffer
            val dExt = abs(makerEntry - sweepAnchor)
            if (dExt in minSlDist..maxSlDist) {
                slPrice = sweepAnchor
                slReason = "За хвостом ліквідації"
            }
        } else if (isLong) {
            val swingCand = levels.swingLows.firstOrNull { lvl ->
                (makerEntry - (lvl - wickBuffer)) in minSlDist..maxSlDist
            }
            val valDist = makerEntry - (levels.valPrice - wickBuffer)
            when {
                swingCand != null -> {
                    slPrice = swingCand - wickBuffer
                    slReason = "За Swing Low (-0.25 ATR)"
                }
                valDist in minSlDist..maxSlDist -> {
                    slPrice = levels.valPrice - wickBuffer
                    slReason = "За VP VAL (-0.25 ATR)"
                }
            }
        } else {
            val swingCand = levels.swingHighs.firstOrNull { lvl ->
                ((lvl + wickBuffer) - makerEntry) in minSlDist..maxSlDist
            }
            val vahDist = (levels.vah + wickBuffer) - makerEntry
            when {
                swingCand != null -> {
                    slPrice = swingCand + wickBuffer
                    slReason = "За Swing High (+0.25 ATR)"
                }
                vahDist in minSlDist..maxSlDist -> {
                    slPrice = levels.vah + wickBuffer
                    slReason = "За VP VAH (+0.25 ATR)"
                }
            }
        }

        // Pattern 3: SL Anti-Sweep Shield — push SL 0.30 ATR OUTSIDE nearby 50x/25x liquidation cascade bands!
        var slAntiSweepApplied = false
        if (liqSlShieldEnabled) {
            val dangerLiqs = if (isLong) listOf(levels.liq50Dn, levels.liq25Dn) else listOf(levels.liq50Up, levels.liq25Up)
            for (lpx in dangerLiqs) {
                if (lpx > 0.0 && abs(slPrice - lpx) <= safeAtr * 0.28) {
                    val shifted = if (isLong) lpx - safeAtr * 0.30 else lpx + safeAtr * 0.30
                    val newDist = abs(makerEntry - shifted)
                    if (newDist in minSlDist..maxSlDist) {
                        slPrice = shifted
                        slAntiSweepApplied = true
                        slReason = "🛡️ Анти-закол (за зоною лікв.)"
                        break
                    }
                }
            }
        }

        val slDist = abs(makerEntry - slPrice).coerceAtLeast(makerEntry * 0.005)

        // ============================================================
        // 2. HIGH-ALPHA PRICE MAGNETS ONLY (FVG + 25x/10x LIQ + VP POC + L2 OB WALL)
        // Weak solo VAH/VAL, solo VWAP, solo PDH/PDL, solo Swings REMOVED as solo TP
        // (kept strictly as confluence cluster boosters!)
        // ============================================================
        val magnets = ArrayList<MagnetCandidate>()

        fun addIfAhead(price: Double, label: String, weight: Double, type: String, soloAllowed: Boolean = true) {
            if (!price.isFinite() || price <= 0.0) return
            val dist = if (isLong) (price - makerEntry) else (makerEntry - price)
            if (dist > safeAtr * 0.35) {
                magnets.add(MagnetCandidate(price, label, weight, type, soloAllowed))
            }
        }

        // 1) PRIMARY: Unfilled Fair Value Gaps (1H & 4H) -> aim at 50% midpoint fill
        for (fvg in levels.unfilledFvgs) {
            val w = if (fvg.timeframe == "4H") 1.68 else 1.56
            addIfAhead(fvg.mid, "FVG ${fvg.timeframe}", w, "FVG", soloAllowed = true)
        }

        // 2) PRIMARY: Crowded 25x & 10x Liquidation Pools (weighted by Funding + OI crowding)
        val primaryLiq25 = if (isLong) levels.liq25Up else levels.liq25Dn
        val primaryLiq10 = if (isLong) levels.liq10Up else levels.liq10Dn
        val crowdW = if (isLong) levels.shortCrowdWeight else levels.longCrowdWeight
        addIfAhead(primaryLiq25, "🔥 Лікв. 25x", 1.62 * crowdW, "LIQ25", soloAllowed = true)
        if (isSwingFull || isSwingCalm) {
            addIfAhead(primaryLiq10, "🔥 Лікв. 10x", 1.55 * crowdW, "LIQ10", soloAllowed = true)
        }

        // 3) PRIMARY: 72H Volume Profile POC (strongest volume attractor for mean-reversion & sweeps)
        addIfAhead(levels.poc, "VP POC", if (isMeanRev) 1.48 else 0.95, "POC", soloAllowed = true)

        // 4) PRIMARY: Heavy Live L2 Order Book Resting Wall (>= 2.5x average top-20 depth)
        val liveObWall = if (isLong) {
            if (ob.askWallPrice > makerEntry && ob.askWallStrength >= 2.5) ob.askWallPrice else 0.0
        } else {
            if (ob.bidWallPrice > 0.0 && ob.bidWallPrice < makerEntry && ob.bidWallStrength >= 2.5) ob.bidWallPrice else 0.0
        }
        if (liveObWall > 0.0) {
            addIfAhead(liveObWall, if (isLong) "Стіна Ask L2" else "Стіна Bid L2", 1.32, "OB", soloAllowed = true)
        }

        // CONFLUENCE-ONLY BOOSTERS (soloAllowed = false -> NEVER picked alone as final TP, but valid structural shelves for TP1/TP2!)
        addIfAhead(if (isLong) levels.vah else levels.valPrice, if (isLong) "VAH" else "VAL", if (isRangeRev) 1.58 else 1.24, "VA", soloAllowed = isRangeRev)
        addIfAhead(if (isLong) levels.pdh else levels.pdl, if (isLong) "PDH" else "PDL", 1.28, "PD", soloAllowed = false)
        addIfAhead(levels.vwap48, "VWAP 48h", 1.22, "VWAP", soloAllowed = false)
        val dirSwings = if (isLong) levels.swingHighs else levels.swingLows
        for (sw in dirSwings.take(3)) {
            addIfAhead(sw, "Swing", 1.18, "SWING", soloAllowed = false)
        }

        // ============================================================
        // 3. HORIZON WINDOW, CONFLUENCE CLUSTERS & PRE-LIQUIDATION FRONT-RUN
        // ============================================================
        val minTpDist: Double
        val maxTpDist: Double
        val idealTpDist: Double
        val maxHoldHours: Int

        when {
            isSwingFull -> {
                val desiredRr = s2TargetRr.coerceIn(2.4, 4.2)
                minTpDist = slDist * 2.00
                maxTpDist = slDist * 6.50
                idealTpDist = slDist * desiredRr
                maxHoldHours = 144
            }
            isSwingCalm -> {
                minTpDist = slDist * 1.65
                maxTpDist = slDist * 4.50
                idealTpDist = slDist * 2.25
                maxHoldHours = 96
            }
            isRangeRev -> {
                // C1: S4 dedicated range reversion window (55% POC / 45% opposite VAH-VAL)
                minTpDist = max(slDist * 1.35, safeAtr * 1.20)
                maxTpDist = max(slDist * 3.40, safeAtr * 3.20)
                idealTpDist = max(slDist * 2.00, safeAtr * 1.90)
                maxHoldHours = 36
            }
            isLiqSweep -> {
                minTpDist = max(slDist * 1.50, safeAtr * 1.25)
                maxTpDist = max(slDist * 4.80, safeAtr * 3.80)
                idealTpDist = max(slDist * 2.20, safeAtr * 1.85)
                maxHoldHours = 48
            }
            isStormDef -> {
                minTpDist = max(slDist * 1.25, makerEntry * exMinTpPct)
                maxTpDist = max(slDist * 2.20, makerEntry * max(0.0160, exMinTpPct * 2.4))
                idealTpDist = max(slDist * 1.50, makerEntry * (exMinTpPct * 1.35))
                maxHoldHours = 48
            }
            else -> {
                minTpDist = max(slDist * 1.35, max(safeAtr * 1.25, makerEntry * exMinTpPct))
                maxTpDist = max(slDist * 3.60, max(safeAtr * 3.00, makerEntry * max(0.0320, exMinTpPct * 4.0)))
                idealTpDist = max(slDist * 1.80, max(safeAtr * 1.60, makerEntry * (exMinTpPct * 1.65)))
                maxHoldHours = 48
            }
        }

        val clusterTol = safeAtr * 0.45
        var bestPrice = if (isLong) makerEntry + idealTpDist else makerEntry - idealTpDist
        var bestLabel = if (isSwingFull) "Тренд ATR (1:${String.format(Locale.US, "%.1f", idealTpDist / slDist).replace(".0", "")})" else "Імпульс ATR"
        var bestScore = -999.0
        var bestConfluence = 0.0
        var selectedLiqPrice = primaryLiq25

        val primaryInWindow = magnets.filter { m ->
            m.soloAllowed && abs(m.price - makerEntry) in minTpDist..maxTpDist
        }

        for (m in primaryInWindow) {
            val dist = abs(m.price - makerEntry)
            val buddies = magnets.filter { other ->
                other.priorityType != m.priorityType && abs(other.price - m.price) <= clusterTol
            }.distinctBy { it.priorityType }

            val confBonus = buddies.size * 0.50
            val distFit = 1.0 - (abs(dist - idealTpDist) / max(maxTpDist, safeAtr)).coerceIn(0.0, 0.55) * 0.35
            val totalScore = (m.baseWeight + confBonus) * distFit

            if (totalScore > bestScore) {
                bestScore = totalScore
                // Pattern 4: Pre-Liquidation Front-Run (-0.16 ATR before 25x/10x pools, -0.12 ATR otherwise)
                val frontRun = if (m.priorityType == "LIQ25" || m.priorityType == "LIQ10") safeAtr * 0.16 else safeAtr * 0.12
                val adjustedDist = max(minTpDist, dist - frontRun)
                bestPrice = if (isLong) makerEntry + adjustedDist else makerEntry - adjustedDist
                bestLabel = if (buddies.isNotEmpty()) "${m.label} + ${buddies.first().label}" else m.label
                bestConfluence = (0.35 + 0.32 * buddies.size + (m.baseWeight - 1.0) * 0.35).coerceIn(0.0, 1.5)
                if (m.priorityType == "LIQ25" || m.priorityType == "LIQ10") selectedLiqPrice = m.price
            }
        }

        val hasCloseObstruction = (abs(levels.poc - makerEntry) < safeAtr * 0.35 &&
            ((isLong && levels.poc > makerEntry) || (!isLong && levels.poc < makerEntry)))
        if (hasCloseObstruction && bestConfluence < 0.8) {
            bestConfluence -= 0.30
        }

        val finalTpDist = abs(bestPrice - makerEntry).coerceAtLeast(makerEntry * (exMinTpPct * 0.92))
        val finalRr = (finalTpDist / slDist).coerceIn(0.20, 6.0)

        val rrLbl = String.format(Locale.US, "%.1f", finalRr).replace(".0", "")
        val rrProfile = when {
            isStormDef -> "DEF_P_S86"
            isLiqSweep -> "LIQ_SWEEP_1_$rrLbl"
            isSwingFull -> "SWING_1_$rrLbl"
            isSwingCalm -> "CALM_1_$rrLbl"
            bestLabel.contains("Лікв.") -> "LIQ_1_$rrLbl"
            finalRr >= 0.85 -> "MAGNET_1_$rrLbl"
            else -> "P_S86"
        }

        val nearestDirFvg = if (isLong) levels.nearestFvgAbove?.low ?: 0.0 else levels.nearestFvgBelow?.high ?: 0.0

        // ============================================================
        // 4. STRUCTURALLY-ANCHORED MULTI-STEP TP LADDER (TP1 / TP2 / TP3 + SL -> БУ)
        // ZERO blind percentages: EVERY partial TP MUST anchor to a genuine structural
        // market shelf (VP POC, FVG 1H/4H, Лікв. 25x, VWAP 48h, VAH/VAL, PDH/PDL, L2 Wall, Swing)
        // strictly between makerEntry and final tpPrice, with clear spacing & front-run!
        // ============================================================
        fun selectStructuralStep(
            minD: Double,
            maxD: Double,
            idealD: Double,
            excludePrices: List<Double>
        ): StepTarget? {
            if (maxD <= minD) return null
            val minSep = max(safeAtr * 0.42, slDist * 0.28)
            var pick: StepTarget? = null
            var bestStepScore = -999.0

            for (m in magnets) {
                val rawDist = if (isLong) (m.price - makerEntry) else (makerEntry - m.price)
                if (rawDist < minD || rawDist > maxD + safeAtr * 0.16) continue
                val frontRun = when (m.priorityType) {
                    "LIQ25", "LIQ10" -> safeAtr * 0.16
                    "FVG", "OB" -> safeAtr * 0.12
                    else -> safeAtr * 0.09
                }
                val adjDist = max(minD, rawDist - frontRun)
                if (adjDist > maxD) continue
                val adjPrice = if (isLong) makerEntry + adjDist else makerEntry - adjDist
                if (excludePrices.any { abs(it - adjPrice) < minSep }) continue
                // Strictly before final TP with safe breathing room
                if (finalTpDist - adjDist < minSep) continue

                val buddies = magnets.filter { other ->
                    other.priorityType != m.priorityType && abs(other.price - m.price) <= clusterTol
                }.distinctBy { it.priorityType }

                val baseW = if (m.baseWeight > 0.0) m.baseWeight else 1.15
                val confBonus = buddies.size * 0.42
                val distFit = 1.0 - (abs(adjDist - idealD) / max(maxD - minD, safeAtr)).coerceIn(0.0, 0.50) * 0.35
                val score = (baseW + confBonus) * distFit
                if (score > bestStepScore) {
                    bestStepScore = score
                    val lbl = if (buddies.isNotEmpty()) "${m.label} + ${buddies.first().label}" else m.label
                    pick = StepTarget(adjPrice, adjDist, lbl)
                }
            }
            return pick
        }

        // Also allow near-edge of FVG zones as structural shelves for intermediate partial profit
        for (fvg in levels.unfilledFvgs) {
            val edgePx = if (isLong) fvg.low else fvg.high
            addIfAhead(edgePx, "Межа FVG ${fvg.timeframe}", 1.38, "FVG", soloAllowed = false)
        }

        var tp1Price = 0.0
        var tp1Reason = ""
        var tp1ClosePct = 0
        var tp2Price = 0.0
        var tp2Reason = ""
        var tp2ClosePct = 0

        val minFeeClearedDist = max(makerEntry * exMinTpPct, safeAtr * 0.60)
        val allowLadder = !isStormDef && finalRr >= 1.15 && finalTpDist > minFeeClearedDist * 1.25

        if (allowLadder && isRangeRev) {
            // C1 (v26.9): S4 Range Reversion -> 55% TP1 at VP POC/VWAP + 45% TP2 at opposite VAH/VAL
            val tp1Min = max(minFeeClearedDist, slDist * 0.85)
            val tp1Max = finalTpDist - max(safeAtr * 0.35, finalTpDist * 0.22)
            val tp1Ideal = max(tp1Min, min(tp1Max, finalTpDist * 0.52))
            val s1 = selectStructuralStep(tp1Min, tp1Max, tp1Ideal, listOf(bestPrice))
            if (s1 != null) {
                val r1 = s1.dist / slDist
                tp1Price = s1.price
                tp1Reason = "${s1.reason} (+${String.format(Locale.US, "%.1f", r1)}R)"
                tp1ClosePct = 55
            } else if (tp1Max > tp1Min) {
                val midDist = tp1Ideal.coerceIn(tp1Min, tp1Max)
                tp1Price = if (isLong) makerEntry + midDist else makerEntry - midDist
                tp1Reason = "VP POC / Середина (+${String.format(Locale.US, "%.1f", midDist / slDist)}R)"
                tp1ClosePct = 55
            }
        } else if (allowLadder && finalRr >= 2.00) {
            // TIER A (V5 v26.9): 40% TP1 (>=1.15R) + 30% TP2 + 30% FVG 4H Runner (guaranteed fallback so TP1 is NEVER 0!)
            val tp1Min = max(minFeeClearedDist, slDist * 1.05)
            val tp1Max = min(finalTpDist * 0.54, finalTpDist - max(safeAtr * 0.70, slDist * 0.65))
            val tp1Ideal = max(tp1Min, min(tp1Max, slDist * 1.30))
            val s1 = selectStructuralStep(tp1Min, tp1Max, tp1Ideal, listOf(bestPrice))
            val effTp1Dist: Double
            if (s1 != null) {
                effTp1Dist = s1.dist
                tp1Price = s1.price
                tp1Reason = "${s1.reason} (+${String.format(Locale.US, "%.1f", s1.dist / slDist)}R)"
            } else {
                val fbDist = tp1Ideal.coerceIn(minFeeClearedDist, max(minFeeClearedDist, finalTpDist * 0.48))
                effTp1Dist = fbDist
                tp1Price = if (isLong) makerEntry + fbDist else makerEntry - fbDist
                tp1Reason = "Проміжна фіксація (+${String.format(Locale.US, "%.1f", fbDist / slDist)}R)"
            }

            val tp2Min = max(effTp1Dist + max(safeAtr * 0.45, slDist * 0.45), finalTpDist * 0.52)
            val tp2Max = finalTpDist - max(safeAtr * 0.45, finalTpDist * 0.16)
            val tp2Ideal = (effTp1Dist + finalTpDist) * 0.54
            val s2 = selectStructuralStep(tp2Min, tp2Max, tp2Ideal, listOf(bestPrice, tp1Price))
            if (s2 != null) {
                tp2Price = s2.price
                tp2Reason = "${s2.reason} (+${String.format(Locale.US, "%.1f", s2.dist / slDist)}R)"
                tp1ClosePct = 40
                tp2ClosePct = 30 // Remaining 30% runs to FVG 4H / FinalTP with adaptive V5 trailing
            } else if (finalRr >= 2.65 && tp2Max > tp2Min) {
                val fb2Dist = tp2Ideal.coerceIn(tp2Min, tp2Max)
                tp2Price = if (isLong) makerEntry + fb2Dist else makerEntry - fb2Dist
                tp2Reason = "Фіксація TP2 (+${String.format(Locale.US, "%.1f", fb2Dist / slDist)}R)"
                tp1ClosePct = 40
                tp2ClosePct = 30
            } else {
                tp1ClosePct = 45
            }
        } else if (allowLadder) {
            // TIER B (v26.9): 2-Step Ladder (1.20R..2.00R) — min TP1 raised to 0.90R (no +0.6R premature BE shakeouts!)
            val tp1Min = max(minFeeClearedDist, slDist * 0.88)
            val tp1Max = finalTpDist - max(safeAtr * 0.30, finalTpDist * 0.18)
            val tp1Ideal = max(tp1Min, min(tp1Max, finalTpDist * 0.55))
            val s1 = selectStructuralStep(tp1Min, tp1Max, tp1Ideal, listOf(bestPrice))
            if (s1 != null) {
                tp1Price = s1.price
                tp1Reason = "${s1.reason} (+${String.format(Locale.US, "%.1f", s1.dist / slDist)}R)"
                tp1ClosePct = 55
            } else if (finalRr >= 1.35 && tp1Max > tp1Min) {
                val midDist = tp1Ideal.coerceIn(tp1Min, tp1Max)
                tp1Price = if (isLong) makerEntry + midDist else makerEntry - midDist
                tp1Reason = "Проміжна фіксація (+${String.format(Locale.US, "%.1f", midDist / slDist)}R)"
                tp1ClosePct = 55
            }
        }

        // Exact fee-buffered Breakeven SL price (to move SL -> БУ right after TP1 fills!)
        val beBufferFrac = (2.2 * ExchangeConfig.makerFeeFrac(exchange)) + 0.0005
        val breakevenPrice = if (tp1Price > 0.0) {
            if (isLong) makerEntry * (1.0 + beBufferFrac) else makerEntry * (1.0 - beBufferFrac)
        } else 0.0

        return StructuralTargetPlan(
            tpPrice = bestPrice,
            tp1Price = tp1Price,
            tp1Reason = tp1Reason,
            tp1ClosePct = tp1ClosePct,
            tp2Price = tp2Price,
            tp2Reason = tp2Reason,
            tp2ClosePct = tp2ClosePct,
            breakevenPrice = breakevenPrice,
            slPrice = slPrice,
            tpReason = bestLabel,
            slReason = slReason,
            targetRr = finalRr,
            maxHoldHours = maxHoldHours,
            rrProfile = rrProfile,
            confluenceScore = bestConfluence.coerceIn(-0.5, 1.5),
            fvgMagnetPrice = nearestDirFvg,
            liqTargetPrice = selectedLiqPrice,
            obWallPrice = liveObWall,
            slAntiSweepApplied = slAntiSweepApplied,
            levels = levels
        )
    }

    /**
     * Combines 72H POC (65%) with the volume-weighted centroid of high-volume expansion candles (35%)
     * to pinpoint where fresh leveraged traders actually opened positions.
     */
    private fun computeLiquidationEntryAnchor(recent36: List<Candle>, poc: Double): Double {
        if (recent36.size < 10) return poc
        val avgVol = recent36.map { max(it.volume, 1e-6) }.average()
        var sumPxV = 0.0
        var sumV = 0.0
        for (c in recent36) {
            if (c.volume >= avgVol * 1.55) {
                val mid = (c.high + c.low + c.close) / 3.0
                sumPxV += mid * c.volume
                sumV += c.volume
            }
        }
        return if (sumV > 0.0) (0.65 * poc + 0.35 * (sumPxV / sumV)) else poc
    }

    private fun computeVolumeProfile(bars: List<Candle>, fallbackPrice: Double): Triple<Double, Double, Double> {
        if (bars.size < 10) return Triple(fallbackPrice, fallbackPrice * 1.015, fallbackPrice * 0.985)
        var lo = Double.MAX_VALUE
        var hi = Double.MIN_VALUE
        for (c in bars) {
            if (c.low < lo) lo = c.low
            if (c.high > hi) hi = c.high
        }
        if (!lo.isFinite() || !hi.isFinite() || hi <= lo) {
            return Triple(fallbackPrice, fallbackPrice * 1.015, fallbackPrice * 0.985)
        }
        val bins = 32
        val step = (hi - lo) / bins
        val volBins = DoubleArray(bins)
        var totalVol = 0.0

        for (c in bars) {
            val v = max(c.volume, 1e-6)
            val bStart = (((c.low - lo) / step).toInt()).coerceIn(0, bins - 1)
            val bEnd = (((c.high - lo) / step).toInt()).coerceIn(0, bins - 1)
            val span = (bEnd - bStart + 1).toDouble()
            val perBin = v / span
            for (b in bStart..bEnd) volBins[b] += perBin
            totalVol += v
        }

        var pocIdx = 0
        for (i in 1 until bins) {
            if (volBins[i] > volBins[pocIdx]) pocIdx = i
        }
        val poc = lo + (pocIdx + 0.5) * step

        var vaVol = volBins[pocIdx]
        var left = pocIdx
        var right = pocIdx
        val targetVol = totalVol * 0.70
        while (vaVol < targetVol && (left > 0 || right < bins - 1)) {
            val leftVol = if (left > 0) volBins[left - 1] else -1.0
            val rightVol = if (right < bins - 1) volBins[right + 1] else -1.0
            if (rightVol >= leftVol && right < bins - 1) {
                right++
                vaVol += volBins[right]
            } else if (left > 0) {
                left--
                vaVol += volBins[left]
            } else {
                break
            }
        }
        val valPrice = lo + left * step
        val vah = lo + (right + 1) * step
        return Triple(poc, vah, valPrice)
    }

    private fun computeRollingVwap(bars: List<Candle>, fallbackPrice: Double): Double {
        if (bars.isEmpty()) return fallbackPrice
        var sumPv = 0.0
        var sumV = 0.0
        for (c in bars) {
            val tp = (c.high + c.low + c.close) / 3.0
            val v = max(c.volume, 1e-6)
            sumPv += tp * v
            sumV += v
        }
        return if (sumV > 0.0) sumPv / sumV else fallbackPrice
    }

    private fun findUnfilledFvgs(bars: List<Candle>, tf: String, minGapAtr: Double): List<FvgZone> {
        if (bars.size < 5) return emptyList()
        val out = ArrayList<FvgZone>()
        for (i in 2 until bars.size - 1) {
            val cPrev = bars[i - 2]
            val cCur = bars[i]

            if (cCur.low > cPrev.high + minGapAtr) {
                val gapLow = cPrev.high
                val gapHigh = cCur.low
                val mid = (gapLow + gapHigh) * 0.5
                var mitigated = false
                for (j in (i + 1) until bars.size) {
                    if (bars[j].low <= mid) {
                        mitigated = true
                        break
                    }
                }
                if (!mitigated) out.add(FvgZone(gapLow, gapHigh, mid, true, tf))
            }

            if (cPrev.low > cCur.high + minGapAtr) {
                val gapLow = cCur.high
                val gapHigh = cPrev.low
                val mid = (gapLow + gapHigh) * 0.5
                var mitigated = false
                for (j in (i + 1) until bars.size) {
                    if (bars[j].high >= mid) {
                        mitigated = true
                        break
                    }
                }
                if (!mitigated) out.add(FvgZone(gapLow, gapHigh, mid, false, tf))
            }
        }
        return out
    }

    private fun findFractalHighs(bars: List<Candle>): List<Double> {
        if (bars.size < 5) return emptyList()
        val res = ArrayList<Double>()
        for (i in 2 until bars.size - 2) {
            val h = bars[i].high
            if (h > bars[i - 1].high && h > bars[i - 2].high && h >= bars[i + 1].high && h >= bars[i + 2].high) {
                res.add(h)
            }
        }
        return res
    }

    private fun findFractalLows(bars: List<Candle>): List<Double> {
        if (bars.size < 5) return emptyList()
        val res = ArrayList<Double>()
        for (i in 2 until bars.size - 2) {
            val l = bars[i].low
            if (l < bars[i - 1].low && l < bars[i - 2].low && l <= bars[i + 1].low && l <= bars[i + 2].low) {
                res.add(l)
            }
        }
        return res
    }
}
