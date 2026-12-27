package org.shipwrights.enderkinesis.worldgen.fragment

import it.unimi.dsi.fastutil.objects.Reference2DoubleOpenHashMap
import kotlin.math.abs
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.EmptyBlockGetter
import net.minecraft.world.level.block.FallingBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.levelgen.structure.BoundingBox
import net.minecraft.world.level.levelgen.structure.StructureStart
import org.shipwrights.enderkinesis.body.isSolidHost
import org.shipwrights.enderkinesis.mixin.ChunkMapGetChunksAccessor
import org.shipwrights.enderkinesis.physics.ConcretionLift
import org.valkyrienskies.mod.common.BlockStateInfo

/** Blocks and concretion spots of one fragment, ready to place. Grid cell (centreX, centreY, centreZ) is the spot. */
class HarvestedFragment(
    val grid: FragmentGrid,
    val states: Array<BlockState?>,
    val centreX: Int,
    val centreY: Int,
    val centreZ: Int,
    val concretionSpots: List<ConcretionSpot>,
    val blockCount: Int,
    /** Grid cell of a placed template's (0, 0, 0): a seated house or the temple; null for a plain fragment. */
    val templateOrigin: BlockPos? = null,
) {
    /** A concretion host whose [face] is sturdy, so the anchor on it survives a neighbour update. */
    fun isAnchorHost(cell: Int, face: Direction): Boolean {
        val state = states[cell] ?: return false
        return isFragmentHost(grid, states, cell) && state.isFaceSturdy(EmptyBlockGetter.INSTANCE, BlockPos.ZERO, face)
    }
}

/** Any solid block with collision holds a concretion. A falling block does not: onPlace schedules its fall in the shipyard too. */
internal fun isFragmentHost(grid: FragmentGrid, states: Array<BlockState?>, cell: Int): Boolean {
    val state = states[cell]
    return grid.cells[cell] == CELL_SOLID && state != null && state.block !is FallingBlock &&
        isSolidHost(state.isAir, !state.fluidState.isEmpty, !state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO).isEmpty)
}

/** What a seated house needs of a spot: rows of air above the ground, and the footprint's half sizes for the level test. */
class SpotNeeds(val headroom: Int, val halfX: Int, val halfZ: Int, val house: SeatTemplate)

/**
 * The column and cut level of one fragment in its slot. [bottomY] is the lowest Y the cut can reach. [seats] is false
 * when no sampled column can seat the house; the caller then uses up the layer and retries, as a failed cut would.
 */
class FragmentSpot(val x: Int, val y: Int, val z: Int, val headroom: Int, val bottomY: Int, val seats: Boolean = true)

/** A cut that [FragmentHarvest.readRows] reads over several ticks; the quarry chunks must stay loaded until [done]. */
class FragmentCut internal constructor(val spot: FragmentSpot, val outline: FragmentOutline, val seed: Long, val floor: Int) {
    val reach = outline.reach
    val depth = outline.maxDepth
    val grid = FragmentGrid(2 * reach + 1, depth + spot.headroom + 1, 2 * reach + 1)
    val states = arrayOfNulls<BlockState>(grid.cells.size)
    var nextDz = -reach
    val done: Boolean get() = nextDz > reach
}

/** Server thread only; the quarry chunks must be loaded. */
object FragmentHarvest {
    /** Open-sky headroom: tall enough for trees and most surface structure pieces. */
    const val MAX_HEADROOM = 24
    private const val MIN_CAVE_HEADROOM = 3

    /** Keeps the cut off the bedrock floor and roof. */
    private const val FLOOR_MARGIN = 6
    private const val CEILING_MARGIN = 6

    private const val SAMPLES_PER_SIDE = 4
    private const val STRUCTURE_BONUS = 4.0
    private const val POCKET_BONUS = 1.0
    private const val LAND_BONUS_PER_PROBE = 0.5

    /** Fewer blocks than this is not worth a ship. */
    private const val MIN_BLOCKS = 24

    /** VS2's fallback mass for a block without datapack mass. */
    private const val DEFAULT_BLOCK_MASS = 1000.0

    private val cursor = BlockPos.MutableBlockPos()

    private fun ServerLevel.topLimit(): Int =
        if (dimensionType().hasCeiling()) minBuildHeight + dimensionType().logicalHeight() - CEILING_MARGIN else maxBuildHeight - 1

    private fun ServerLevel.bottomLimit(): Int = minBuildHeight + FLOOR_MARGIN

    // Plants, leaves and logs do not count as ground, so a tree top is never taken for the surface.
    private fun isOpen(state: BlockState): Boolean =
        state.isAir || state.canBeReplaced() || state.`is`(BlockTags.LEAVES) || state.`is`(BlockTags.LOGS)

