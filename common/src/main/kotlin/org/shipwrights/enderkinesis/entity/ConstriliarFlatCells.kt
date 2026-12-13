package org.shipwrights.enderkinesis.entity

/**
 * Cell flags in flat arrays over a box round one plan's first cell; 0 is "not known". A new plan bumps the stamp, so
 * nothing is cleared.
 */
internal class ConstriliarFlatCells(private val sideXz: Int = SIDE_XZ, private val sideY: Int = SIDE_Y) {
    init {
        require(sideXz > 0 && sideY > 0) { "Box sides must be positive: $sideXz x $sideY" }
    }

    private val flags = IntArray(sideXz * sideXz * sideY)
    private val stamps = IntArray(flags.size)
    private var stamp = 0
    private var ox = 0
    private var oy = 0
    private var oz = 0

    fun recentre(x: Int, y: Int, z: Int) {
        if (++stamp == Int.MAX_VALUE) {
            stamps.fill(0)
            stamp = 1
        }
        ox = x - sideXz / 2
        oy = y - sideY / 2
        oz = z - sideXz / 2
    }

    /** Index of the cell, or -1 outside the box. */
    fun slot(x: Int, y: Int, z: Int): Int {
        val i = x - ox
        val j = y - oy
        val k = z - oz
        if (i !in 0 until sideXz || j !in 0 until sideY || k !in 0 until sideXz) return -1
        return (j * sideXz + k) * sideXz + i
    }

    fun get(slot: Int): Int = if (stamps[slot] == stamp) flags[slot] else 0

    fun put(slot: Int, value: Int) {
        flags[slot] = value
        stamps[slot] = stamp
    }

    companion object {
        /** Twice the plan range across, so a leg's goal is in the box of its start. */
        const val SIDE_XZ = 64
        const val SIDE_Y = 32
        const val SIZE = SIDE_XZ * SIDE_XZ * SIDE_Y
    }
}
