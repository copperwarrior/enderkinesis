package org.shipwrights.enderkinesis.spell

import net.minecraft.core.BlockPos
import net.minecraft.world.level.Level
import kotlin.math.abs

/** True when gas can be in the cell (x, y, z) of one grid. */
fun interface CellTest {
    fun open(x: Int, y: Int, z: Int): Boolean
}

/** [GasField.open] over the cells of [level]; set [level] before use. One instance for each thread. */
class LevelCells : CellTest {
    var level: Level? = null
    private val pos = BlockPos.MutableBlockPos()

    override fun open(x: Int, y: Int, z: Int): Boolean = GasField.open(checkNotNull(level), pos.set(x, y, z))
}

private val AXIS_ORDERS = arrayOf(intArrayOf(0, 1, 2), intArrayOf(0, 2, 1), intArrayOf(1, 0, 2), intArrayOf(1, 2, 0), intArrayOf(2, 0, 1), intArrayOf(2, 1, 0))

/**
 * False when the move of ([sx], [sy], [sz]) from cell ([fx], [fy], [fz]) changes two or three axes and every order of
 * single-axis steps goes through a closed cell: the two cells then touch only by an edge or a corner of solids.
 * A move of more than one cell on an axis returns true; the ray test of the caller covers it.
 */
@Suppress("LongParameterList") // A cell and a step, unboxed.
fun faceStepOpen(fx: Int, fy: Int, fz: Int, sx: Int, sy: Int, sz: Int, cells: CellTest): Boolean {
    val changed = (if (sx != 0) 1 else 0) + (if (sy != 0) 1 else 0) + (if (sz != 0) 1 else 0)
    if (changed < 2 || abs(sx) > 1 || abs(sy) > 1 || abs(sz) > 1) return true
    for (order in AXIS_ORDERS) {
        var x = fx; var y = fy; var z = fz
        var open = true
        for (axis in order) {
            when (axis) {
                0 -> if (sx != 0) x += sx else continue
                1 -> if (sy != 0) y += sy else continue
                else -> if (sz != 0) z += sz else continue
            }
            if (!cells.open(x, y, z)) { open = false; break }
        }
        if (open) return true
    }
    return false
}

/** A breadth-first walk over the faces of open cells within [maxRadius] of a start cell. Not thread-safe: one per thread. */
class FaceWalk(private val maxRadius: Int) {
    private val side = 2 * maxRadius + 1
    private val reached = BooleanArray(side * side * side)

    /** The cells of the last [walk], nearest first by face steps, as codes for [dx], [dy] and [dz]. */
    val order = IntArray(side * side * side)

    fun dx(code: Int): Int = code % side - maxRadius
    fun dy(code: Int): Int = (code / side) % side - maxRadius
    fun dz(code: Int): Int = code / (side * side) - maxRadius

    /**
     * Fills [order] with the open cells within [radius] (on each axis) of ([cx], [cy], [cz]) that a chain of open faces
     * reaches. The start cell is always first. Returns how many.
     */
    fun walk(cx: Int, cy: Int, cz: Int, radius: Int, cells: CellTest): Int {
        require(radius in 0..maxRadius) { "radius $radius" }
        java.util.Arrays.fill(reached, false)
        val start = code(0, 0, 0)
        order[0] = start
        reached[start] = true
        var count = 1
        var next = 0
        while (next < count) {
            val c = order[next++]
            val x = dx(c); val y = dy(c); val z = dz(c)
            for (f in 0 until FACE_STEPS) {
                val nx = x + FACE_X[f]; val ny = y + FACE_Y[f]; val nz = z + FACE_Z[f]
                if (abs(nx) > radius || abs(ny) > radius || abs(nz) > radius) continue
                val n = code(nx, ny, nz)
                if (reached[n] || !cells.open(cx + nx, cy + ny, cz + nz)) continue
                reached[n] = true
                order[count++] = n
            }
        }
        return count
    }

    private fun code(x: Int, y: Int, z: Int): Int = (x + maxRadius) + side * ((y + maxRadius) + side * (z + maxRadius))

    private companion object {
        const val FACE_STEPS = 6
        // Direction.values() order (down, up, north, south, west, east), so the spill order stays as it was.
        val FACE_X = intArrayOf(0, 0, 0, 0, -1, 1)
        val FACE_Y = intArrayOf(-1, 1, 0, 0, 0, 0)
        val FACE_Z = intArrayOf(0, 0, -1, 1, 0, 0)
    }
}
