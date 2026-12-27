package org.shipwrights.enderkinesis.worldgen.fragment

import net.minecraft.world.level.block.state.BlockState

/**
 * By user rule a fragment's added blocks come only from its own source cut. Each grid column's ground blocks, top down,
 * as the cut holds them; a column with none takes the nearest column that has some (by chessboard rings). Null when the
 * cut holds no ground at all.
 */
internal fun cutColumns(grid: FragmentGrid, states: Array<BlockState?>): Array<Array<BlockState>>? {
    val columns = arrayOfNulls<Array<BlockState>>(grid.sizeX * grid.sizeZ)
    for (z in 0 until grid.sizeZ) for (x in 0 until grid.sizeX) {
        val list = ArrayList<BlockState>()
        for (y in grid.sizeY - 1 downTo 0) {
            val state = states[grid.index(x, y, z)] ?: continue
            if (isGround(state)) list.add(state)
        }
        if (list.isNotEmpty()) columns[x + z * grid.sizeX] = list.toTypedArray()
    }
    if (columns.all { it == null }) return null
    // Breadth-first from the filled columns, so each empty one copies its nearest; every column joins once.
    val queue = IntArray(columns.size)
    var tail = 0
    for (c in columns.indices) if (columns[c] != null) queue[tail++] = c
    var head = 0
    while (head < tail) {
        val c = queue[head++]
        val x = c % grid.sizeX
        val z = c / grid.sizeX
        for (dz in -1..1) for (dx in -1..1) {
            val nx = x + dx
            val nz = z + dz
            if (nx !in 0 until grid.sizeX || nz !in 0 until grid.sizeZ) continue
            val o = nx + nz * grid.sizeX
            if (columns[o] != null) continue
            columns[o] = columns[c]
            queue[tail++] = o
        }
    }
    return Array(columns.size) { checkNotNull(columns[it]) }
}

/** The block [depth] rows under the top of [column], in the cut's own order; its deepest block past the end. */
internal fun cutLayer(column: Array<BlockState>, depth: Int): BlockState = column[depth.coerceIn(0, column.size - 1)]
