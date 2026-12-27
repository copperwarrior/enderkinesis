package org.shipwrights.enderkinesis.util

import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import org.joml.Matrix4d
import org.joml.Quaterniond
import org.joml.Vector3d
import org.joml.Vector3dc

/** The shipyard cells of a [ShipBlockMove], at their positions before it. */
internal fun interface MovedCells {
    fun contains(x: Int, y: Int, z: Int): Boolean
}

/** Blocks that VS2 moved from one ship to another in a split, fracture or weld, or inside one ship ([isShift]). */
class ShipBlockMove internal constructor(
    val fromShipId: Long,
    val toShipId: Long,
    /** True when the source ship stopped existing (weld). */
    val fromShipDeleted: Boolean,
    private val transform: Matrix4d,
    private val moved: MovedCells,
) {
    internal constructor(fromShipId: Long, toShipId: Long, fromShipDeleted: Boolean, transform: Matrix4d, moved: LongOpenHashSet) :
        this(fromShipId, toShipId, fromShipDeleted, transform, MovedCells { x, y, z -> moved.contains(BlockPos.asLong(x, y, z)) })

    /**
     * True when the ship kept its blocks and VS2 only shifted them in y, at a dimension change ([shift]). VS2 shifts its
     * own saved joints too, and the ship is not loaded yet: do not remove a joint for such a move.
     */
    val isShift: Boolean get() = fromShipId == toShipId

    fun contains(pos: BlockPos): Boolean = moved.contains(pos.x, pos.y, pos.z)

    fun contains(x: Int, y: Int, z: Int): Boolean = moved.contains(x, y, z)

    fun mapBlock(pos: BlockPos): BlockPos {
        val c = transform.transformPosition(Vector3d(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5))
        return BlockPos.containing(c.x, c.y, c.z)
    }

    /** Maps [point] from the old shipyard frame to the new one, in place. */
    fun mapPoint(point: Vector3d): Vector3d = transform.transformPosition(point)

    /** Turns [rotation] from the old shipyard frame to the new one, in place. A weld can turn the blocks. */
    fun mapRotation(rotation: Quaterniond): Quaterniond = rotation.premul(transform.getNormalizedRotation(Quaterniond()))

    /** True if a moved cell touches [point]. A raycast point sits on a cell boundary, so each
     *  cell within [EDGE] of it counts. */
    fun touches(point: Vector3dc): Boolean {
        for (dx in 0..1) for (dy in 0..1) for (dz in 0..1) {
            val touched = moved.contains(
                Math.floor(point.x() + if (dx == 0) -EDGE else EDGE).toInt(),
                Math.floor(point.y() + if (dy == 0) -EDGE else EDGE).toInt(),
                Math.floor(point.z() + if (dz == 0) -EDGE else EDGE).toInt(),
            )
            if (touched) return true
        }
        return false
    }

    /** Maps [point] on ship [shipId] in place if it moved. A weld moves the whole source ship. */
    fun followPoint(shipId: Long, point: Vector3d): Boolean {
        if (shipId != fromShipId || !(fromShipDeleted || touches(point))) return false
        mapPoint(point)
        return true
    }

    companion object {
        private const val EDGE = 1e-3

        /** The blocks of ship [shipId], which are all of [cells], shifted by [dy]. */
        internal fun shift(shipId: Long, dy: Int, cells: MovedCells): ShipBlockMove =
            ShipBlockMove(shipId, shipId, false, Matrix4d().translation(0.0, dy.toDouble(), 0.0), cells)
    }
}

/** A block entity, entity or manager that keeps ship IDs or shipyard positions. [ShipMoves]
 *  calls it at the end of a tick in which VS2 moved blocks between ships, and at once for a [ShipBlockMove.isShift]. */
interface ShipMoveListener {
    fun onShipBlocksMoved(level: ServerLevel, move: ShipBlockMove)
}

/** A manager that keeps world positions. [ShipMoves] calls it at once when VS2 assembles world blocks into a ship. */
interface WorldAssemblyListener {
    fun onWorldBlocksAssembled(level: ServerLevel, move: ShipBlockMove)
}
