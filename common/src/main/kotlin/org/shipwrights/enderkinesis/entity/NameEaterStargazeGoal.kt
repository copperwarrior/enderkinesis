@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import java.util.EnumSet
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.ai.goal.Goal
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.util.colliderClip
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Now and then walks to a floor cell open to the sky on its home ship, near home, and looks at the stars through its
 * spyglass: SpyStart, SpyLook for a while, SpyEnd. The spot is a shipyard cell, so a drifting or turning ship never
 * moves it; only a hit, a due trip or a blocked spot ends the watch early.
 */
internal class NameEaterStargazeGoal(private val eater: NameEaterEntity) : Goal() {
    private val spot = BlockPos.MutableBlockPos()
    private val cursor = BlockPos.MutableBlockPos()
    private val local = Vector3d()
    private var gazing = false
    private var repaths = 0
    private var blocked = false

    init {
        flags = EnumSet.of(Flag.MOVE, Flag.LOOK, Flag.JUMP)
    }

    override fun canUse(): Boolean {
        if (eater.mourning != null || eater.action != NameEaterEntity.Action.NONE || eater.chainWalk.active) return false
        // The selector asks a goal that is not running only every other tick.
        if (eater.random.nextInt(reducedTickDelay(CHANCE_TICKS)) != 0) return false
        val level = eater.level() as? ServerLevel ?: return false
        val ship = homeShipUnder() ?: return false
        val home = eater.homePos ?: return false
        ship.transform.worldToShip.transformPosition(local.set(eater.x, eater.y, eater.z))
        val cy = Math.floor(local.y).toInt()
        repeat(TRIES) {
            val x = home.x + eater.random.nextInt(RADIUS * 2 + 1) - RADIUS
            val z = home.z + eater.random.nextInt(RADIUS * 2 + 1) - RADIUS
            if (!ship.chunkClaim.contains(x shr 4, z shr 4)) return@repeat
            val feet = level.nearestFloorFeetY(x, cy, z, RISE, HEADROOM, cursor)
            if (feet == Int.MIN_VALUE) return@repeat
            spot.set(x, feet, z)
            if (openToSky(level, ship)) return true
        }
        return false
    }

    override fun start() {
        gazing = false
        blocked = false
        repaths = 0
    }

    override fun canContinueToUse(): Boolean =
        eater.hurtTime == 0 && !blocked && (!gazing || eater.action != NameEaterEntity.Action.NONE)

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        val level = eater.level() as? ServerLevel ?: return
        val ship = homeShipUnder() ?: return
        if (gazing) {
            if (eater.tickCount % RECHECK_TICKS == 0 && !openToSky(level, ship)) blocked = true
            return
        }
        ship.transform.worldToShip.transformPosition(local.set(eater.x, eater.y, eater.z))
        val dx = local.x - (spot.x + HALF)
        val dz = local.z - (spot.z + HALF)
        if (dx * dx + dz * dz <= ARRIVE_SQR && Math.abs(local.y - spot.y) <= ARRIVE_RISE) {
            eater.navigation.stop()
            eater.startStargaze(LOOK_MIN_TICKS + eater.random.nextInt(LOOK_MAX_TICKS - LOOK_MIN_TICKS + 1))
            gazing = true
            return
        }
        if (eater.navigation.isDone) {
            if (++repaths > MAX_REPATHS) {
                blocked = true
                return
            }
            val path = eater.navigation.createPath(spot, 0)
            if (path == null || !eater.navigation.moveTo(path, NameEaterEntity.STROLL_SPEED)) blocked = true
        }
    }

    override fun stop() {
        eater.navigation.stop()
        eater.endStargaze()
    }

    private fun homeShipUnder(): Ship? = eater.deckShip()?.takeIf { it.id == eater.homeShipId }

    /** No block over the spot up to the build limit in the ship, and open sky over its world position with no ship above. */
    private fun openToSky(level: ServerLevel, ship: Ship): Boolean {
        for (y in spot.y + HEADROOM until level.maxBuildHeight) {
            if (!level.getBlockState(cursor.set(spot.x, y, spot.z)).isAir) return false
        }
        // Ygann has no sky light, so canSeeSky is always false there; VS2's clip also hits ship blocks over the column.
        ship.transform.shipToWorld.transformPosition(local.set(spot.x + HALF, spot.y + HEADROOM + HALF, spot.z + HALF))
        val top = level.maxBuildHeight.toDouble()
        if (local.y >= top) return true
        val from = Vec3(local.x, local.y, local.z)
        return level.clip(colliderClip(from, Vec3(local.x, top, local.z), eater)).type == HitResult.Type.MISS
    }

    private companion object {
        // About one watch every 2 minutes of free time.
        const val CHANCE_TICKS = 2400
        const val RADIUS = 8
        const val RISE = 2
        const val TRIES = 12
        const val HALF = 0.5
        const val ARRIVE_SQR = 0.8 * 0.8
        const val ARRIVE_RISE = 1.5
        const val MAX_REPATHS = 3
        const val RECHECK_TICKS = 20
        const val LOOK_MIN_TICKS = 10 * 20
        const val LOOK_MAX_TICKS = 60 * 20
    }
}
