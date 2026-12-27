package org.shipwrights.enderkinesis.client

import kotlin.math.sqrt

/** The drawn vine goes from the last stand-in shape to the real chain over this time, so the hand-off shows no jump. */
private const val HANDOFF_BLEND_NANOS = 150e6
internal const val MIN_ROPE = 1e-3

/** A stand-in shape that a real vine takes over from, with the arc-length share of each node. */
internal class RopeBlend(private val start: Long = System.nanoTime()) {
    private var points = DoubleArray(0)
    private var along = DoubleArray(0)
    private var count = 0

    /** Copies the first [nodes] nodes of [from] as the shape to go from. */
    fun take(from: DoubleArray, nodes: Int): RopeBlend {
        require(nodes >= 2) { "A rope shape of $nodes nodes" }
        if (along.size < nodes) {
            points = DoubleArray(nodes * 3)
            along = DoubleArray(nodes)
        }
        from.copyInto(points, 0, 0, nodes * 3)
        count = nodes
        var total = 0.0
        for (i in 1 until nodes) {
            total += nodeDistance(points, i - 1, i)
            along[i] = total
        }
        if (total > 0.0) for (i in 1 until nodes) along[i] /= total
        return this
    }

    /**
     * Mixes the stand-in shape into the [nodes] drawn nodes in [out]; false once the blend is over. Each node takes the
     * stand-in point at its own arc-length share, as the two have other node counts.
     */
    fun mixInto(out: DoubleArray, nodes: Int): Boolean {
        val left = 1.0 - (System.nanoTime() - start) / HANDOFF_BLEND_NANOS
        if (left <= 0.0) return false
        val w = left * left * (3.0 - 2.0 * left)
        var total = 0.0
        for (i in 1 until nodes) total += nodeDistance(out, i - 1, i)
        if (total < MIN_ROPE || count < 2) return true
        var at = 0.0
        var px = out[0]; var py = out[1]; var pz = out[2]
        var j = 0
        for (i in 0 until nodes) {
            val k = i * 3
            val x = out[k]; val y = out[k + 1]; val z = out[k + 2]
            if (i > 0) {
                val dx = x - px; val dy = y - py; val dz = z - pz
                at += sqrt(dx * dx + dy * dy + dz * dz)
            }
            px = x; py = y; pz = z
            val share = at / total
            // share only grows, so j only moves forward and stays under count.
            while (j < count - 2 && along[j + 1] < share) j++
            val span = along[j + 1] - along[j]
            val s = if (span > 0.0) ((share - along[j]) / span).coerceIn(0.0, 1.0) else 0.0
            val a = j * 3
            for (c in 0 until 3) {
                val target = points[a + c] + (points[a + 3 + c] - points[a + c]) * s
                out[k + c] += (target - out[k + c]) * w
            }
        }
        return true
    }
}

internal fun nodeDistance(p: DoubleArray, a: Int, b: Int): Double {
    val dx = p[b * 3] - p[a * 3]; val dy = p[b * 3 + 1] - p[a * 3 + 1]; val dz = p[b * 3 + 2] - p[a * 3 + 2]
    return sqrt(dx * dx + dy * dy + dz * dz)
}
