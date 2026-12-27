package org.shipwrights.enderkinesis.block

import kotlin.math.max
import kotlin.math.roundToInt

const val CONVERSION_MIN_TICKS = 1200
const val CONVERSION_MAX_TICKS = 6000

/** Work: plan cells plus old leaves and old logs to remove. */
const val SMALL_TREE_WORK = 150
const val LARGE_TREE_WORK = 3000

/** Longest WogorBudBlock maturation (4 AGE steps × 7 ticks × 1.5), so the last bud matures near the target time. */
const val BUD_TAIL_TICKS = 42

/** The old tree is gone at this part of the time; the trunk buds wait for the old leaves to fall. */
const val ROT_END = 0.6

private const val CATCH_UP = 2.0
private const val CREDIT_CAP = 2.0

/** Ticks from the first bud to the last matured bud, at `wohlonSpreadSpeed` [speed]. */
fun conversionTicks(work: Int, speed: Int): Int {
    require(work >= 0) { "work must not be negative" }
    require(speed >= 1) { "speed must be 1 or more" }
    val t = ((work - SMALL_TREE_WORK).toDouble() / (LARGE_TREE_WORK - SMALL_TREE_WORK)).coerceIn(0.0, 1.0)
    val ticks = CONVERSION_MIN_TICKS + t * (CONVERSION_MAX_TICKS - CONVERSION_MIN_TICKS)
    return max(1, (ticks / speed).roundToInt())
}

/** Part of the job that one tick adds; the bud tail is kept free at the end. */
fun conversionProgressPerTick(work: Int, speed: Int): Double =
    1.0 / max(1, conversionTicks(work, speed) - BUD_TAIL_TICKS)

/** A stage that is late (waiting on buds or on the old leaves) catches up at [CATCH_UP] times its rate, not in one burst. */
fun paceCredit(credit: Double, rate: Double, behind: Boolean): Double = credit + if (behind) rate * CATCH_UP else rate

/** Unused credit does not bank past a small cap, so a blocked stage does not burst when it opens. */
fun spentCredit(credit: Double, spent: Int, rate: Double): Double =
    minOf(credit - spent, max(CREDIT_CAP, rate * CATCH_UP))

/** A job may run this many times its paced time before it ends. */
const val LIFETIME_FACTOR = 3

/** Bud growth does not follow `wohlonSpreadSpeed`, so a fast job still gets this long. */
const val MIN_LIFETIME_TICKS = 3600L

/** Ticks without one change before a job ends; longer than any bud or leaf wait of a live job. */
const val NO_PROGRESS_TICKS = 2400L

/** Ticks that a held job may wait for its chunks to tick before it ends; chunk generation fits in this. */
const val HOLD_WAIT_TICKS = 1200L

enum class ConversionExpiry { LIFETIME, NO_PROGRESS, UNREACHABLE }

/**
 * Counts only ticks in which the job could run, so a job out of reach waits and does not age.
 * [waited] counts ticks that a held job could not run.
 */
class ConversionClock {
    var age = 0L
        private set
    var idle = 0L
        private set
    var waited = 0L
        private set

    fun ran(changed: Boolean) {
        age++
        idle = if (changed) 0 else idle + 1
        waited = 0
    }

    fun paused(held: Boolean) {
        waited = if (held) waited + 1 else 0
    }

    fun restore(age: Long, idle: Long) {
        require(age >= 0 && idle >= 0) { "clock values must not be negative" }
        this.age = age
        this.idle = idle
    }
}

/** Null while the job may continue. [age] and [idle] count ticks in which the job could run. */
fun conversionExpiry(age: Long, idle: Long, work: Int, speed: Int, waited: Long = 0): ConversionExpiry? = when {
    age > max(MIN_LIFETIME_TICKS, LIFETIME_FACTOR.toLong() * conversionTicks(work, speed)) -> ConversionExpiry.LIFETIME
    idle > NO_PROGRESS_TICKS -> ConversionExpiry.NO_PROGRESS
    waited > HOLD_WAIT_TICKS -> ConversionExpiry.UNREACHABLE
    else -> null
}

fun conversionExpiry(clock: ConversionClock, work: Int, speed: Int): ConversionExpiry? =
    conversionExpiry(clock.age, clock.idle, work, speed, clock.waited)
