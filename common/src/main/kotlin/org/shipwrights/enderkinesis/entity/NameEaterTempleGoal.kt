@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import java.util.EnumSet
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.ai.goal.Goal
import org.joml.Vector3d
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.util.GameTickOnly

/**
 * When a temple visit is due and [NameEaterTravelGoal] has brought it to the chapel ship, walks to a floor cell near the
 * temple cell and stays there a while; the idle-second roll ([rollIdleMoment]) makes it pray there.
 */
internal class NameEaterTempleGoal(private val eater: NameEaterEntity) : Goal() {
    private val spot = BlockPos.MutableBlockPos()
    private val cursor = BlockPos.MutableBlockPos()
    private val local = Vector3d()
    private var chapel = 0L
    private var arrived = false
    private var visitEnd = 0L
    private var repaths = 0
    private var blocked = false

    init {
        flags = EnumSet.of(Flag.MOVE, Flag.LOOK, Flag.JUMP)
    }

    override fun canUse(): Boolean {
        if (eater.mourning != null || eater.action != NameEaterEntity.Action.NONE || eater.chainWalk.active) return false
        val level = eater.level() as? ServerLevel ?: return false
        val now = level.gameTime
        if (!eater.templeDue(now)) return false
        val village = level.nameEaterVillage(eater.homeShipId)
        val cell = village?.templeCell
        if (village == null || cell == null) {
            eater.scheduleTemple(now)
            return false
        }
        chapel = chapelShip(village)
        if (eater.deckShip()?.id != chapel) return false
        repeat(TRIES) {
            val x = cell.x + eater.random.nextInt(RADIUS * 2 + 1) - RADIUS
            val z = cell.z + eater.random.nextInt(RADIUS * 2 + 1) - RADIUS
            val feet = level.nearestFloorFeetY(x, cell.y, z, RISE, HEADROOM, cursor)
            if (feet != Int.MIN_VALUE) {
                spot.set(x, feet, z)
                return true
            }
        }
        spot.set(cell)
        return true
    }

    override fun start() {
        eater.templeVisiting = true
        arrived = false
        blocked = false
        repaths = 0
    }

    override fun canContinueToUse(): Boolean {
        if (eater.hurtTime != 0 || blocked) return false
        return !arrived || eater.level().gameTime < visitEnd || eater.action != NameEaterEntity.Action.NONE
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        if (arrived) return
        val ship = eater.deckShip()?.takeIf { it.id == chapel } ?: run {
            blocked = true
            return
        }
        if (atSpot(ship)) {
            eater.navigation.stop()
            arrived = true
            visitEnd = eater.level().gameTime + VISIT_TICKS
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
        eater.templeVisiting = false
        eater.navigation.stop()
        eater.scheduleTemple(eater.level().gameTime)
    }

    private fun atSpot(ship: Ship): Boolean {
        ship.transform.worldToShip.transformPosition(local.set(eater.x, eater.y, eater.z))
        val dx = local.x - (spot.x + HALF)
        val dz = local.z - (spot.z + HALF)
        return dx * dx + dz * dz <= ARRIVE_SQR && Math.abs(local.y - spot.y) <= ARRIVE_RISE
    }

    private companion object {
        const val RADIUS = 3
        const val RISE = 2
        const val TRIES = 8
        const val HALF = 0.5
        const val ARRIVE_SQR = 0.8 * 0.8
        const val ARRIVE_RISE = 1.5
        const val MAX_REPATHS = 3
        const val VISIT_TICKS = 60 * 20
    }
}

/** Once each idle second: a prayer near the temple, else now and then the IdleTweaking clip. */
internal fun NameEaterEntity.rollIdleMoment(level: ServerLevel) {
    if (!idle() || mourning != null) return
    if (random.nextInt(PRAY_CHANCE) == 0 && nearTemple(level)) {
        startPray(PRAY_HOLD_MIN_TICKS + random.nextInt(PRAY_HOLD_SPREAD_TICKS))
        return
    }
    if (random.nextInt(TWEAK_CHANCE) == 0) startIdleTweak()
}

/** On the chapel ship within [TEMPLE_NEAR] blocks of the temple cell, measured in the shipyard. */
private fun NameEaterEntity.nearTemple(level: ServerLevel): Boolean {
    val village = level.nameEaterVillage(homeShipId) ?: return false
    val cell = village.templeCell ?: return false
    val ship = deckShip()?.takeIf { it.id == chapelShip(village) } ?: return false
    val local = ship.transform.worldToShip.transformPosition(Vector3d(x, y, z))
    return local.distanceSquared(cell.x + 0.5, cell.y.toDouble(), cell.z + 0.5) <= TEMPLE_NEAR * TEMPLE_NEAR
}

// About one prayer per 15 idle seconds near the temple; a 5 to 10 s hold.
private const val PRAY_CHANCE = 15
private const val PRAY_HOLD_MIN_TICKS = 5 * 20
private const val PRAY_HOLD_SPREAD_TICKS = 5 * 20 + 1

// About once a minute of idle time.
private const val TWEAK_CHANCE = 60
private const val TEMPLE_NEAR = 6.0
