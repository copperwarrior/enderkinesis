package org.shipwrights.enderkinesis.broomstick

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.BedBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.events.BlockCrackEvent
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.ValkyrienSkiesMod
import org.valkyrienskies.mod.common.getLoadedShipManagingPos
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.isBlockInShipyard
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Keeps each broomstick inside its [BroomstickLimits], so that no one makes a flying machine of it, and in one piece:
 * its blocks never go to a different ship. Game thread only.
 */
// Game thread only: broomstickAt lets every other server thread pass before it reads VS2.
@OptIn(GameTickOnly::class, VsBeta::class)
object BroomstickGuard {

    /**
     * The broomstick ship that holds [pos], or null. Null off the server thread: worldgen and async mods call setBlock
     * there, and VS2 ship data is game-thread only. Cheap and with no allocation for a position out of every shipyard.
     */
    @JvmStatic
    fun broomstickAt(level: Level, pos: BlockPos): LoadedServerShip? {
        if (level !is ServerLevel || !level.server.isSameThread || !level.isBlockInShipyard(pos)) return null
        val ship = level.getLoadedShipManagingPos(pos) as? LoadedServerShip ?: return null
        return ship.takeIf { it.isBroomstick() }
    }

    /** True when a block at [pos] would make a broomstick too big. The client's answer is a prediction. */
    @JvmStatic
    fun refuses(level: Level, pos: BlockPos): Boolean {
        if (level.isClientSide) return refusesOnClient(level, pos)
        val mark = broomstickAt(level, pos)?.broomstickMark() ?: return false
        return grownBox(level, mark, pos) == null
    }

    /** Level.setBlock on the server: true refuses the change of the block at [pos] to [next]. */
    @JvmStatic
    fun refusesSet(level: Level, pos: BlockPos, next: BlockState): Boolean {
        if (next.isAir) return false
        val mark = broomstickAt(level, pos)?.broomstickMark() ?: return false
        mark.setBox(grownBox(level, mark, pos) ?: return true)
        return false
    }

    /** A block of a chunk changed at [pos], by any cause: a broomstick there may have lost or got back a lamp or tail. */
    @JvmStatic
    fun onBlockChanged(level: Level, pos: BlockPos) {
        broomstickAt(level, pos)?.getAttachment(BroomstickShip::class.java)?.checkEndsAgain()
    }

    /** True when [state], placed at [pos], or the other half of its bed, door or plant is out of bounds. */
    @JvmStatic
    fun refusesPlacement(level: Level, pos: BlockPos, state: BlockState): Boolean {
        if (!level.isBlockInShipyard(pos)) return false
        return refuses(level, pos) || otherHalf(pos, state)?.let { refuses(level, it) } == true
    }

    private fun otherHalf(pos: BlockPos, state: BlockState): BlockPos? = when {
        state.block is BedBlock -> pos.relative(BedBlock.getConnectedDirection(state))
        state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF) ->
            if (state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER) pos.above() else pos.below()
        else -> null
    }

    /** PistonStructureResolver.resolve: true refuses a move whose piston [head] or pushed blocks go out of bounds. */
    @JvmStatic
    fun refusesPush(level: Level, head: BlockPos?, toPush: List<BlockPos>, direction: Direction): Boolean {
        // The resolver also runs on the client, which waits for the server's block event.
        if (level.isClientSide) return false
        if (head != null && refuses(level, head)) return true
        return toPush.any { refuses(level, it.relative(direction)) }
    }

    /** The box around the blocks of the broomstick of [mark], tight unless a chunk of it is not loaded. */
    internal fun tightBox(level: Level, mark: BroomstickShip): BroomstickBox {
        val box = mark.box()
        return level.blocksIn(box)?.also(mark::setBox) ?: box
    }

    private fun grownBox(level: Level, mark: BroomstickShip, pos: BlockPos): BroomstickBox? {
        val known = mark.box()
        if (known.contains(pos.x, pos.y, pos.z)) return known
        // Removed blocks leave the saved box too big, so only a block out of it needs the scan.
        return mark.limits().grown(tightBox(level, mark), pos.x, pos.y, pos.z)
    }

    private fun refusesOnClient(level: Level, pos: BlockPos): Boolean {
        val ship = level.getShipManagingPos(pos) ?: return false
        val limits = BroomstickClientIds.limits(ship.id) ?: return false
        // VS2 leaves blocks such as torches out of this box, and its max is one past the last cell.
        val solid = ship.shipAABB ?: return false
        val some = BroomstickBox(solid.minX(), solid.minY(), solid.minZ(), solid.maxX() - 1, solid.maxY() - 1, solid.maxZ() - 1)
        val blocks = level.blocksIn(limits.reach(some)) ?: return false
        return limits.grown(blocks, pos.x, pos.y, pos.z) == null
    }

    /** The box around the blocks in [area], or null when it has none or a chunk is not loaded. The limits bound [area]. */
    private fun Level.blocksIn(area: BroomstickBox): BroomstickBox? {
        val cursor = BlockPos.MutableBlockPos()
        var box: BroomstickBox? = null
        for (x in area.minX..area.maxX) for (z in area.minZ..area.maxZ) for (y in area.minY..area.maxY) {
            if (isOutsideBuildHeight(y)) continue
            if (!isLoaded(cursor.set(x, y, z))) return null
            if (getBlockState(cursor).isAir) continue
            box = box?.including(x, y, z) ?: BroomstickBox(x, y, z, x, y, z)
        }
        return box
    }

    /** True when any of [blocks] is a broomstick block. */
    @JvmStatic
    fun holdsAny(level: ServerLevel, blocks: Collection<BlockPos>): Boolean = blocks.any { broomstickAt(level, it) != null }

    /** [blockSets] without the sets that hold a broomstick block. */
    @JvmStatic
    fun withoutBroomsticks(level: ServerLevel, blockSets: List<Set<BlockPos>>): List<Set<BlockPos>> =
        if (blockSets.none { holdsAny(level, it) }) blockSets else blockSets.filterNot { holdsAny(level, it) }

    /** True when the ship with [shipId] is a loaded broomstick. */
    @JvmStatic
    fun isBroomstickShip(shipId: Long): Boolean {
        val server = ValkyrienSkiesMod.currentServer ?: return false
        return server.isSameThread && server.shipObjectWorld.loadedShips.getById(shipId)?.isBroomstick() == true
    }

    /** [event] without the cracks in broomsticks. */
    @JvmStatic
    fun withoutBroomstickCracks(event: BlockCrackEvent): BlockCrackEvent {
        if (event.cells.none { isBroomstickShip(it.owner) }) return event
        return event.copy(cells = event.cells.filterNot { isBroomstickShip(it.owner) })
    }
}
