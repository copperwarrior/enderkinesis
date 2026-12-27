package org.shipwrights.enderkinesis.dimension

import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_LEAVE_START
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_RISE_START
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_TOTAL_SEC
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_UP_START
import org.shipwrights.enderkinesis.util.smoothstep
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

// The server picks the Ygann sea events from level game time; clients only run them (YgannSeaEventServer).

/**
 * [shaderId] is the EventKind uniform. [distance] and [turn] place the origin from the camera at the start.
 * Stage 0 starts at phase 0; stage k starts at [stageStarts] (k − 1). The timings are locked for the sounds.
 */
enum class YgannSeaEvent(
    internal val shaderId: Float,
    val durationSec: Double,
    internal val distance: Double,
    internal val turn: Double,
    private val stageStarts: DoubleArray,
) {
    PASSING(1f, 200.0, 620.0, Math.PI / 2, doubleArrayOf(0.15, 0.85)),
    LANTERN_RISE(5f, 160.0, 360.0, 0.0, doubleArrayOf(0.35, 0.7)),
    DEEP_DRUM(7f, 100.0, 500.0, Math.PI, doubleArrayOf(0.2, 0.8)),
    TENDRIL_RISE(
        9f, TENDRIL_TOTAL_SEC, 0.0, 0.0,
        doubleArrayOf(
            TENDRIL_RISE_START / TENDRIL_TOTAL_SEC,
            TENDRIL_UP_START / TENDRIL_TOTAL_SEC,
            TENDRIL_LEAVE_START / TENDRIL_TOTAL_SEC,
        ),
    );

    val durationTicks: Long get() = (durationSec * TICKS_PER_SEC).toLong()

    /** Stage 0..2 at [phase]: something comes / it passes / it is gone, and the like. */
    fun stageAt(phase: Double): Int {
        var stage = 0
        for (start in stageStarts) if (phase >= start) stage++
        return stage
    }
}

internal const val TICKS_PER_SEC = 20.0

private const val TENDRIL_SEED_SALT = 0x7E4D2153L

/** One event per slot at most; the window leaves at least [SEA_EVENT_MIN_GAP] after each event. */
internal const val SEA_EVENT_SLOT: Double = 1200.0
internal const val SEA_EVENT_MIN_GAP: Double = 900.0

// Chance per 20 min slot: Passing ~1 per 87 min, Lantern Rise and Deep Drum ~1 per 60 min each.
private const val PASSING_CHANCE = 0.23
private const val LANTERN_CHANCE = 0.335
private const val DRUM_CHANCE = 0.335

// The Tendril Rise is not in the slots: it comes 8 to 15 min after the last one started, when no other event runs.
private const val TENDRIL_GAP_MIN_SEC = 480.0
private const val TENDRIL_GAP_MAX_SEC = 900.0

/** Ticks from a Tendril Rise start (or the server start) to the next one. */
internal fun tendrilGapTicks(fromTick: Long): Long {
    val h = ygannHash01(fromTick.toInt(), (fromTick ushr 32).toInt(), 221)
    return ((TENDRIL_GAP_MIN_SEC + (TENDRIL_GAP_MAX_SEC - TENDRIL_GAP_MIN_SEC) * h) * TICKS_PER_SEC).toLong()
}

/** Integer hash to [0, 1]. Stable per (x, z, seed). The sea shaders have twins of it. */
internal fun ygannHash01(x: Int, z: Int, seed: Int): Double {
    var h = x * 374761393 + z * 668265263 + seed * 1013904223
    h = (h xor (h shr 13)) * 1274126177
    h = h xor (h shr 16)
    return (h and 0x7fffffff).toDouble() / 0x7fffffff.toDouble()
}

internal fun seaEventForSlot(slot: Long): YgannSeaEvent? {
    val h = ygannHash01(slot.toInt(), (slot ushr 32).toInt(), 211)
    return when {
        h < PASSING_CHANCE -> YgannSeaEvent.PASSING
        h < PASSING_CHANCE + LANTERN_CHANCE -> YgannSeaEvent.LANTERN_RISE
        h < PASSING_CHANCE + LANTERN_CHANCE + DRUM_CHANCE -> YgannSeaEvent.DEEP_DRUM
        else -> null
    }
}

