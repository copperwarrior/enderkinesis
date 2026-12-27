package org.shipwrights.enderkinesis.broomstick

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.ClipContext
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.joml.primitives.AABBd
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld

/** Finds free room for a broomstick and its riders where the pilot arrived. Server thread only. */
@OptIn(GameTickOnly::class, VsBeta::class)
internal object BroomstickPlace {

    /** How far from the pilot's arrival the broomstick may go to be clear of blocks. */
    private const val REACH = 6
    /** Faces that only touch are not in each other's way. */
    private const val TOUCH = 1.0e-3
    /** A box this large in the shipyard of a very small ship costs too much to read; it counts as blocked. */
    private const val MAX_SHIPYARD_CELLS = 4096.0

    private val SHIFTS: List<Vec3> by lazy { shifts(REACH) }

    /** Every shift up to [reach] blocks, nearest first and up before down: whole blocks sideways, half blocks in height. */
    fun shifts(reach: Int): List<Vec3> {
        val out = ArrayList<Vec3>()
        for (x in -reach..reach) for (y in -2 * reach..2 * reach) for (z in -reach..reach) {
            val shift = Vec3(x.toDouble(), y / 2.0, z.toDouble())
            if (shift.lengthSqr() <= reach * reach) out.add(shift)
        }
        out.sortWith(compareBy({ it.lengthSqr() }, { -it.y }))
        return out
    }

    /** The smallest shift that puts all [boxes] in free room that the [pilot] can see from where it is, or null. */
    fun find(level: ServerLevel, pilot: Entity, boxes: List<AABB>): Vec3? = SHIFTS.firstOrNull { shift ->
        boxes.all { isClear(level, it.move(shift).deflate(TOUCH)) } && canReach(level, pilot, shift)
    }

    // Else the pilot could go through the wall of a closed room.
    private fun canReach(level: ServerLevel, pilot: Entity, shift: Vec3): Boolean {
        if (shift == Vec3.ZERO) return true
        val eye = pilot.eyePosition
        val clip = ClipContext(eye, eye.add(shift), ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, pilot)
        return level.clip(clip).type == HitResult.Type.MISS
    }

    private fun isClear(level: ServerLevel, box: AABB): Boolean {
        if (!level.worldBorder.isWithinBounds(box)) return false
        // The collision query below takes a chunk that is not loaded as empty.
        for (x in (Math.floor(box.minX).toInt() shr 4)..(Math.floor(box.maxX).toInt() shr 4)) {
            for (z in (Math.floor(box.minZ).toInt() shr 4)..(Math.floor(box.maxZ).toInt() shr 4)) level.getChunk(x, z)
        }
        return !hitsBlocks(level, box) && !hitsShips(level, box)
    }

    private fun hitsBlocks(level: ServerLevel, box: AABB): Boolean = level.getBlockCollisions(null, box).any { !it.isEmpty }

    private fun hitsShips(level: ServerLevel, box: AABB): Boolean {
        val scan = AABBd(box.minX, box.minY, box.minZ, box.maxX, box.maxY, box.maxZ)
        return level.shipObjectWorld.allShips.getIntersecting(scan, level.dimensionId).any { ship ->
            val yard = AABBd(scan).transform(ship.transform.worldToShip)
            val local = AABB(yard.minX, yard.minY, yard.minZ, yard.maxX, yard.maxY, yard.maxZ)
            local.xsize * local.ysize * local.zsize > MAX_SHIPYARD_CELLS || hitsBlocks(level, local)
        }
    }
}
