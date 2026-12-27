package org.shipwrights.enderkinesis.body

/**
 * The charge at one end of a chain. Held input adds one tick of charge each tick, up to [MAX_CHARGE_TICKS]. When the
 * input falls, the power falls linearly to the input over the charge time, one level at a time; repower keeps the
 * charge that is left. State changes only on [update], so a held or idle end needs no ticks.
 */
class GreatChainCharge {
    private var charge = 0
    private var stamp = 0L
    private var level = 0
    private var releaseCharge = 0

    /** True while the output is above the input and still falls. */
    var decaying = false
        private set

    /** The power that enters the chain for a [raw] input at game time [now]. */
    fun update(raw: Int, now: Long): Int {
        val c = chargeAt(now)
        if (!decaying) {
            if (raw >= level) {
                level = raw
                charge = if (raw > 0) c else 0
                stamp = now
                return raw
            }
            charge = c
            releaseCharge = c
            stamp = now
            decaying = true
        }
        val held = held(c)
        if ((raw > 0 && raw >= held) || held == 0) {
            decaying = false
            level = raw
            charge = if (raw > 0) c else 0
            stamp = now
            return raw
        }
        return maxOf(raw, held)
    }

    private fun chargeAt(now: Long): Int {
        val dt = (now - stamp).coerceIn(0L, MAX_CHARGE_TICKS.toLong()).toInt()
        return when {
            decaying -> maxOf(charge - dt, 0)
            level > 0 -> minOf(charge + dt, MAX_CHARGE_TICKS)
            else -> charge
        }
    }

    // Rounds up, so the power reaches 0 only when the charge is gone.
    private fun held(c: Int): Int = if (c <= 0 || releaseCharge <= 0) 0 else (level * c + releaseCharge - 1) / releaseCharge

    companion object {
        /** 5 minutes. */
        const val MAX_CHARGE_TICKS = 6000
    }
}
