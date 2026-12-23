package com.mexcai.trader

/** v28.12: pure (Android-free, unit-testable) arithmetic of the working deposit, the Safe and the manual ceiling. */
object CapitalRules {

    /** New working deposit and the amount that has to go to the Safe. A ceiling below $100 means "no ceiling". */
    fun aboveCeiling(depositUsdt: Double, ceilingUsdt: Double): Pair<Double, Double> {
        if (ceilingUsdt < AppSettings.MIN_DEPOSIT_CEILING || depositUsdt <= ceilingUsdt + 0.005) return Pair(depositUsdt, 0.0)
        return Pair(ceilingUsdt, depositUsdt - ceilingUsdt)
    }
}
