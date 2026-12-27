package org.shipwrights.enderkinesis.broomstick

import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState

/** The result of a check of the build over a broomstick circle. */
sealed interface BroomstickBuild {
    /** Lang key of the hotbar message for a failed build. */
    enum class Fault(val key: String) {
        NOTHING("message.enderkinesis.broomstick.nothing"),
        MISSING_LAMP("message.enderkinesis.broomstick.missing_lamp"),
        MISSING_TAIL("message.enderkinesis.broomstick.missing_tail"),
        TOO_SHORT("message.enderkinesis.broomstick.too_short"),
        TOO_BIG("message.enderkinesis.broomstick.too_big"),
    }

    class Failed(val fault: Fault) : BroomstickBuild

    /**
     * [blocks] are the positions to assemble. The broomstick lies along x when [alongX], else along z. [lampAtMin]
     * tells which end holds the lamp. [length] is the length of the block shapes along the broomstick, in blocks.
     */
    class Ready(val blocks: Set<BlockPos>, val alongX: Boolean, val lampAtMin: Boolean, val length: Double) : BroomstickBuild
}

/** Finds the blocks in the region over [center], with all blocks joined to them, and checks the rules of [ritual]. */
fun ServerLevel.checkBroomstickBuild(center: BlockPos, ritual: BroomstickRitual): BroomstickBuild {
    val region = ritual.region
    val reach = region.reach
    val box = SearchBox(
        center.x - reach, center.y + region.upCells.first, center.z - reach,
        center.x + reach, center.y + region.upCells.last + SEARCH_ABOVE, center.z + reach,
    )
    val found = LongOpenHashSet()
    val queue = LongArrayFIFOQueue()
    val cursor = BlockPos.MutableBlockPos()
    for (dx in -reach..reach) for (dz in -reach..reach) {
        if (!region.holds(dx, dz)) continue
        for (up in region.upCells) seed(cursor.set(center.x + dx, center.y + up, center.z + dz), found, queue)
    }
    if (found.isEmpty()) return BroomstickBuild.Failed(BroomstickBuild.Fault.NOTHING)
    if (!fill(box, found, queue, cursor)) return BroomstickBuild.Failed(BroomstickBuild.Fault.TOO_BIG)
    if (!inDisc(found, center, region)) return BroomstickBuild.Failed(BroomstickBuild.Fault.TOO_BIG)
    return judge(found, ritual)
}

private fun inDisc(found: LongOpenHashSet, center: BlockPos, region: BroomstickRegion): Boolean {
    val iterator = found.iterator()
    while (iterator.hasNext()) {
        val key = iterator.nextLong()
        if (!region.holds(BlockPos.getX(key) - center.x, BlockPos.getZ(key) - center.z)) return false
    }
    return true
}

/** Rows the search looks at over the region, so a build that rises out of it is seen as too big. */
private const val SEARCH_ABOVE = 1
private const val EPSILON = 1.0e-4
private val FILL_DIRECTIONS: Array<Direction> = Direction.values()

private class SearchBox(val minX: Int, val minY: Int, val minZ: Int, val maxX: Int, val maxY: Int, val maxZ: Int) {
    val volume: Int get() = (maxX - minX + 1) * (maxY - minY + 1) * (maxZ - minZ + 1)

    fun contains(pos: BlockPos): Boolean =
        pos.x in minX..maxX && pos.y in minY..maxY && pos.z in minZ..maxZ
}

private fun BlockState.isBuildBlock(): Boolean = !isAir && !canBeReplaced()

private fun ServerLevel.seed(pos: BlockPos, found: LongOpenHashSet, queue: LongArrayFIFOQueue) {
    val key = pos.asLong()
    if (key in found || !loadedBlockState(pos).isBuildBlock()) return
    found.add(key)
    queue.enqueue(key)
}

/** Adds every block joined to [found]. False when the build goes out of [box] at a side or the top. */
private fun ServerLevel.fill(box: SearchBox, found: LongOpenHashSet, queue: LongArrayFIFOQueue, cursor: BlockPos.MutableBlockPos): Boolean {
    // Each block enters the queue once, so the box volume bounds the loop.
    var steps = 0
    while (!queue.isEmpty && steps++ <= box.volume) {
        val at = queue.dequeueLong()
        for (direction in FILL_DIRECTIONS) {
            cursor.set(at).move(direction)
            val key = cursor.asLong()
            // The build may rest on blocks under the search box; those stay behind.
            if (cursor.y < box.minY || key in found || !loadedBlockState(cursor).isBuildBlock()) continue
            if (!box.contains(cursor)) return false
            found.add(key)
            queue.enqueue(key)
        }
    }
    return true
}

private fun ServerLevel.judge(found: LongOpenHashSet, ritual: BroomstickRitual): BroomstickBuild {
    val blocks = HashSet<BlockPos>(found.size)
    var minX = Double.MAX_VALUE; var minY = Double.MAX_VALUE; var minZ = Double.MAX_VALUE
    var maxX = -Double.MAX_VALUE; var maxY = -Double.MAX_VALUE; var maxZ = -Double.MAX_VALUE
    val iterator = found.iterator()
    while (iterator.hasNext()) {
        val pos = BlockPos.of(iterator.nextLong())
        blocks.add(pos)
        val shape = loadedBlockState(pos).getShape(this, pos)
        // A block with no outline, such as a light block, still takes its cell.
        val bounds = if (shape.isEmpty) null else shape.bounds()
        minX = minOf(minX, pos.x + (bounds?.minX ?: 0.0)); maxX = maxOf(maxX, pos.x + (bounds?.maxX ?: 1.0))
        minY = minOf(minY, pos.y + (bounds?.minY ?: 0.0)); maxY = maxOf(maxY, pos.y + (bounds?.maxY ?: 1.0))
        minZ = minOf(minZ, pos.z + (bounds?.minZ ?: 0.0)); maxZ = maxOf(maxZ, pos.z + (bounds?.maxZ ?: 1.0))
    }
    val alongX = maxX - minX >= maxZ - minZ
    val length = if (alongX) maxX - minX else maxZ - minZ
    val across = if (alongX) maxZ - minZ else maxX - minX
    val region = ritual.region
    if (length > region.maxLength + EPSILON || across > region.maxWidth + EPSILON || maxY - minY > region.maxWidth + EPSILON) {
        return BroomstickBuild.Failed(BroomstickBuild.Fault.TOO_BIG)
    }
    val layers = layersOf(blocks, alongX)
    val ends = BroomstickEnds()
    for (pos in blocks) {
        val layer = if (alongX) pos.x else pos.z
        if (layer == layers.first || layer == layers.last) ends.add(layer == layers.first, loadedBlockState(pos), ritual.lamp, ritual.tail)
    }
    ends.fault(layers, ritual.minLength)?.let { return BroomstickBuild.Failed(it) }
    return BroomstickBuild.Ready(blocks, alongX, ends.fly(lampAtMin = true), length)
}
