package org.shipwrights.enderkinesis.body

import net.minecraft.world.phys.shapes.VoxelShape
import kotlin.math.max
import kotlin.math.min

/**
 * A copy of the shape limits of vs-core SolidShapeUtilsImpl.generateShapeFromBoxes (MAX_BOXES 10, MAX_POINTS 20).
 * Over them, VS2 makes the block a full cube. Boxes are inclusive pixel ranges: x0, y0, z0, x1, y1, z1.
 */
internal object VsTerrainBudget {
    private const val MAX_BOXES = 10
    private const val MAX_POINTS = 20
    private const val MAX_RAW_BOXES = 21

    /** The VS2 MassDatapackResolver.generateShapeFromVoxel steps: raw box limit, 1/16 rounding, range check, then [fits]. */
    fun fits(shape: VoxelShape): Boolean {
        val boxes = ArrayList<IntArray>()
        shape.forAllBoxes { x0, y0, z0, x1, y1, z1 ->
            boxes.add(intArrayOf(px(x0), px(y0), px(z0), px(x1) - 1, px(y1) - 1, px(z1) - 1))
        }
        if (boxes.size > MAX_RAW_BOXES || boxes.any { box -> box.any { it < 0 || it > 15 } }) return false
        return fits(boxes)
    }

    private fun px(v: Double) = Math.round(v * 16.0).toInt()

    fun fits(pos: MutableList<IntArray>): Boolean {
        merge(pos)
        if (pos.size > MAX_BOXES) return false
        var neg = mutableListOf(intArrayOf(0, 0, 0, 15, 15, 15))
        for (p in pos) neg = cut(neg, p)
        merge(neg)
        return neg.size <= MAX_BOXES && points(pos) <= MAX_POINTS
    }

    private fun merge(boxes: MutableList<IntArray>) {
        var i = 0
        while (i < boxes.size) {
            var j = i + 1
            while (j < boxes.size) {
                val m = tryMerge(boxes[i], boxes[j])
                if (m == null) {
                    j++
                    continue
                }
                boxes[i] = m
                boxes[j] = boxes[boxes.size - 1]
                boxes.removeAt(boxes.size - 1)
                // As vs-core: start again after each merge.
                i = 0
                j = 1
            }
            i++
        }
    }

    private fun tryMerge(a: IntArray, b: IntArray): IntArray? {
        for (axis in 0..2) {
            val same = (0..2).filter { it != axis }.all { a[it] == b[it] && a[it + 3] == b[it + 3] }
            if (same && a[axis] <= b[axis + 3] + 1 && a[axis + 3] + 1 >= b[axis]) {
                return a.copyOf().also {
                    it[axis] = min(a[axis], b[axis])
                    it[axis + 3] = max(a[axis + 3], b[axis + 3])
                }
            }
        }
        return null
    }

    private fun meets(b: IntArray, c: IntArray) = (0..2).all { b[it] <= c[it + 3] && b[it + 3] >= c[it] }

    private fun cut(boxes: MutableList<IntArray>, c: IntArray): MutableList<IntArray> {
        if (boxes.none { meets(it, c) }) return boxes
        val out = ArrayList<IntArray>()
        for (b in boxes) {
            if (!meets(b, c)) {
                out.add(b)
                continue
            }
            if (b[0] < c[0]) out.add(intArrayOf(b[0], b[1], b[2], c[0] - 1, b[4], b[5]))
            if (b[3] > c[3]) out.add(intArrayOf(c[3] + 1, b[1], b[2], b[3], b[4], b[5]))
            if (b[1] < c[1]) out.add(intArrayOf(c[0], b[1], b[2], c[3], c[1] - 1, b[5]))
            if (b[4] > c[4]) out.add(intArrayOf(c[0], c[4] + 1, b[2], c[3], b[4], b[5]))
            if (b[2] < c[2]) out.add(intArrayOf(c[0], c[1], b[2], c[3], c[4], c[2] - 1))
            if (b[5] > c[5]) out.add(intArrayOf(c[0], c[1], c[5] + 1, c[3], c[4], b[5]))
        }
        return out
    }

    private fun points(boxes: List<IntArray>): Int = boxes.sumOf<IntArray> { b ->
        val x = b[3] + 1 - b[0]
        val y = b[4] + 1 - b[1]
        val z = b[5] + 1 - b[2]
        val flat = (x * 2 <= y && x * 2 <= z) || (y * 2 <= x && y * 2 <= z) || (z * 2 <= x && z * 2 <= y)
        val post = (x >= 2 * y && x >= 2 * z) || (y >= 2 * x && y >= 2 * z) || (z >= 2 * x && z >= 2 * y)
        val count: Int = when {
            flat -> 4
            post -> 3
            boxes.size == 1 -> 8
            else -> 1
        }
        count
    }
}
