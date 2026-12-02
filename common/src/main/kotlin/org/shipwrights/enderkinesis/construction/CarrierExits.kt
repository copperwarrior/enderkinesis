package org.shipwrights.enderkinesis.construction

import it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue
import java.util.BitSet

/** Whether plan-frame cell ([x], [y], [z]) is solid once the plan is built: solid now, or a plan cell. */
internal fun interface FutureSolid {
    fun solid(x: Int, y: Int, z: Int): Boolean
}

/** The most cells one [FutureExits] box may hold: a bigger plan gets no map, and spots keep the old rank. */
const val EXITS_MAX_VOLUME = 1 shl 20

/**
 * The walls-in flood on the finished plan (user decision 2026-11-24): the carrier body bases that keep a way out of
 * the plan once every plan cell is built, flooded inward from the bases out of the plan, six neighbours a step. The
 * carrier may stand on its build anywhere but where its own building would wall it in: a base this flood does not
 * reach. One flood serves every spot; it runs in bounded steps over the plan's box.
 */
internal class FutureExits {
    private var x0 = 0
    private var y0 = 0
    private var z0 = 0
    private var sx = 0
    private var sy = 0
    private var sz = 0
    private val solid = BitSet()
    private val exit = BitSet()
    private val queue = IntArrayFIFOQueue()
    private var radii = IntArray(0)
    private var height = 0
    private var stage = Stage.IDLE
    private var cursor = 0

    /** The owner's key of the plan, frame and body this map was built for; [Long.MIN_VALUE] for none. */
    var key = Long.MIN_VALUE
        private set

    val ready: Boolean get() = stage == Stage.READY
    val building: Boolean get() = stage == Stage.SOLIDS || stage == Stage.SEEDS || stage == Stage.FLOOD

    private enum class Stage { IDLE, SOLIDS, SEEDS, FLOOD, READY }

    /**
     * Starts a map for [key] over the box from ([x0], [y0], [z0]) of size [sx] x [sy] x [sz], for a body of [height]
     * layers with chebyshev radius [radii] per layer (negative counts as 0). False, and no map, past
     * [EXITS_MAX_VOLUME] cells.
     */
    @Suppress("LongParameterList") // A key, a box and a body.
    fun start(key: Long, x0: Int, y0: Int, z0: Int, sx: Int, sy: Int, sz: Int, radii: IntArray, height: Int): Boolean {
        require(sx > 0 && sy > 0 && sz > 0) { "Box must not be empty: $sx x $sy x $sz" }
        require(height in 1..radii.size) { "Height $height is outside 1..${radii.size}" }
        this.key = key
        if (sx.toLong() * sy * sz > EXITS_MAX_VOLUME) {
            stage = Stage.IDLE
            return false
        }
        this.x0 = x0
        this.y0 = y0
        this.z0 = z0
        this.sx = sx
        this.sy = sy
        this.sz = sz
        if (this.radii.size < height) this.radii = IntArray(height)
        for (l in 0 until height) this.radii[l] = maxOf(radii[l], 0)
        this.height = height
        solid.clear()
        exit.clear()
        queue.clear()
        cursor = 0
        stage = Stage.SOLIDS
        return true
    }

    /** Drops the map. */
    fun clear() {
        key = Long.MIN_VALUE
        stage = Stage.IDLE
        queue.clear()
    }

    /** One step of at most [budget] cell reads or body fits. True once the map is ready. */
    fun step(budget: Int, world: FutureSolid, out: OutOfPlan): Boolean {
        require(budget > 0) { "Budget must be positive: $budget" }
        val volume = sx * sy * sz
        var left = budget
        while (left-- > 0) {
            when (stage) {
                Stage.SOLIDS -> {
                    if (cursor >= volume) {
                        cursor = 0
                        stage = Stage.SEEDS
                        continue
                    }
                    if (world.solid(xOf(cursor), yOf(cursor), zOf(cursor))) solid.set(cursor)
                    cursor++
                }
                Stage.SEEDS -> {
                    if (cursor >= volume) {
                        stage = Stage.FLOOD
                        continue
                    }
                    val i = cursor++
                    if (out.out(xOf(i), yOf(i), zOf(i)) && fits(xOf(i), yOf(i), zOf(i))) {
                        exit.set(i)
                        queue.enqueue(i)
                    }
                }
                Stage.FLOOD -> {
                    if (queue.isEmpty) {
                        stage = Stage.READY
                        return true
                    }
                    flood(queue.dequeueInt())
                }
                Stage.IDLE, Stage.READY -> return ready
            }
        }
        return ready
    }

    private fun flood(i: Int) {
        val x = xOf(i)
        val y = yOf(i)
        val z = zOf(i)
        for (d in 0 until NEIGHBOURS) {
            val nx = x + STEP_X[d]
            val ny = y + STEP_Y[d]
            val nz = z + STEP_Z[d]
            if (!inBox(nx, ny, nz)) continue
            val j = indexOf(nx, ny, nz)
            if (exit.get(j) || !fits(nx, ny, nz)) continue
            exit.set(j)
            queue.enqueue(j)
        }
    }

    /** A body base at ([x], [y], [z]) keeps a way out once the plan is built; true out of the box or with no map. */
    fun keepsWayOut(x: Int, y: Int, z: Int): Boolean {
        if (stage != Stage.READY || !inBox(x, y, z)) return true
        return exit.get(indexOf(x, y, z))
    }

    /** Every body cell over base ([x], [y], [z]) is free in the finished plan; cells out of the box are free. */
    private fun fits(x: Int, y: Int, z: Int): Boolean {
        for (l in 0 until height) {
            val r = radii[l]
            val cy = y + l
            for (cx in x - r..x + r) {
                for (cz in z - r..z + r) if (inBox(cx, cy, cz) && solid.get(indexOf(cx, cy, cz))) return false
            }
        }
        return true
    }

    private fun inBox(x: Int, y: Int, z: Int): Boolean = x >= x0 && x < x0 + sx && y >= y0 && y < y0 + sy && z >= z0 && z < z0 + sz
    private fun indexOf(x: Int, y: Int, z: Int): Int = ((y - y0) * sz + (z - z0)) * sx + (x - x0)
    private fun xOf(i: Int): Int = x0 + i % sx
    private fun zOf(i: Int): Int = z0 + (i / sx) % sz
    private fun yOf(i: Int): Int = y0 + i / (sx * sz)

    private companion object {
        const val NEIGHBOURS = 6
        val STEP_X = intArrayOf(1, -1, 0, 0, 0, 0)
        val STEP_Y = intArrayOf(0, 0, 1, -1, 0, 0)
        val STEP_Z = intArrayOf(0, 0, 0, 0, 1, -1)
    }
}