    /**
     * Picks the best column of the slot below [limitY]: one with ground, and better with a structure piece,
     * a fluid pocket or more land around. The first use of a slot takes the top surface; later uses take caves below.
     * A [seat] needs [SpotNeeds.headroom] rows of air and prefers level ground over its footprint.
     */
    @Suppress("LongParameterList") // The slot, the outline and what the seat needs.
    fun pickSpot(
        source: ServerLevel, slotChunkX: Int, slotChunkZ: Int, outline: FragmentOutline, limitY: Int, seed: Long,
        seat: SpotNeeds? = null,
    ): FragmentSpot? {
        val firstUse = limitY == Int.MAX_VALUE
        val reach = outline.reach
        val minX = slotChunkX * 16 + reach
        val minZ = slotChunkZ * 16 + reach
        val span = SLOT_CHUNKS * 16 - 1 - 2 * reach
        if (span < 0) return null
        val boxes = structureBoxes(source, slotChunkX, slotChunkZ)
        var best: FragmentSpot? = null
        var bestScore = Double.NEGATIVE_INFINITY
        var anyBest: FragmentSpot? = null
        var anyScore = Double.NEGATIVE_INFINITY
        var h = seed
        for (sx in 0 until SAMPLES_PER_SIDE) for (sz in 0 until SAMPLES_PER_SIDE) {
            h = mix64(h)
            val jitterX = (unitOf(h) - 0.5) * span / SAMPLES_PER_SIDE
            h = mix64(h)
            val jitterZ = (unitOf(h) - 0.5) * span / SAMPLES_PER_SIDE
            val x = minX + (((sx + 0.5) * span / SAMPLES_PER_SIDE + jitterX).toInt()).coerceIn(0, span)
            val z = minZ + (((sz + 0.5) * span / SAMPLES_PER_SIDE + jitterZ).toInt()).coerceIn(0, span)
            val spot = surfaceAt(source, x, z, outline, minOf(limitY, source.topLimit()), firstUse) ?: continue
            if (seat != null && spot.headroom < seat.headroom) continue
            h = mix64(h)
            val uneven = if (seat == null) 0.0 else LEVEL_WEIGHT * surfaceSpread(source, spot, seat)
            val score = score(source, spot, reach, boxes) + unitOf(h) - uneven
            if (score > anyScore) {
                anyScore = score
                anyBest = spot
            }
            // The seat test reads the whole footprint, so it runs only for a spot that would win.
            if (score > bestScore && (seat == null || seats(source, spot, outline, seat.house))) {
                bestScore = score
                best = spot
            }
        }
        val fallback = anyBest ?: return null
        return best ?: FragmentSpot(fallback.x, fallback.y, fallback.z, fallback.headroom, fallback.bottomY, seats = false)
    }

    /** [planSeat] on the column tops that the cut at [spot] will read, as [seatHouse] sees them after [finishCut] settles the states. */
    private fun seats(source: ServerLevel, spot: FragmentSpot, outline: FragmentOutline, seat: SeatTemplate): Boolean {
        val house = seat.blocks
        val mask = seat.mask
        val reach = outline.reach
        val y0 = spot.y - outline.maxDepth
        val floor = source.bottomLimit()
        val fw = house.sizeX
        val fd = house.sizeZ
        val ground = IntArray(fw * fd) { NO_GROUND }
        for (z in 0 until fd) for (x in 0 until fw) {
            if (mask != null && !mask[x + z * fw]) continue
            val dx = lowOf(fw) + x
            val dz = lowOf(fd) + z
            if (abs(dx) > reach || abs(dz) > reach || !outline.contains(dx, dz)) {
                if (mask == null) return false
                continue
            }
            val bottom = maxOf(spot.y - outline.depth(dx, dz), floor)
            var top = NO_GROUND
            for (y in spot.y + spot.headroom - outline.topDrop(dx, dz) downTo bottom) {
                val kept = fragmentStateOf(source.getBlockState(cursor.set(spot.x + dx, y, spot.z + dz))) ?: continue
                if (fragmentCellKind(kept) == CELL_SOLID && isGround(dry(kept))) {
                    top = y - y0
                    break
                }
            }
            if (top == NO_GROUND && mask == null) return false
            ground[x + z * fw] = top
        }
        val gridRows = outline.maxDepth + spot.headroom + 1
        val plan = planSeat(
            ground, fw, fd, 0, 0, fw, fd, gridRows - (house.sizeY - seat.groundRow), ring = 0, mask = mask, minCover = seat.minCover,
        ) ?: return false
        return plan.padRow >= seat.groundRow
    }

