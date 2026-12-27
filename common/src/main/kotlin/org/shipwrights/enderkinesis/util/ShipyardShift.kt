package org.shipwrights.enderkinesis.util

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.chunk.LevelChunk
import org.joml.Vector3d
import org.joml.Vector3dc
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.internal.VsiTerrainTransferException
import org.valkyrienskies.mod.common.assembly.ShipModelOffset
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.getLevelFromDimensionId
import org.valkyrienskies.mod.common.util.ShipChunkTransfer

/** The y of VS2's saved [ShipModelOffset]. VS2 lowers it by each y shift of the ship's shipyard blocks. */
@OptIn(GameTickOnly::class, VsBeta::class)
val ServerShip.modelY: Int get() = ShipModelOffset.of(this)?.y ?: 0

/** How far VS2 shifted the shipyard blocks in y since [modelY] had the value [before]. Only a dimension change shifts them. */
fun ServerShip.shipyardShiftSince(before: Int): Int = before - modelY

/** True when VS2 can move [ship]'s blocks into this level, with a y shift if necessary. It asks the VS2 rule itself. */
@OptIn(GameTickOnly::class, VsBeta::class)
fun ServerLevel.hasHeightFor(ship: ServerShip): Boolean {
    if (ship.chunkClaimDimension == dimensionId) return true
    val source = server.getLevelFromDimensionId(ship.chunkClaimDimension) ?: return false
    val chunks = ArrayList<LevelChunk>()
    ship.activeChunksSet.forEach { x, z -> chunks.add(source.getChunk(x, z)) }
    return try {
        ShipChunkTransfer.offsetY(chunks, this)
        true
    } catch (e: VsiTerrainTransferException) {
        false
    }
}

/** The y shifts of one dimension jump, one [ShipBlockMove.shift] for each shifted ship. Map a stored position only once. */
class ShipyardShifts(val moves: List<ShipBlockMove>) {
    /** Where the block that was at [pos] is now. */
    fun mapBlock(pos: BlockPos): BlockPos = moves.firstOrNull { it.contains(pos) }?.mapBlock(pos) ?: pos

    /** [point] of ship [shipId]'s shipyard after the jump, as a new vector. */
    fun mapPoint(shipId: Long?, point: Vector3dc): Vector3d {
        val out = Vector3d(point)
        moves.firstOrNull { it.fromShipId == shipId }?.mapPoint(out)
        return out
    }

    companion object {
        val NONE = ShipyardShifts(emptyList())
    }
}