/** Start time (game seconds) of [event] in [slot]. */
internal fun seaEventStart(slot: Long, event: YgannSeaEvent): Double {
    val window = SEA_EVENT_SLOT - SEA_EVENT_MIN_GAP - event.durationSec
    return slot * SEA_EVENT_SLOT + window * ygannHash01(slot.toInt(), (slot ushr 32).toInt(), 212)
}

/** Floor, so the start stays in its slot and the end keeps the full gap. */
internal fun seaEventStartTick(slot: Long, event: YgannSeaEvent): Long =
    floor(seaEventStart(slot, event) * TICKS_PER_SEC).toLong()

/** Floor of the slot index for a game time in seconds. */
internal fun seaEventSlot(t: Double): Long = floor(t / SEA_EVENT_SLOT).toLong()

internal fun seaEventSlotOfTick(tick: Long): Long = seaEventSlot(tick / TICKS_PER_SEC)

/** The cry picks of a natural event come from this, so all players hear the same cries. */
internal fun seaEventSlotSeed(slot: Long): Long = (slot xor 0x5EA5EA5EL) * -7046029254386353131L

/** Origin and unit x/z axis of an event in world space. The Passing travels along the axis; the Drum swells come against it. */
internal open class SeaEventPlacement {
    var originX = 0.0
    var originZ = 0.0
    var axisX = 1.0
    var axisZ = 0.0

    /** Places [event] ahead of a camera at ([camX], [camZ]) that looks along [yRotDeg]. */
    fun place(event: YgannSeaEvent, camX: Double, camZ: Double, yRotDeg: Float) {
        // Minecraft yaw: forward is (−sin, cos).
        val yaw = Math.toRadians(yRotDeg.toDouble())
        val fx = -sin(yaw)
        val fz = cos(yaw)
        originX = camX + fx * event.distance
        originZ = camZ + fz * event.distance
        axisX = fx * cos(event.turn) - fz * sin(event.turn)
        axisZ = fx * sin(event.turn) + fz * cos(event.turn)
    }

    fun drumSourceX(): Double = originX - axisX * DRUM_SOURCE_DIST
    fun drumSourceZ(): Double = originZ - axisZ * DRUM_SOURCE_DIST
}

internal const val DRUM_SOURCE_DIST = 3500.0
internal const val DRUM_SWELLS = 3
private const val DRUM_FRONT_START = DRUM_SOURCE_DIST - 1100.0
internal const val DRUM_SPEED = 34.0
private const val DRUM_SPACING_SEC = 9.0

/** Seconds into the Drum at which swell [i] forms. */
internal fun drumFormTime(i: Int): Double = i * DRUM_SPACING_SEC

/** Distance (blocks) from the drum source to swell [i]'s peak at [elapsed] seconds. */
internal fun drumFront(i: Int, elapsed: Double): Double =
    DRUM_FRONT_START + (elapsed - i * DRUM_SPACING_SEC) * DRUM_SPEED

/** Each later swell is weaker. */
internal fun drumSwellWeight(i: Int): Double = 1.0 - 0.25 * i

/** The Drum swells rise and settle over the event. */
internal fun drumEnvelope(phase: Double): Double = smoothstep(0.0, 0.12, phase) * (1.0 - smoothstep(0.8, 1.0, phase))

/** The visual sea lies this many blocks over the kill plane. */
internal const val YGANN_SEA_ABOVE_KILL_PLANE = 2.0

/** Speed change (blocks/s, so impulse per kg in N·s/kg) from the first swell near its start, at the sea. */
internal const val DRUM_SHOCK_DV = 3.0
/** Upward heave as a share of the outward push. */
internal const val DRUM_SHOCK_UP_SHARE = 0.25
/** Blocks above the sea at which the push falls to 1/e. */
internal const val DRUM_SHOCK_HEIGHT_FALLOFF = 300.0

