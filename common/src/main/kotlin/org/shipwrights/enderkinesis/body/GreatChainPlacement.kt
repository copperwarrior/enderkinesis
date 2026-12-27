package org.shipwrights.enderkinesis.body

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.Mth
import org.joml.Matrix3d
import org.joml.Matrix3dc
import org.joml.Quaterniond
import org.joml.Vector3d
import org.joml.Vector3dc
import org.joml.primitives.AABBd
import org.valkyrienskies.mod.common.getShipsIntersecting

/** The world part of the place test of a new chain. One time for each link at link time, so it may allocate. */
internal object GreatChainPlacement {

    private val IDENTITY: Matrix3dc = Matrix3d()

    /**
     * True when the link at [centre] turned by [turn] (world) meets no block shape of the world or of any ship.
     * Ship cells are tested at ship scale 1; a scaled ship can give a wrong answer.
     */
    fun clearOfBlocks(level: ServerLevel, centre: Vector3dc, turn: Matrix3dc, shrink: Double): Boolean {
        if (!cellsClear(level, linkBoxes(centre, turn, shrink), centre)) return false
        val r = GREAT_CHAIN_LINK.boundingRadius
        val box = AABBd(centre.x() - r, centre.y() - r, centre.z() - r, centre.x() + r, centre.y() + r, centre.z() + r)
        for (ship in level.getShipsIntersecting(box)) {
            val t = ship.transform
            val local = t.worldToShip.transformPosition(centre, Vector3d())
            val localTurn = Matrix3d().set(Quaterniond(t.shipToWorldRotation).conjugate()).mul(turn)
            if (!cellsClear(level, linkBoxes(local, localTurn, shrink), local)) return false
        }
        return true
    }

    /** An unloaded cell counts as full. */
    private fun cellsClear(level: ServerLevel, link: List<OrientedBox>, centre: Vector3dc): Boolean {
        val r = GREAT_CHAIN_LINK.boundingRadius
        val cursor = BlockPos.MutableBlockPos()
        // The bounding radius is under 1, so this is at most 3 cells on each axis.
        for (x in Mth.floor(centre.x() - r)..Mth.floor(centre.x() + r)) {
            for (z in Mth.floor(centre.z() - r)..Mth.floor(centre.z() + r)) {
                if (!level.hasChunk(x shr 4, z shr 4)) return false
                for (y in Mth.floor(centre.y() - r)..Mth.floor(centre.y() + r)) {
                    cursor.set(x, y, z)
                    val shape = level.getBlockState(cursor).getCollisionShape(level, cursor)
                    if (shape.isEmpty) continue
                    val cells = shape.toAabbs().map { aabb ->
                        OrientedBox(
                            Vector3d(x + (aabb.minX + aabb.maxX) * 0.5, y + (aabb.minY + aabb.maxY) * 0.5, z + (aabb.minZ + aabb.maxZ) * 0.5),
                            IDENTITY, Vector3d(aabb.xsize * 0.5, aabb.ysize * 0.5, aabb.zsize * 0.5),
                        )
                    }
                    if (boxesMeet(link, cells)) return false
                }
            }
        }
        return true
    }
}
