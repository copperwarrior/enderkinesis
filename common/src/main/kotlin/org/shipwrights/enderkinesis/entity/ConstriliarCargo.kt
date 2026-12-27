package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.AABB
import org.joml.Vector3d
import org.shipwrights.enderkinesis.block.ConstriliarPlatformBlock
import org.shipwrights.enderkinesis.physics.ConstriliarShipController
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.util.settings

object ConstriliarCargo {

    private const val RELEASE_SCAN_BUDGET = 100_000

    /** Blocks round a cell's world centre: a unit cell at any tilt fits in, so no brain that overlaps it is missed. */
    private const val BRAIN_SEARCH = 1.0

    /** The walker whose brain is by ship cell [pos] of its own body, or null. Both sides; null for a world cell. */
    @JvmStatic
    fun ownBrainAt(level: Level, pos: BlockPos): ConstriliarEntity? {
        val ship = level.getShipManagingPos(pos) ?: return null
        val c = ship.shipToWorld.transformPosition(Vector3d(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5))
        val reach = BRAIN_SEARCH * maxOf(1.0, ship.transform.shipToWorldScaling.x())
        val box = AABB(c.x - reach, c.y - reach, c.z - reach, c.x + reach, c.y + reach, c.z + reach)
        return level.getEntitiesOfClass(ConstriliarEntity::class.java, box) { it.ownShipIdForCollision() == ship.id }.firstOrNull()
    }

    /** [action] gets a reused cursor: call `immutable()` on any position it keeps. */
    internal inline fun forEachShipBlock(
        level: BlockGetter,
        ship: Ship,
        cellBudget: Int,
        action: (BlockPos, BlockState) -> Unit,
    ) {
        val aabb = ship.shipAABB ?: return
        var budget = cellBudget
        val cursor = BlockPos.MutableBlockPos()
        // vs-core ShipData sets the voxel box max one past the last block.
        for (y in aabb.minY() until aabb.maxY()) {
            for (x in aabb.minX() until aabb.maxX()) {
                for (z in aabb.minZ() until aabb.maxZ()) {
                    if (budget-- <= 0) return
                    cursor.set(x, y, z)
                    val state = level.getBlockState(cursor)
                    if (!state.isAir) action(cursor, state)
                }
            }
        }
    }

    /** What a walker's body holds besides the plate at its own platform position. */
    internal enum class BodyRest { EMPTY, CARGO, OTHER_WALKER }

    internal fun bodyRest(level: BlockGetter, ship: Ship, platformPos: BlockPos): BodyRest {
        var cargo = false
        forEachShipBlock(level, ship, RELEASE_SCAN_BUDGET) { pos, state ->
            if (pos == platformPos) return@forEachShipBlock
            if (state.block is ConstriliarPlatformBlock) return BodyRest.OTHER_WALKER
            cargo = true
        }
        return if (cargo) BodyRest.CARGO else BodyRest.EMPTY
    }

    /**
     * The walker lets go of [ship]: its plate at [platformPos] and its controller go, and the ship stays a plain VS2
     * ship with its blocks, position and velocity. A ship with nothing left is deleted, as a dynamic mass-0 body
     * crashes the physics thread ("invMass is not finite"). A body that carries another walker's plate stays that
     * walker's body. One server-thread call, so no tick sees a half state.
     */
    fun releaseBody(level: ServerLevel, ship: ServerShip, platformPos: BlockPos) {
        check(level.server.isSameThread) { "releaseBody must run on the server thread" }
        when (bodyRest(level, ship, platformPos)) {
            BodyRest.EMPTY -> deleteBody(level, ship)
            BodyRest.OTHER_WALKER -> removePlate(level, platformPos)
            BodyRest.CARGO -> {
                val body = loaded(level, ship)
                // Releasing first: the physics thread may still run it this frame, and the plate's onRemove must not
                // take the plate for an orphan and release this ship again.
                body?.getAttachment(ConstriliarShipController::class.java)?.let {
                    it.releasing = true
                    it.active = false
                }
                removePlate(level, platformPos)
                body?.let {
                    it.removeAttachment(ConstriliarShipController::class.java)
                    // The walker turned portal travel off for its ghost brain; a plain ship travels as VS2 sets it.
                    it.settings.changeDimensionOnTouchPortals = true
                }
            }
        }
    }

    /**
     * Deletes [ship] with every block on it. The controller marks the body as releasing first, so a plate of another
     * walker on it reads the delete as the loss of a shared body.
     */
    fun deleteBody(level: ServerLevel, ship: ServerShip) {
        loaded(level, ship)?.getAttachment(ConstriliarShipController::class.java)?.let {
            it.releasing = true
            it.active = false
        }
        ShipAssembler.deleteShip(level, ship, false, false)
    }

    // allShips holds the saved ship data; attachments live on the loaded ship object.
    private fun loaded(level: ServerLevel, ship: ServerShip): LoadedServerShip? =
        ship as? LoadedServerShip ?: level.shipObjectWorld.loadedShips.getById(ship.id)

    // The plate's onRemove skips a walker that is releasing; an orphan plate is already air here.
    private fun removePlate(level: ServerLevel, platformPos: BlockPos) {
        if (level.getBlockState(platformPos).block is ConstriliarPlatformBlock) {
            level.setBlock(platformPos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL)
        }
    }
}
