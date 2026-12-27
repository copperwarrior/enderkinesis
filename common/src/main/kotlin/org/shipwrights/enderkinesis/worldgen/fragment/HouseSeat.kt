package org.shipwrights.enderkinesis.worldgen.fragment

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import net.minecraft.core.BlockPos
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState

const val NO_GROUND = Int.MIN_VALUE

/** Deepest fill under a house pad; a deeper hole makes the spot unseatable. */
const val HOUSE_MAX_FILL = 6

/** Columns round the footprint whose ground eases from the pad back to the natural surface. */
const val HOUSE_BLEND_RING = 3

/** Pad row and the ground row each touched column ends at, by column index x + z * sizeX; [NO_GROUND] = untouched. */
class SeatPlan(val padRow: Int, val targets: IntArray)

/**
 * Plans a pad for a footprint of [fw] by [fd] columns at ([fx0], [fz0]) over [ground] (top ground row per column).
 * The pad sits at the footprint's median ground, never above [padMax]. Null when a footprint column has no ground,
 * leaves the grid, or needs more than [maxFill] rows of fill. With a [mask] (by x + z * fw) only its columns count, and
 * at least [minCover] of them need ground; the others stay as they are.
 */
@Suppress("LongParameterList", "CyclomaticComplexMethod") // A footprint rectangle and its limits.
fun planSeat(
    ground: IntArray, sizeX: Int, sizeZ: Int, fx0: Int, fz0: Int, fw: Int, fd: Int, padMax: Int,
    maxFill: Int = HOUSE_MAX_FILL, ring: Int = HOUSE_BLEND_RING, mask: BooleanArray? = null, minCover: Double = 1.0,
): SeatPlan? {
    require(ground.size == sizeX * sizeZ && fw > 0 && fd > 0 && maxFill >= 0 && ring >= 0)
    require(mask == null || mask.size == fw * fd) { "mask size" }
    if (fx0 < 0 || fz0 < 0 || fx0 + fw > sizeX || fz0 + fd > sizeZ) return null
    val heights = IntArray(fw * fd)
    var n = 0
    var wanted = 0
    for (z in 0 until fd) for (x in 0 until fw) {
        if (mask != null && !mask[x + z * fw]) continue
        wanted++
        val h = ground[(fx0 + x) + (fz0 + z) * sizeX]
        if (h == NO_GROUND) {
            if (mask == null) return null
            continue
        }
        heights[n++] = h
    }
    if (n == 0 || n < ceil(wanted * minCover)) return null
    heights.sort(0, n)
    val pad = minOf(heights[n / 2], padMax)
    if (pad < 0 || pad - heights[0] > maxFill) return null
    val targets = IntArray(sizeX * sizeZ) { NO_GROUND }
    for (z in 0 until sizeZ) for (x in 0 until sizeX) {
        val d = ringDistance(x, z, fx0, fz0, fw, fd)
        val c = x + z * sizeX
        when {
            d == 0 && mask != null && !mask[(x - fx0) + (z - fz0) * fw] -> Unit
            d == 0 -> targets[c] = pad
            d <= ring && ground[c] != NO_GROUND -> targets[c] = pad + ((ground[c] - pad) * d / (ring + 1.0)).roundToInt()
        }
    }
    return SeatPlan(pad, targets)
}

/**
 * Ground that a house can stand on: a full-cube block. A flower, crop or half of a tall plant set on the pad row
 * leaves a hole, and a double plant without its other half turns to air on its next shape update.
 */
internal fun isGround(state: BlockState?): Boolean =
    state != null && !state.isAir && state.fluidState.isEmpty &&
        !state.`is`(BlockTags.LEAVES) && !state.`is`(BlockTags.LOGS) &&
        state.isCollisionShapeFullBlock(EmptyBlockGetter.INSTANCE, BlockPos.ZERO)

/** Top ground row of each column, by x + z * sizeX. Bounded by the grid height. */
internal fun groundRows(grid: FragmentGrid, states: Array<BlockState?>): IntArray {
    val out = IntArray(grid.sizeX * grid.sizeZ) { NO_GROUND }
    for (z in 0 until grid.sizeZ) for (x in 0 until grid.sizeX) {
        for (y in grid.sizeY - 1 downTo 0) {
            val i = grid.index(x, y, z)
            if (grid.cells[i] == CELL_SOLID && isGround(states[i])) {
                out[x + z * grid.sizeX] = y
                break
            }
        }
    }
    return out
}

/**
 * Sets [house] on the fragment's own surface with its footprint centred on the grid's middle column. Every footprint
 * column is raised or trimmed to the pad row and the ring round it eases back to the natural surface; a column keeps
 * its own top block and builds up with the block under it. Returns the pad row, or [NO_GROUND] when the spot cannot
 * seat the house.
 */
