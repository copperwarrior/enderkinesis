package org.shipwrights.enderkinesis.entity

import kotlin.math.abs
import kotlin.math.sqrt
import org.shipwrights.enderkinesis.vine.gripCoordinate

/**
 * Sets [out] (x, y, z) to the feet point on the top line of a chain at [grip] (a node index): the node line, smoothed
 * over half a link to each side so the 90° link alternation does not bob the walker, raised by [topOffset].
 */
internal fun chainTopPoint(nodes: DoubleArray, count: Int, grip: Double, topOffset: Double, out: DoubleArray) {
    require(count >= 1 && out.size >= 3) { "need a node and a 3-slot out" }
    val last = (count - 1).toDouble()
    val back = (grip - SMOOTH_REACH).coerceIn(0.0, last)
    val mid = grip.coerceIn(0.0, last)
    val ahead = (grip + SMOOTH_REACH).coerceIn(0.0, last)
    for (axis in 0..2) {
        out[axis] = (gripCoordinate(nodes, count, back, axis) + 2.0 * gripCoordinate(nodes, count, mid, axis) +
            gripCoordinate(nodes, count, ahead, axis)) / 4.0
    }
    out[1] += topOffset
}

/**
 * The grip after a walk of [distance] blocks along the node line from [grip], toward the higher node indices when
 * [dir] is +1 and the lower when -1. It stops at the end node.
 */
internal fun advanceGrip(nodes: DoubleArray, count: Int, grip: Double, dir: Int, distance: Double): Double {
    require(dir == 1 || dir == -1) { "dir must be 1 or -1: $dir" }
    require(distance >= 0.0) { "distance must not be negative: $distance" }
    val last = (count - 1).toDouble()
    var g = grip.coerceIn(0.0, last)
    var left = distance
    // Each pass ends on a node or uses up the walk, so count + 1 passes are enough.
    for (pass in 0..count) {
        if (left <= 0.0 || (dir > 0 && g >= last) || (dir < 0 && g <= 0.0)) break
        val link = if (dir > 0) g.toInt().coerceAtMost(count - 2) else (Math.ceil(g).toInt() - 1).coerceAtLeast(0)
        val length = linkLength(nodes, link)
        val edge = if (dir > 0) (link + 1).toDouble() else link.toDouble()
        val span = abs(edge - g)
        if (length <= 0.0) {
            g = edge
            continue
        }
        val reach = span * length
        if (left >= reach) {
            g = edge
            left -= reach
        } else {
            g += dir * left / length
            left = 0.0
        }
    }
    return g
}

private fun linkLength(nodes: DoubleArray, link: Int): Double {
    val i = link * 3
    val dx = nodes[i + 3] - nodes[i]
    val dy = nodes[i + 4] - nodes[i + 1]
    val dz = nodes[i + 5] - nodes[i + 2]
    return sqrt(dx * dx + dy * dy + dz * dz)
}

/** Walk speed share on a slope whose sine is [sinPitch]: full on the level, [SLOPE_SLOW] less on a vertical. */
internal fun slopeSpeedScale(sinPitch: Double): Double = 1.0 - SLOPE_SLOW * abs(sinPitch).coerceAtMost(1.0)

/**
 * Column offsets (dx, dz pairs) within [radius], nearest first; ties keep x-then-z order. A search that takes the
 * first good column finds the nearest one.
 */
internal fun nearestFirstColumns(radius: Int): IntArray {
    require(radius >= 0) { "radius must not be negative: $radius" }
    val side = radius * 2 + 1
    val order = (0 until side * side).sortedBy { i ->
        val dx = i / side - radius
        val dz = i % side - radius
        dx * dx + dz * dz
    }
    val out = IntArray(order.size * 2)
    for ((k, i) in order.withIndex()) {
        out[k * 2] = i / side - radius
        out[k * 2 + 1] = i % side - radius
    }
    return out
}

/**
 * Indices into [edges] (pairs of node ids: edge k joins edges[2k] and edges[2k+1]) of a fewest-edge route from
 * [from] to [to]; empty when [from] is [to], null when no route exists.
 */
internal fun villageRoute(from: Long, to: Long, edges: LongArray): IntArray? {
    require(edges.size % 2 == 0) { "edges come in pairs" }
    if (from == to) return IntArray(0)
    val edgeCount = edges.size / 2
    val reachedBy = HashMap<Long, Int>()
    val queue = ArrayDeque<Long>()
    reachedBy[from] = -1
    queue.add(from)
    // Each node enters the queue once, so the loop ends.
    while (queue.isNotEmpty()) {
        val node = queue.removeFirst()
        if (node == to) break
        for (k in 0 until edgeCount) {
            val a = edges[k * 2]
            val b = edges[k * 2 + 1]
            val next = if (a == node) b else if (b == node) a else continue
            if (next in reachedBy) continue
            reachedBy[next] = k
            queue.add(next)
        }
    }
    if (to !in reachedBy) return null
    val path = ArrayList<Int>()
    var node = to
    while (node != from) {
        val k = reachedBy.getValue(node)
        path.add(k)
        node = if (edges[k * 2] == node) edges[k * 2 + 1] else edges[k * 2]
    }
    path.reverse()
    return path.toIntArray()
}

private const val SMOOTH_REACH = 0.5
private const val SLOPE_SLOW = 0.3
