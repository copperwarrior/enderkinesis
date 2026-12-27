package org.shipwrights.enderkinesis.worldgen.fragment

import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState

/**
 * Makes the grid [template] and its [shape]'s rock only, with template row 0 at grid row [base] and template column 0
 * at ([fx0], [fz0]). By user rule each rock cell takes a block of the cut only: its column's own blocks in the cut's
 * order, counted down from the column's top rock (a column the cut left empty copies its nearest one).
 */
@Suppress("LongParameterList") // The grid, the template and its shape, where it sits, and its seed.
internal fun seatShaped(
    grid: FragmentGrid, states: Array<BlockState?>, template: TemplateBlocks, shape: TempleShape, fx0: Int, base: Int, fz0: Int,
    seed: Long,
) {
    val columns = cutColumns(grid, states)
    val rock = shape.rock(seed)
    val gx0 = fx0 - TempleShape.MARGIN
    val gz0 = fz0 - TempleShape.MARGIN
    for (i in grid.cells.indices) put(grid, states, i, null)
    val top = IntArray(shape.sizeX * shape.sizeZ) { -1 }
    for (i in rock.indices) {
        if (!rock[i]) continue
        val c = shape.xOf(i) + shape.zOf(i) * shape.sizeX
        top[c] = maxOf(top[c], shape.yOf(i))
    }
    for (i in rock.indices) {
        val x = gx0 + shape.xOf(i)
        val y = base + shape.yOf(i)
        val z = gz0 + shape.zOf(i)
        if (x !in 0 until grid.sizeX || y !in 0 until grid.sizeY || z !in 0 until grid.sizeZ) continue
        val cell = grid.index(x, y, z)
        if (shape.isBlock(i)) {
            val state = template.states[shape.templateIndex(i)] ?: continue
            // By user decision no grass from the template is placed.
            if (!state.`is`(Blocks.GRASS) && !state.`is`(Blocks.TALL_GRASS)) put(grid, states, cell, state)
            continue
        }
        if (!rock[i] || columns == null) continue
        val depth = top[shape.xOf(i) + shape.zOf(i) * shape.sizeX] - shape.yOf(i)
        put(grid, states, cell, cutLayer(columns[x + z * grid.sizeX], depth))
    }
}

private fun put(grid: FragmentGrid, states: Array<BlockState?>, i: Int, state: BlockState?) {
    states[i] = state
    grid.cells[i] = if (state == null) CELL_EMPTY else fragmentCellKind(state)
}
