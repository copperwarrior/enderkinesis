@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.ai.goal.WaterAvoidingRandomStrollGoal
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.util.blockLoaded
import org.valkyrienskies.core.api.util.GameTickOnly

/**
 * Walks about on the deck it stands on, near home when that deck is its home ship. Targets are shipyard cells, which
 * VS's path mixin maps into the walker's frame. Only cells with a floor are picked, so it never strolls into the void.
 */
internal class NameEaterStrollGoal(private val eater: NameEaterEntity) :
    WaterAvoidingRandomStrollGoal(eater, NameEaterEntity.STROLL_SPEED) {
    private val local = Vector3d()
    private val cursor = BlockPos.MutableBlockPos()

    override fun getPosition(): Vec3? {
        val level = eater.level() as? ServerLevel ?: return null
        val ship = eater.deckShipUnder()
            ?: return if (eater.homeShipId == NO_SHIP) super.getPosition() else null
        ship.transform.worldToShip.transformPosition(local.set(eater.x, eater.y, eater.z))
        val homeIfAway = eater.homePos
            ?.takeIf { ship.id == eater.homeShipId && it.distToCenterSqr(local.x, local.y, local.z) > HOME_RANGE * HOME_RANGE }
        val cx = homeIfAway?.x ?: Math.floor(local.x).toInt()
        val cy = homeIfAway?.y ?: Math.floor(local.y).toInt()
        val cz = homeIfAway?.z ?: Math.floor(local.z).toInt()
        repeat(TRIES) {
            val x = cx + eater.random.nextInt(RADIUS * 2 + 1) - RADIUS
            val z = cz + eater.random.nextInt(RADIUS * 2 + 1) - RADIUS
            if (!ship.chunkClaim.contains(x shr 4, z shr 4)) return@repeat
            val feet = level.nearestFloorFeetY(x, cy, z, RISE, HEADROOM, cursor)
            if (feet != Int.MIN_VALUE) return Vec3(x + HALF, feet.toDouble(), z + HALF)
        }
        return null
    }

    private companion object {
        const val RADIUS = 8
        const val RISE = 2
        const val TRIES = 10
        const val HOME_RANGE = 12.0
        const val HALF = 0.5
    }
}

/** Free cells a Name Eater needs over its floor: it is 2.4 blocks tall. */
internal const val HEADROOM = 3

/**
 * Feet height of the floor in column ([x], [z]) nearest height [y], within [rise] up or down: a collider below, [headroom]
 * free cells without fluid above, and a safe spot. [Int.MIN_VALUE] when there is none. Unlike `topFeetY` it looks under
 * ceilings, so it finds the floor inside a house. Works in either frame.
 */
@Suppress("LongParameterList") // A column, its search band, the body height and scratch.
internal fun ServerLevel.nearestFloorFeetY(
    x: Int, y: Int, z: Int, rise: Int, headroom: Int, cursor: BlockPos.MutableBlockPos,
): Int {
    for (i in 0..rise * 2) {
        val feet = y + floorScanOffset(i)
        cursor.set(x, feet - 1, z)
        if (!blockLoaded(cursor)) return Int.MIN_VALUE
        if (getBlockState(cursor).getCollisionShape(this, cursor).isEmpty) continue
        if (clearAbove(x, feet, z, headroom, cursor) && safeFeet(x, feet, z, cursor)) return feet
    }
    return Int.MIN_VALUE
}

/** The [i]-th height offset of a floor scan, nearest first and down before up: 0, -1, 1, -2, 2, ... */
internal fun floorScanOffset(i: Int): Int {
    require(i >= 0) { "scan index must not be negative: $i" }
    val step = (i + 1) / 2
    return if (i % 2 == 1) -step else step
}