    private fun dry(state: BlockState): BlockState =
        if (state.hasProperty(BlockStateProperties.WATERLOGGED) && state.getValue(BlockStateProperties.WATERLOGGED)) {
            state.setValue(BlockStateProperties.WATERLOGGED, false)
        } else {
            state
        }

    private fun surfaceAt(source: ServerLevel, x: Int, z: Int, outline: FragmentOutline, topY: Int, firstUse: Boolean): FragmentSpot? {
        val floor = source.bottomLimit()
        var aboveOpen = isOpen(source.getBlockState(cursor.set(x, topY, z)))
        var openRun = if (aboveOpen) 1 else 0
        for (y in topY - 1 downTo floor) {
            val open = isOpen(source.getBlockState(cursor.set(x, y, z)))
            if (aboveOpen && !open && (firstUse || openRun >= MIN_CAVE_HEADROOM)) {
                val headroom = minOf(openRun, MAX_HEADROOM, topY - y)
                if (headroom < 1) return null
                return FragmentSpot(x, y, z, headroom, maxOf(floor, y - outline.maxDepth))
            }
            openRun = if (open) openRun + 1 else 0
            aboveOpen = open
        }
        return null
    }

    /** Height range of the ground at the footprint's corners and middle; a column with no ground near counts as [SPREAD_SCAN]. */
    private fun surfaceSpread(source: ServerLevel, spot: FragmentSpot, seat: SpotNeeds): Int {
        var low = Int.MAX_VALUE
        var high = Int.MIN_VALUE
        for (p in SEAT_PROBES) {
            val x = spot.x + p[0] * seat.halfX
            val z = spot.z + p[1] * seat.halfZ
            var found = spot.y - SPREAD_SCAN
            for (y in spot.y + SPREAD_SCAN downTo spot.y - SPREAD_SCAN) {
                if (!isOpen(source.getBlockState(cursor.set(x, y, z)))) {
                    found = y
                    break
                }
            }
            low = minOf(low, found)
            high = maxOf(high, found)
        }
        return high - low
    }

    private fun score(source: ServerLevel, spot: FragmentSpot, reach: Int, boxes: List<BoundingBox>): Double {
        var score = 0.0
        val cut = BoundingBox(spot.x - reach, spot.bottomY, spot.z - reach, spot.x + reach, spot.y + spot.headroom, spot.z + reach)
        if (boxes.any { it.intersects(cut) }) score += STRUCTURE_BONUS
        if (!source.getBlockState(cursor.set(spot.x, spot.y, spot.z)).fluidState.isEmpty) score += POCKET_BONUS
        val half = reach / 2
        for (d in PROBES) {
            if (!isOpen(source.getBlockState(cursor.set(spot.x + d[0] * half, spot.y, spot.z + d[1] * half)))) score += LAND_BONUS_PER_PROBE
        }
        return score
    }

    private val SEAT_PROBES = arrayOf(intArrayOf(0, 0), intArrayOf(1, 1), intArrayOf(1, -1), intArrayOf(-1, 1), intArrayOf(-1, -1))
    private const val SPREAD_SCAN = 12
    private const val LEVEL_WEIGHT = 0.5

