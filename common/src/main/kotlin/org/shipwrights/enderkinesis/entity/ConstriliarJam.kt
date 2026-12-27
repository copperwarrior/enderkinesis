package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Vector3dc

/** True when the world [point] is inside [shape], the shape of the block at [cell]. A slab, stair or trapdoor fills only
 *  a part of its cell: a low ride over one is in the cell, but not in the block. */
internal fun inBlockShape(shape: VoxelShape, cell: BlockPos, point: Vec3): Boolean {
    if (shape.isEmpty) return false
    val x = point.x - cell.x
    val y = point.y - cell.y
    val z = point.z - cell.z
    return shape.toAabbs().any { it.contains(x, y, z) }
}

/** The cell nearest to [plate] that a body stuck in the block at [cell] can drive out to, or null. It never goes out to
 *  a cell under its [feet] (the middle of the standing feet, null when none stands): its floor is between. */
internal fun jamExit(
    cell: BlockPos,
    plate: Vec3,
    up: Vector3dc,
    feet: Vector3dc?,
    isOpen: (BlockPos) -> Boolean,
): BlockPos? {
    var best: BlockPos? = null
    var bestSq = Double.MAX_VALUE
    for (d in Direction.entries) {
        val n = cell.relative(d)
        if (!isOpen(n)) continue
        val centre = Vec3.atCenterOf(n)
        val under = d.stepX * up.x() + d.stepY * up.y() + d.stepZ * up.z() < -UNDER_DOT
        if (under && feet != null && heightOver(centre, feet, up) < 0.0) continue
        val dSq = centre.distanceToSqr(plate)
        if (dSq < bestSq) {
            bestSq = dSq
            best = n
        }
    }
    return best
}

private fun heightOver(point: Vec3, base: Vector3dc, up: Vector3dc): Double =
    (point.x - base.x()) * up.x() + (point.y - base.y()) * up.y() + (point.z - base.z()) * up.z()

/** A way out this far against the body's up leads underneath it. */
private const val UNDER_DOT = 0.5