fun seatHouse(grid: FragmentGrid, states: Array<BlockState?>, centreX: Int, centreZ: Int, seat: SeatTemplate, seed: Long = 0L): Int {
    val house = seat.blocks
    val fx0 = centreX + lowOf(house.sizeX)
    val fz0 = centreZ + lowOf(house.sizeZ)
    val ground = groundRows(grid, states)
    val plan = planSeat(
        ground, grid.sizeX, grid.sizeZ, fx0, fz0, house.sizeX, house.sizeZ, grid.sizeY - (house.sizeY - seat.groundRow),
        mask = seat.mask, minCover = seat.minCover,
    ) ?: return NO_GROUND
    // Template row 0 goes this far up the grid; the ground row sits on the pad.
    val base = plan.padRow - seat.groundRow
    if (base < 0) return NO_GROUND
    seat.shape?.let {
        seatShaped(grid, states, house, it, fx0, base, fz0, seed)
        return plan.padRow
    }
    // An ungraded seat keeps the cut's own surface; the pad only sets the height.
    if (seat.grade) for (z in 0 until grid.sizeZ) for (x in 0 until grid.sizeX) {
        val c = x + z * grid.sizeX
        val target = plan.targets[c]
        val h = ground[c]
        if (target == NO_GROUND || h == NO_GROUND) continue
        val top = states[grid.index(x, h, z)]
        val under = states.getOrNull(if (h > 0) grid.index(x, h - 1, z) else -1)
        val soil = if (isGround(under)) under else top
        for (y in target + 1 until grid.sizeY) set(grid, states, grid.index(x, y, z), null)
        for (y in h until target) set(grid, states, grid.index(x, y, z), soil)
        set(grid, states, grid.index(x, target, z), top)
    }
    // By user rule only the cut's own blocks fill: each column's block under its top, as the cut holds it.
    val subsoil = cutColumns(grid, states)?.let { cols -> Array(cols.size) { cutLayer(cols[it], 1) } }
    for (i in house.states.indices) {
        val state = house.states[i] ?: continue
        val row = base + house.yOf(i)
        val cell = grid.index(fx0 + house.xOf(i), row, fz0 + house.zOf(i))
        // Air above the pad clears what a masked-out column kept; pad-row and lower air keeps the ground's own blocks.
        if (state.isAir) {
            if (row > plan.padRow) set(grid, states, cell, null)
            continue
        }
        // By user decision no grass from the template is placed: the ground under it keeps its own surface.
        if (state.`is`(Blocks.GRASS_BLOCK) || state.`is`(Blocks.GRASS) || state.`is`(Blocks.TALL_GRASS)) continue
        set(grid, states, cell, state)
    }
    if (subsoil != null) fillVoids(grid, states, house, fx0, base, fz0, subsoil)
    return plan.padRow
}

/**
 * A template and how it sits: its [groundRow] goes on the pad; a [mask] footprint needs ground under [minCover] of it.
 * [grade] levels the footprint to the pad. A [shape] replaces all of that: the fragment becomes the template and the
 * shape's rock, dressed in the cut's own blocks.
 */
@Suppress("LongParameterList") // How one template sits, all optional past the template.
class SeatTemplate(
    val blocks: TemplateBlocks, val groundRow: Int = 0, val mask: BooleanArray? = null, val minCover: Double = 1.0,
    val grade: Boolean = true, val shape: TempleShape? = null,
) {
    init {
        require(groundRow in 0 until blocks.sizeY) { "ground row $groundRow" }
        require(minCover in 0.0..1.0) { "cover $minCover" }
    }
}


/**
 * By user rule every structure-void cell of a seated template holds a block: an empty one takes its column's natural
 * [subsoil] (by x + z * sizeX), read before the template went in.
 */
@Suppress("LongParameterList") // A template, where it sits, and the fill.
private fun fillVoids(
    grid: FragmentGrid, states: Array<BlockState?>, house: TemplateBlocks, fx0: Int, base: Int, fz0: Int, subsoil: Array<BlockState>,
) {
    for (i in house.states.indices) {
        if (house.states[i] != null) continue
        val x = fx0 + house.xOf(i)
        val z = fz0 + house.zOf(i)
        val cell = grid.index(x, base + house.yOf(i), z)
        if (grid.cells[cell] == CELL_EMPTY) set(grid, states, cell, subsoil[x + z * grid.sizeX])
    }
}


private fun set(grid: FragmentGrid, states: Array<BlockState?>, i: Int, state: BlockState?) {
    states[i] = state
    grid.cells[i] = if (state == null) CELL_EMPTY else fragmentCellKind(state)
}

/** Chebyshev distance of a column from a rectangle of columns; 0 inside it. */
internal fun ringDistance(x: Int, z: Int, fx0: Int, fz0: Int, fw: Int, fd: Int): Int =
    max(max(max(fx0 - x, x - (fx0 + fw - 1)), max(fz0 - z, z - (fz0 + fd - 1))), 0)
