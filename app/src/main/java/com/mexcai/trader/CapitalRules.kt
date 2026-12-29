package com.mexcai.trader

/** v28.12: pure (Android-free, unit-testable) arithmetic of the working deposit, the Safe and the manual ceiling. */
object CapitalRules {

    /** New working deposit and the amount that has to go to the Safe. A ceiling below $100 means "no ceiling". */
    fun aboveCeiling(depositUsdt: Double, ceilingUsdt: Double): Pair<Double, Double> {
        if (ceilingUsdt < AppSettings.MIN_DEPOSIT_CEILING || depositUsdt <= ceilingUsdt + 0.005) return Pair(depositUsdt, 0.0)
        return Pair(ceilingUsdt, depositUsdt - ceilingUsdt)
    }

    /** Result of a settlement: working deposit, Safe, high-water mark and what has been moved. */
    class Settled(val work: Double, val safe: Double, val hwm: Double, val toWork: Double, val toSafe: Double)

    /**
     * v28.19: the monthly settlement of the crypto part (AppRuntime.checkAndApplyMonthlyHwmCompound) for the separate deposit of the
     * "Акції" tab: [share] of the new profit above the high-water mark stays in work, the rest goes to the Safe. A loss only lowers
     * the working deposit, and nothing goes to the Safe until it has been earned back.
     */
    fun settleMonth(work: Double, safe: Double, hwm: Double, profit: Double, share: Double): Settled {
        val equity = (work + profit).coerceIn(10.0, 10_000_000.0)
        val top = maxOf(hwm, 10.0)
        if (equity <= top) return Settled(equity, safe, top, equity - work, 0.0)
        val out = (equity - top) * (1.0 - share.coerceIn(0.0, 1.0))
        val left = (equity - out).coerceIn(10.0, 10_000_000.0)
        return Settled(left, safe + out, left, left - work, out)
    }

    /** 1 January: [part] of the Safe returns to work. The high-water mark moves by the same sum, so the transfer is not taken for a profit. */
    fun returnFromSafe(work: Double, safe: Double, hwm: Double, part: Double): Settled {
        val moved = safe * part.coerceIn(0.0, 1.0)
        val left = (work + moved).coerceIn(10.0, 10_000_000.0)
        return Settled(left, safe - moved, maxOf(hwm + moved, left), moved, -moved)
    }
}
