@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.RandomSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.pathfinder.BlockPathTypes
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator
import net.minecraft.world.phys.HitResult
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.util.blockLoaded
import org.shipwrights.enderkinesis.util.colliderClip
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.getLoadedShipManagingPos

/** The ship this entity stands on, or null on world ground. A clip's blockPos is in the shipyard when it hits a ship. */
internal fun Entity.deckShipUnder(): Ship? {
    val level = level() as? ServerLevel ?: return null
    val from = position().add(0.0, DECK_PROBE_UP, 0.0)
    val hit = level.clip(colliderClip(from, position().add(0.0, -DECK_PROBE_DOWN, 0.0), this))
    if (hit.type != HitResult.Type.BLOCK) return null
    return level.getLoadedShipManagingPos(hit.blockPos)
}

/**
 * Feet height on the top surface of column ([x], [z]): the first collider met from [top] down to [bottom], when
 * [headroom] free cells stand on it and the spot is safe ([safeFeet]). [Int.MIN_VALUE] when there is none. Works in
 * either frame; ship cells use shipyard coordinates.
 */
@Suppress("LongParameterList") // A column, its scan range, the headroom and scratch.
internal fun ServerLevel.topFeetY(
    x: Int, z: Int, top: Int, bottom: Int, cursor: BlockPos.MutableBlockPos, headroom: Int = 2,
): Int {
    for (y in top downTo bottom) {
        cursor.set(x, y, z)
        if (!blockLoaded(cursor)) return Int.MIN_VALUE
        if (getBlockState(cursor).getCollisionShape(this, cursor).isEmpty) continue
        return if (clearAbove(x, y + 1, z, headroom, cursor) && safeFeet(x, y + 1, z, cursor)) y + 1 else Int.MIN_VALUE
    }
    return Int.MIN_VALUE
}

/** Whether the [cells] cells of column ([x], [z]) from height [feet] up have no collider and no fluid. */
internal fun ServerLevel.clearAbove(x: Int, feet: Int, z: Int, cells: Int, cursor: BlockPos.MutableBlockPos): Boolean {
    for (h in 0 until cells) if (!free(cursor.set(x, feet + h, z)) || !getFluidState(cursor).isEmpty) return false
    return true
}

/**
 * Whether a mob may stand with its feet in cell ([x], [y], [z]): vanilla's walk rating is WALKABLE (or beside water),
 * so the floor is neither lava, fire, magma nor another hurting block, and no burning or hurting block is next to it.
 */
internal fun ServerLevel.safeFeet(x: Int, y: Int, z: Int, cursor: BlockPos.MutableBlockPos): Boolean {
    val type = WalkNodeEvaluator.getBlockPathTypeStatic(this, cursor.set(x, y, z))
    return type == BlockPathTypes.WALKABLE || type == BlockPathTypes.WATER_BORDER
}

/** Whether feet cell [feet] still has a collider under it, two free cells without fluid, and is safe to stand on. */
internal fun ServerLevel.standable(feet: BlockPos, cursor: BlockPos.MutableBlockPos): Boolean {
    if (!blockLoaded(feet)) return false
    cursor.set(feet.x, feet.y - 1, feet.z)
    if (getBlockState(cursor).getCollisionShape(this, cursor).isEmpty) return false
    return clearAbove(feet.x, feet.y, feet.z, 2, cursor) && safeFeet(feet.x, feet.y, feet.z, cursor)
}

private fun ServerLevel.free(pos: BlockPos): Boolean = getBlockState(pos).getCollisionShape(this, pos).isEmpty

/**
 * Sets [out] to the standable cell nearest ([cx], [cy], [cz]) within [radius] columns, scanning each column's top
 * surface from [top] down to [bottom].
 */
@Suppress("LongParameterList") // A point, the search box, scratch and the result.
internal fun ServerLevel.nearestStandable(
    cx: Double, cy: Double, cz: Double, radius: Int, top: Int, bottom: Int,
    cursor: BlockPos.MutableBlockPos, out: BlockPos.MutableBlockPos,
): Boolean {
    val bx = Math.floor(cx).toInt()
    val bz = Math.floor(cz).toInt()
    var best = Double.MAX_VALUE
    for (dx in -radius..radius) for (dz in -radius..radius) {
        val feet = topFeetY(bx + dx, bz + dz, top, bottom, cursor)
        if (feet == Int.MIN_VALUE) continue
        val ex = bx + dx + HALF - cx
        val ey = feet - cy
        val ez = bz + dz + HALF - cz
        val d = ex * ex + ey * ey + ez * ez
        if (d < best) {
            best = d
            out.set(bx + dx, feet, bz + dz)
        }
    }
    return best < Double.MAX_VALUE
}

