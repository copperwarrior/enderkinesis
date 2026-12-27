package org.shipwrights.enderkinesis.broomstick

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.projectile.AbstractHurtingProjectile
import net.minecraft.world.entity.projectile.Projectile
import net.minecraft.world.level.Level
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.EntityHitResult
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.registry.EKSounds
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.core.api.util.GameTickOnly

/**
 * Love of the Mother on a broomstick: a projectile that hits the broomstick or one of its riders bounces off as from a
 * mirror and flies back. The projectile mixins call [tryReflect] in place of the hit. The client predicts the bounce
 * from the flag in [BroomstickClientIds]; only the server changes the owner and plays the sound.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object BroomstickReflect {

    // Vanilla gives a deflected fireball this much push per tick along its new path (AbstractHurtingProjectile.hurt).
    private const val FIREBALL_POWER = 0.1
    private const val MIN_NORMAL = 1.0e-6

    /** True when [projectile] bounced off a broomstick; the caller then skips the hit. */
    @JvmStatic
    fun tryReflect(projectile: Projectile, hit: HitResult): Boolean {
        if (hit.type == HitResult.Type.MISS) return false
        val level = projectile.level()
        return when (hit) {
            is EntityHitResult -> reflectFromRider(level, projectile, hit.entity)
            is BlockHitResult -> reflectFromBlock(level, projectile, hit)
            else -> false
        }
    }

    /** The miss that ProjectileUtilBroomstickReflectMixin gives back for a reflected hit, so the projectile flies on. */
    @JvmStatic
    fun miss(projectile: Projectile, hit: HitResult): HitResult =
        BlockHitResult.miss(hit.location, Direction.getNearest(projectile.deltaMovement.x.toFloat(), projectile.deltaMovement.y.toFloat(), projectile.deltaMovement.z.toFloat()), projectile.blockPosition())

    private fun reflectFromRider(level: Level, projectile: Projectile, target: Entity): Boolean {
        val seat = target.vehicle as? BroomstickSeat ?: return false
        if (lovingBroomstick(level, seat.anchorBlock) == null || projectile.owner?.vehicle === seat) return false
        val centre = target.boundingBox.center
        val normal = Vec3(projectile.x - centre.x, projectile.y - centre.y, projectile.z - centre.z)
        reflect(level, projectile, normal, target)
        return true
    }

    // A ship hit has its block and face in the shipyard (VS2 clip), so the face normal turns with the ship.
    private fun reflectFromBlock(level: Level, projectile: Projectile, hit: BlockHitResult): Boolean {
        val ship = lovingBroomstick(level, hit.blockPos) ?: return false
        val rider = if (level is ServerLevel) BroomstickShips.riderOf(ship.id) else null
        if (rider != null && projectile.owner === rider) return false
        val face = hit.direction
        val normal = Vector3d(face.stepX.toDouble(), face.stepY.toDouble(), face.stepZ.toDouble())
        ship.transform.shipToWorldRotation.transform(normal)
        reflect(level, projectile, Vec3(normal.x, normal.y, normal.z), rider)
        return true
    }

    /** The broomstick ship with Love of the Mother that holds [pos], or null. The client reads the synced flag. */
    private fun lovingBroomstick(level: Level, pos: BlockPos): Ship? =
        if (level is ServerLevel) {
            BroomstickGuard.broomstickAt(level, pos)?.takeIf { (it.getAttachment(BroomstickShip::class.java)?.love ?: 0) > 0 }
        } else {
            level.getShipManagingPos(pos)?.takeIf { BroomstickClientIds.loves(it.id) }
        }

    /** Mirrors the velocity about [normal]; one that already moves away flies straight back. [newOwner] takes the shot. */
    private fun reflect(level: Level, projectile: Projectile, normal: Vec3, newOwner: Entity?) {
        val velocity = projectile.deltaMovement
        val length = normal.length()
        val n = if (length < MIN_NORMAL) velocity.normalize().scale(-1.0) else normal.scale(1.0 / length)
        val along = velocity.dot(n)
        val out = if (along < 0.0) velocity.subtract(n.scale(2.0 * along)) else velocity.scale(-1.0)
        projectile.deltaMovement = out
        if (projectile is AbstractHurtingProjectile) {
            val path = out.normalize()
            projectile.xPower = path.x * FIREBALL_POWER
            projectile.yPower = path.y * FIREBALL_POWER
            projectile.zPower = path.z * FIREBALL_POWER
        }
        projectile.hasImpulse = true
        if (level !is ServerLevel) return
        if (newOwner != null) projectile.owner = newOwner
        level.playSound(null, projectile.x, projectile.y, projectile.z, EKSounds.BROOMSTICK_REFLECT.get(), SoundSource.NEUTRAL, 1f, 1f)
    }
}
