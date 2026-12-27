package org.shipwrights.enderkinesis.client

import org.shipwrights.enderkinesis.vine.VINE_TARGET_SPACING

/** A shorter last link than this joins the link before it. */
private const val MIN_LAST_LINK = 0.05

/** Cuts a line of points into links of the vine spacing. The links count from the first point, so leaves near it stay in place. */
internal class RopePath {
    /** The points to cut, xyz per point; see [reserve]. */
    var raw = DoubleArray(0)
        private set
    /** The last [resample] result, xyz per node. */
    var rope = DoubleArray(0)
        private set
    /** The length of the last resampled line. */
    var length = 0.0
        private set

    /** [raw] with room for [points] points. */
    fun reserve(points: Int): DoubleArray {
        if (raw.size < points * 3) raw = DoubleArray(points * 3)
        return raw
    }

    /** The first [n] raw points as nodes [VINE_TARGET_SPACING] apart, and the last point, into [rope]; returns the node count. */
    fun resample(n: Int): Int {
        length = 0.0
        for (i in 0 until n - 1) length += nodeDistance(raw, i, i + 1)
        if (length < MIN_ROPE) return 0
        val nodes = (length / VINE_TARGET_SPACING).toInt() + 2
        if (rope.size < nodes * 3) rope = DoubleArray(nodes * 3)
        var count = 0
        var nextAt = 0.0
        var along = 0.0
        for (i in 0 until n - 1) {
            val segment = nodeDistance(raw, i, i + 1)
            // Each segment takes the nodes that fall in it; nextAt grows by one spacing per node, so this ends.
            while (nextAt <= along + segment && nextAt < length - MIN_LAST_LINK) {
                val s = if (segment > 0.0) (nextAt - along) / segment else 0.0
                val a = i * 3
                for (c in 0 until 3) rope[count * 3 + c] = raw[a + c] + (raw[a + 3 + c] - raw[a + c]) * s
                count++
                nextAt += VINE_TARGET_SPACING
            }
            along += segment
        }
        System.arraycopy(raw, (n - 1) * 3, rope, count * 3, 3)
        return count + 1
    }
}