    private val PROBES = arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))

    /** Piece boxes of the structures that reach the slot. Reads only chunks that are already there; never loads one. */
    private fun structureBoxes(source: ServerLevel, slotChunkX: Int, slotChunkZ: Int): List<BoundingBox> {
        val slotBox = BoundingBox(
            slotChunkX * 16, source.minBuildHeight, slotChunkZ * 16,
            (slotChunkX + SLOT_CHUNKS) * 16 - 1, source.maxBuildHeight, (slotChunkZ + SLOT_CHUNKS) * 16 - 1,
        )
        val chunkMap = source.chunkSource.chunkMap as ChunkMapGetChunksAccessor
        val boxes = ArrayList<BoundingBox>()
        val seen = HashSet<StructureStart>()
        for (cx in slotChunkX until slotChunkX + SLOT_CHUNKS) for (cz in slotChunkZ until slotChunkZ + SLOT_CHUNKS) {
            val chunk = source.chunkSource.getChunkNow(cx, cz) ?: continue
            for ((structure, starts) in chunk.allReferences) {
                val it = starts.iterator()
                while (it.hasNext()) {
                    val startChunk = chunkMap.`enderkinesis$getVisibleChunkIfPresent`(it.nextLong()) ?: continue
                    val start = startChunk.lastAvailable?.getStartForStructure(structure) ?: continue
                    if (!start.isValid || !seen.add(start)) continue
                    for (piece in start.pieces) if (piece.boundingBox.intersects(slotBox)) boxes.add(piece.boundingBox)
                }
            }
        }
        return boxes
    }

    /** Copies the cut from the source, drops what must not travel, and lodges the concretions. Null when too little is left. */
    fun startCut(source: ServerLevel, spot: FragmentSpot, outline: FragmentOutline, seed: Long): FragmentCut =
        FragmentCut(spot, outline, seed, source.bottomLimit())

    /** Reads whole dz rows while the cells stay within [budget]; always at least one row. */
    fun readRows(source: ServerLevel, cut: FragmentCut, budget: Int) {
        val rowCells = cut.grid.sizeX * cut.grid.sizeY
        var read = 0
        while (!cut.done && (read == 0 || read + rowCells <= budget)) {
            readRow(source, cut, cut.nextDz++)
            read += rowCells
        }
    }

    private fun readRow(source: ServerLevel, cut: FragmentCut, dz: Int) {
        val spot = cut.spot
        val outline = cut.outline
        val y0 = spot.y - cut.depth
        for (dx in -cut.reach..cut.reach) {
            if (!outline.contains(dx, dz)) continue
            val bottom = maxOf(spot.y - outline.depth(dx, dz), cut.floor)
            val top = spot.y + spot.headroom - outline.topDrop(dx, dz)
            for (y in bottom..top) {
                val kept = fragmentStateOf(source.getBlockState(cursor.set(spot.x + dx, y, spot.z + dz))) ?: continue
                val i = cut.grid.index(dx + cut.reach, y - y0, dz + cut.reach)
                cut.states[i] = kept
                cut.grid.cells[i] = fragmentCellKind(kept)
            }
        }
    }

    /**
     * Null when too few blocks are left, or when [seat] cannot seat its house. [extraLoadKg] is weight that hangs on the
     * fragment. Call when [FragmentCut.done].
     */
    fun finishCut(cut: FragmentCut, extraLoadKg: Double, seat: SeatTemplate? = null): HarvestedFragment? {
        check(cut.done) { "the cut is not read to the end" }
        val grid = cut.grid
        val states = cut.states
        val reach = cut.reach
        val depth = cut.depth
        val seed = cut.seed
        grid.drainOpenFluids()
        grid.keepLargestBody()
        settleStates(grid, states)
        var origin: BlockPos? = null
        if (seat != null) {
            val pad = seatHouse(grid, states, reach, reach, seat, seed)
            if (pad == NO_GROUND) return null
            // The grid cell of template cell (0, 0, 0).
            origin = BlockPos(reach + lowOf(seat.blocks.sizeX), pad - seat.groundRow, reach + lowOf(seat.blocks.sizeZ))
            // The cut round the pad can open a pool or leave a tree top hanging.
            grid.drainOpenFluids()
            grid.keepLargestBody()
            settleStates(grid, states)
        }
        val blocks = grid.filledCount()
        if (blocks < MIN_BLOCKS) return null
        val spots = lodgeConcretions(grid, states, depth, seed, extraLoadKg)
        return HarvestedFragment(grid, states, reach, depth, reach, spots, grid.filledCount(), origin)
    }

    /** Matches the states to the cells after the drain and the body pass. */
    private fun settleStates(grid: FragmentGrid, states: Array<BlockState?>) {
        for (i in states.indices) {
            val state = states[i] ?: continue
            when (grid.cells[i]) {
                CELL_EMPTY -> states[i] = null
                CELL_SOLID -> if (state.hasProperty(BlockStateProperties.WATERLOGGED) && state.getValue(BlockStateProperties.WATERLOGGED)) {
                    states[i] = state.setValue(BlockStateProperties.WATERLOGGED, false)
                }
            }
        }
    }

    /** Enough concretions for the mass and the hanging load, on the outer face of the underside. */
    private fun lodgeConcretions(grid: FragmentGrid, states: Array<BlockState?>, surfaceRow: Int, seed: Long, extraLoadKg: Double): List<ConcretionSpot> =
        grid.pickConcretionSpots(concretionCount(fragmentMass(states) + extraLoadKg, ConcretionLift.capMassPerConcretion()), surfaceRow, seed) { i ->
            isFragmentHost(grid, states, i)
        }

    internal fun fragmentMass(states: Array<BlockState?>): Double {
        // A cut holds few distinct states, and BlockStateInfo.get asks each VS2 mass provider.
        val massByState = Reference2DoubleOpenHashMap<BlockState>().apply { defaultReturnValue(Double.NaN) }
        var mass = 0.0
        for (state in states) {
            if (state == null) continue
            var m = massByState.getDouble(state)
            if (m.isNaN()) {
                m = BlockStateInfo.get(state)?.first ?: DEFAULT_BLOCK_MASS
                massByState.put(state, m)
            }
            mass += m
        }
        return mass
    }
}