/**
 * Sets [out] to a random standable cell within [radius] columns of ([cx], [cy], [cz]), its top within [rise] up or down,
 * and outside the columns within [keepOut] of the centre (none when negative).
 */
@Suppress("LongParameterList") // A point, the search box, the dice, scratch and the result.
internal fun ServerLevel.randomStandable(
    cx: Double, cy: Double, cz: Double, radius: Int, rise: Int, random: RandomSource, tries: Int,
    cursor: BlockPos.MutableBlockPos, out: BlockPos.MutableBlockPos, keepOut: Int = -1,
): Boolean {
    val by = Math.floor(cy).toInt()
    repeat(tries) {
        val dx = random.nextInt(radius * 2 + 1) - radius
        val dz = random.nextInt(radius * 2 + 1) - radius
        if (Math.abs(dx) <= keepOut && Math.abs(dz) <= keepOut) return@repeat
        val x = Math.floor(cx).toInt() + dx
        val z = Math.floor(cz).toInt() + dz
        val feet = topFeetY(x, z, by + rise, by - rise, cursor)
        if (feet != Int.MIN_VALUE) {
            out.set(x, feet, z)
            return true
        }
    }
    return false
}

private const val HALF = 0.5
private const val DECK_PROBE_UP = 0.5
private const val DECK_PROBE_DOWN = 1.5

/**
 * The ship a free tamed drake patrols: the one its owner stands on (VS carries the owner with it), or null when the owner
 * is off ships or the drake has a task (sitting, command mode, breathing). Looked up once a tick.
 */
internal fun VoidDrakeEntity.patrolShip(): Ship? {
    if (!isTame || isOrderedToSit || commanderId != null || isAiming) return null
    val now = level().gameTime
    if (patrolShipTick != now) {
        patrolShipTick = now
        patrolShipCache = owner?.deckShipUnder()
    }
    return patrolShipCache
}

/** Whether the drake is inside the patrol space of [ship]: its world box grown by [PATROL_MARGIN] plus slack to return. */
internal fun VoidDrakeEntity.nearPatrolShip(ship: Ship): Boolean {
    val box = ship.worldAABB
    val m = PATROL_MARGIN + PATROL_SLACK
    return x >= box.minX() - m && x <= box.maxX() + m && y >= box.minY() - m && y <= box.maxY() + m &&
        z >= box.minZ() - m && z <= box.maxZ() + m
}

/** Blocks around a patrolled ship's box that the drake flies in. */
internal const val PATROL_MARGIN = 8.0
private const val PATROL_SLACK = 8.0

/** Minecraft yaw (degrees) of the ship's +Z axis in the world: how far this ship rotation turns about +Y. */
internal fun Quaterniondc.headingDeg(scratch: Vector3d): Float {
    transform(scratch.set(0.0, 0.0, 1.0))
    return Math.toDegrees(VoidDrakeAim.heading(scratch.x, scratch.z)).toFloat()
}

/** [origin] plus [offsetLocal] (ship axes) turned by this ship rotation into world axes, into [out]. */
internal fun Quaterniondc.shipOffsetToWorld(origin: Vector3dc, offsetLocal: Vector3dc, out: Vector3d): Vector3d =
    transform(out.set(offsetLocal)).add(origin)

/** Velocity of world point [p] on a body moving at [v] and turning at [w] about [com]: v + w × (p - com), into [out]. */
internal fun pointVelocity(v: Vector3dc, w: Vector3dc, com: Vector3dc, p: Vector3dc, out: Vector3d): Vector3d {
    val rx = p.x() - com.x()
    val ry = p.y() - com.y()
    val rz = p.z() - com.z()
    return out.set(v.x() + w.y() * rz - w.z() * ry, v.y() + w.z() * rx - w.x() * rz, v.z() + w.x() * ry - w.y() * rx)
}
