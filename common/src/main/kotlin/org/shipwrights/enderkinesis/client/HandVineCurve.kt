package org.shipwrights.enderkinesis.client

import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.vine.VINE_SAG
import org.shipwrights.enderkinesis.vine.VineRoute

/** Points of the kept shape between the marked point and the hand. */
private const val SHAPE_POINTS = 65
/** In this last share of the reach, the vine pulls straight. */
private const val TAUT_SHARE = 0.2

/** The sag of a hand vine as a share of its span: as a linked vine has it, and 0 at [reach]. */
internal fun handVineSag(distance: Double, reach: Double): Double =
    VINE_SAG * ((reach - distance) / (reach * TAUT_SHARE)).coerceIn(0.0, 1.0)

/** Puts the end of a vine from [start] to [hand] into [out]: the hand, or the point [reach] blocks toward it. True when short. */
internal fun handVineEnd(start: Vector3dc, hand: Vector3dc, reach: Double, out: Vector3d): Boolean {
    val distance = start.distance(hand)
    out.set(hand)
    if (distance <= reach) return false
    out.sub(start).mul(reach / distance).add(start)
    return true
}

/**
 * The drawn line from a marked point to a hand. A route is made once a tick at most; its offsets from the straight line
 * then go with the ends in each frame, and change over one tick.
 */
internal class HandVineCurve {
    private val path = RopePath()
    private var last = DoubleArray(SHAPE_POINTS * 3)
    private var now = DoubleArray(SHAPE_POINTS * 3)
    private var routed = false
    /** xyz per node, from the marked point. */
    val nodes: DoubleArray get() = path.rope
    val length: Double get() = path.length
    var count = 0
        private set

    fun clear() {
        count = 0
        routed = false
    }

    /** A tick with no new route: the last change is done. */
    fun keep() {
        System.arraycopy(now, 0, last, 0, now.size)
    }

    /** Takes the shape of [route], which goes from [start] to [end]. */
    fun follow(route: VineRoute, start: Vector3dc, end: Vector3dc) {
        val spare = last
        last = now
        now = spare
        if (route.count < 2) now.fill(0.0) else takeOffsets(route, start, end)
        if (!routed) keep()
        routed = true
    }

    private fun takeOffsets(route: VineRoute, start: Vector3dc, end: Vector3dc) {
        val p = route.nodes
        for (i in 0 until SHAPE_POINTS) {
            val t = i / (SHAPE_POINTS - 1.0)
            val along = t * (route.count - 1)
            val k = minOf(along.toInt(), route.count - 2)
            val s = along - k
            for (c in 0 until 3) {
                now[i * 3 + c] = p[k * 3 + c] + (p[k * 3 + 3 + c] - p[k * 3 + c]) * s - (start[c] + (end[c] - start[c]) * t)
            }
        }
    }

    /** Lays the vine for one frame from [start] to [end]; [partialTick] is the share of the change to the newest route. */
    fun lay(start: Vector3dc, end: Vector3dc, partialTick: Float) {
        if (!(start.distance(end) >= MIN_ROPE)) {
            count = 0
            return
        }
        val raw = path.reserve(SHAPE_POINTS)
        for (i in 0 until SHAPE_POINTS) {
            val t = i / (SHAPE_POINTS - 1.0)
            for (c in 0 until 3) {
                val k = i * 3 + c
                raw[k] = start[c] + (end[c] - start[c]) * t + last[k] + (now[k] - last[k]) * partialTick
            }
        }
        count = path.resample(SHAPE_POINTS)
    }
}
