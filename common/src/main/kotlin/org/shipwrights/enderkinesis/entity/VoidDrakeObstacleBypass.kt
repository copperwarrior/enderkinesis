@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundEvents
import net.minecraft.world.entity.Entity
import net.minecraft.world.phys.AABB
import org.joml.Vector3d
import org.shipwrights.enderkinesis.util.blockLoaded
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.getShipsIntersecting

/**
 * A rescuing drake whose way is blocked teleports, the enderman way, to the first safe point past the obstacle on its
 * route. It stays short of the route's end and of the owner, so it never catches by teleport; its velocity is kept.
 */
internal class VoidDrakeObstacleBypass {
    private val dir = Vector3d()
    private val cursor = BlockPos.MutableBlockPos()

    /**
     * Teleports [drake] (and any rider) past what blocks its box on the way to ([tx], [ty], [tz]); [avoid] is kept
     * [OWNER_KEEP_OFF] away. Nothing happens when the way is clear or no safe point is found.
     */
    @Suppress("LongParameterList") // A level, the drake and its sweep, a route end and the entity to keep off.
    fun bypass(
        level: ServerLevel, drake: VoidDrakeEntity, approach: VoidDrakeApproach, tx: Double, ty: Double, tz: Double, avoid: Entity?,
    ) {
        dir.set(tx - drake.x, ty - drake.y, tz - drake.z)
        val dist = dir.length()
        val reach = bypassReach(dist)
        if (reach < MIN_JUMP) return
        dir.div(dist)
        val look = bypassLook(drake.deltaMovement.length(), dist)
        val inside = !level.noCollision(drake)
        if (!inside && approach.sweepClear(level, drake, dir.x * look, dir.y * look, dir.z * look, 0)) return
        var d = MIN_JUMP
        while (d <= reach) {
            val px = drake.x + dir.x * d
            val py = drake.y + dir.y * d
            val pz = drake.z + dir.z * d
            // Past the obstacle only: a clear spot the box could fly to straight needs no teleport.
            if (safe(level, drake, px, py, pz, avoid) && (inside || !approach.sweepClear(level, drake, px - drake.x, py - drake.y, pz - drake.z, 0))) {
                teleport(level, drake, px, py, pz)
                return
            }
            d += STEP
        }
    }

    @Suppress("LongParameterList") // A level, the drake, a point and the entity to keep off.
    private fun safe(level: ServerLevel, drake: VoidDrakeEntity, px: Double, py: Double, pz: Double, avoid: Entity?): Boolean {
        if (avoid != null && avoid.distanceToSqr(px, py, pz) < OWNER_KEEP_OFF * OWNER_KEEP_OFF) return false
        if (!level.blockLoaded(cursor.set(px, py, pz))) return false
        var box = drake.boundingBox
        for (rider in drake.passengers) box = box.minmax(rider.boundingBox)
        val moved: AABB = box.move(px - drake.x, py - drake.y, pz - drake.z)
        // A plain block check misses ship hulls, which live in the shipyard: no spot within a ship's box is taken.
        return level.noCollision(moved) && !level.containsAnyLiquid(moved) && level.getShipsIntersecting(moved).none()
    }

    private fun teleport(level: ServerLevel, drake: VoidDrakeEntity, px: Double, py: Double, pz: Double) {
        effects(level, drake)
        // Same level: moveTo plus the riders, and the velocity stays, so the dive goes on.
        drake.teleportTo(px, py, pz)
        effects(level, drake)
    }

    private fun effects(level: ServerLevel, drake: VoidDrakeEntity) {
        if (!drake.isSilent) level.playSound(null, drake.x, drake.y, drake.z, SoundEvents.ENDERMAN_TELEPORT, drake.soundSource, 1f, 1f)
        val w = drake.bbWidth * HALF
        val h = drake.bbHeight * HALF
        level.sendParticles(ParticleTypes.PORTAL, drake.x, drake.y + h, drake.z, PORTAL_COUNT, w.toDouble(), h.toDouble(), w.toDouble(), PORTAL_SPEED)
    }
}

/** How far ahead the box is swept: [LOOK_TICKS] ticks of flight, at least [MIN_LOOK], at most [MAX_LOOK] and the route. */
internal fun bypassLook(speed: Double, dist: Double): Double =
    (speed * LOOK_TICKS).coerceIn(MIN_LOOK, MAX_LOOK).coerceAtMost(dist)

/** The farthest teleport along a route of [dist] blocks: [TARGET_KEEP_OFF] short of its end, at most [MAX_JUMP]. */
internal fun bypassReach(dist: Double): Double = Math.min(dist - TARGET_KEEP_OFF, MAX_JUMP)

internal const val LOOK_TICKS = 3.0
internal const val MIN_LOOK = 2.0
internal const val MAX_LOOK = 16.0
internal const val MIN_JUMP = 1.5
internal const val MAX_JUMP = 24.0
internal const val TARGET_KEEP_OFF = 2.0
internal const val OWNER_KEEP_OFF = 4.0
private const val STEP = 1.0
private const val HALF = 0.5f
private const val PORTAL_COUNT = 48
private const val PORTAL_SPEED = 0.5
