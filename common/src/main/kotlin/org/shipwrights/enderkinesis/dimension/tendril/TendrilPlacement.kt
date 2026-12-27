package org.shipwrights.enderkinesis.dimension.tendril

import net.minecraft.util.RandomSource
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

internal const val SPREAD_RADIUS = 400.0
internal const val SHIP_CLEARANCE = 60.0
internal const val MAX_PLACE_TRIES = 64
internal const val MAX_SPREAD_ROUNDS = 16

/**
 * Fills [xs], [zs] and [heights] for all [TENDRIL_COUNT] tendrils, anchored at ([ax], [az]).
 * Each tendril keeps its [tendrilBound] circle clear of the earlier ones.
 * A round that finds no free spot widens the spread by the tendril's own bound.
 * After [MAX_SPREAD_ROUNDS] rounds the tendril goes just outside every earlier circle.
 */
internal fun placeTendrils(
    random: RandomSource, ax: Double, az: Double,
    xs: DoubleArray, zs: DoubleArray, heights: DoubleArray, shipGap: (Double, Double) -> Double,
) {
    require(xs.size == TENDRIL_COUNT && zs.size == TENDRIL_COUNT && heights.size == TENDRIL_COUNT) { "Bad tendril arrays" }
    for (i in 0 until TENDRIL_COUNT) {
        heights[i] = TENDRIL_HEIGHTS[random.nextInt(TENDRIL_HEIGHTS.size)]
        val bound = tendrilBound(heights[i])
        var placed = false
        var round = 0
        while (!placed && round < MAX_SPREAD_ROUNDS) {
            placed = pickPoint(random, ax, az, SPREAD_RADIUS + round * bound, xs, zs, heights, i, shipGap)
            round++
        }
        if (!placed) placeOutside(ax, az, xs, zs, heights, i)
    }
}

/** A free random point within [radius] of the anchor; ship-clear wins at once, else the point farthest from ships. False when no try is free. */
@Suppress("LongParameterList") // Placement state travels as parallel arrays, like tendrilPlan.
private fun pickPoint(
    random: RandomSource, ax: Double, az: Double, radius: Double,
    xs: DoubleArray, zs: DoubleArray, heights: DoubleArray, i: Int, shipGap: (Double, Double) -> Double,
): Boolean {
    var bestGap = Double.NEGATIVE_INFINITY
    var found = false
    for (t in 0 until MAX_PLACE_TRIES) {
        val a = random.nextDouble() * 2.0 * Math.PI
        val r = radius * sqrt(random.nextDouble())
        val x = ax + r * cos(a)
        val z = az + r * sin(a)
        if (overlapsPlaced(x, z, heights[i], xs, zs, heights, i)) continue
        val gap = shipGap(x, z)
        if (gap > bestGap) {
            bestGap = gap
            xs[i] = x
            zs[i] = z
            found = true
        }
        if (gap >= SHIP_CLEARANCE) return true
    }
    return found
}

private fun placeOutside(ax: Double, az: Double, xs: DoubleArray, zs: DoubleArray, heights: DoubleArray, i: Int) {
    var d = 0.0
    for (j in 0 until i) d = max(d, hypot(xs[j] - ax, zs[j] - az) + tendrilBound(heights[j]))
    xs[i] = ax + d + tendrilBound(heights[i]) + 1.0
    zs[i] = az
}

/** True when the bound circle at (x, z) overlaps the circle of any of the first [count] placed tendrils. */
internal fun overlapsPlaced(x: Double, z: Double, height: Double, xs: DoubleArray, zs: DoubleArray, heights: DoubleArray, count: Int): Boolean {
    for (j in 0 until count) {
        val min = tendrilBound(height) + tendrilBound(heights[j])
        val dx = x - xs[j]
        val dz = z - zs[j]
        if (dx * dx + dz * dz < min * min) return true
    }
    return false
}