/**
 * Speed change swell [i] gives a ship [dist] blocks from the drum source and [height] above the sea,
 * when the swell peak crosses it between [elapsedPrev] and [elapsed]. 0 when it does not cross.
 * The weight and envelope are the visual swell's, so the push follows the wave the player sees.
 */
internal fun drumShockDv(i: Int, elapsedPrev: Double, elapsed: Double, dist: Double, height: Double): Double {
    if (dist <= drumFront(i, elapsedPrev) || dist > drumFront(i, elapsed)) return 0.0
    // A ring spreads its energy, so the push falls as 1/sqrt of the radius.
    val spread = sqrt(DRUM_FRONT_START / max(dist, DRUM_FRONT_START))
    val lift = exp(-max(height, 0.0) / DRUM_SHOCK_HEIGHT_FALLOFF)
    val phase = elapsed / YgannSeaEvent.DEEP_DRUM.durationSec
    return DRUM_SHOCK_DV * drumSwellWeight(i) * drumEnvelope(phase) * spread * lift
}

/** Server thread only. Picks the running event from game ticks; [force] starts a debug event. */
internal class YgannSeaEventScheduler {
    var event: YgannSeaEvent? = null
        private set
    var startTick = 0L
        private set
    var seed = 0L
        private set

    private var forced: YgannSeaEvent? = null
    private var forcedStart = 0L
    private var forcedSeed = 0L

    /** Natural events that would start before this stay quiet, as after any event. */
    private var quietUntil = Long.MIN_VALUE

    private var tendrilStart = Long.MIN_VALUE
    private var tendrilSeed = 0L
    private var tendrilNext = Long.MIN_VALUE

    /** The forced event starts at [now] on the next [update]; a running event ends cut short. */
    fun force(event: YgannSeaEvent, now: Long, seed: Long) {
        forced = event
        forcedStart = now
        forcedSeed = seed
        tendrilStart = Long.MIN_VALUE
        quietUntil = now + event.durationTicks + (SEA_EVENT_MIN_GAP * TICKS_PER_SEC).toLong()
    }

    /**
     * True when a new event is running at [now] and the players must get it.
     * [tendrilAllowed]: a Tendril Rise can start, because a player is in the Abyss to place it by.
     */
    fun update(now: Long, tendrilAllowed: Boolean = false): Boolean {
        if (tendrilNext == Long.MIN_VALUE) tendrilNext = now + tendrilGapTicks(now)
        var next: YgannSeaEvent?
        var start: Long
        var nextSeed: Long
        val force = forced
        if (force != null && now < forcedStart + force.durationTicks) {
            next = force
            start = forcedStart
            nextSeed = forcedSeed
        } else if (tendrilStart != Long.MIN_VALUE && now < tendrilStart + YgannSeaEvent.TENDRIL_RISE.durationTicks) {
            forced = null
            next = YgannSeaEvent.TENDRIL_RISE
            start = tendrilStart
            nextSeed = tendrilSeed
        } else {
            forced = null
            val slot = seaEventSlotOfTick(now)
            next = seaEventForSlot(slot)
            start = if (next == null) 0L else seaEventStartTick(slot, next)
            nextSeed = seaEventSlotSeed(slot)
            if (next != null && (start < quietUntil || now < start || now >= start + next.durationTicks)) next = null
            if (next == null && tendrilAllowed && now >= tendrilNext) {
                next = YgannSeaEvent.TENDRIL_RISE
                start = now
                nextSeed = seaEventSlotSeed(now) xor TENDRIL_SEED_SALT
                tendrilStart = now
                tendrilSeed = nextSeed
                tendrilNext = now + tendrilGapTicks(now)
                // A slot event that would start during the rise is skipped, not shown late.
                quietUntil = maxOf(quietUntil, now + next.durationTicks)
            }
        }
        if (next == null) {
            event = null
            return false
        }
        val changed = next != event || start != startTick
        event = next
        startTick = start
        seed = nextSeed
        return changed
    }
}
