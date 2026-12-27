@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import java.util.EnumSet
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.ai.goal.Goal
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Trips over the village chains: from home to the chapel or a neighbour house, a stay there, then home again. Each leg
 * walks the deck to the step-off cell (a shipyard target, which VS's path mixin maps into the walker's frame), then
 * hands over to [NameEaterChainWalk]. Arrival is judged in the ship's frame, so a drifting ship never spoils it.
 */
internal class NameEaterTravelGoal(private val eater: NameEaterEntity) : Goal() {
    private val legs = ArrayDeque<ChainLeg>()
    private val local = Vector3d()
    private var walking = false
    private var failed = false
    private var repaths = 0

    init {
        flags = EnumSet.of(Flag.MOVE, Flag.LOOK, Flag.JUMP)
    }

    override fun canUse(): Boolean {
        if (eater.chainWalk.active) return true
        val level = eater.level() as? ServerLevel ?: return false
        eater.mourning?.let { m ->
            mournTrip(level, m)?.let {
                legs.clear()
                legs.addAll(it)
                return true
            }
            return false
        }
        if (!eater.templeVisiting && eater.templeDue(level.gameTime)) {
            templeTrip(level)?.let {
                legs.clear()
                legs.addAll(it)
                return true
            }
        }
        if (level.gameTime < eater.nextTripTick) return false
        val route = planTrip(level)
        if (route == null) {
            eater.scheduleTrip(level.gameTime, away = false)
            return false
        }
        legs.clear()
        legs.addAll(route)
        return true
    }

    override fun canContinueToUse(): Boolean = eater.chainWalk.active || (legs.isNotEmpty() && !failed)

    override fun start() {
        walking = false
        failed = false
        repaths = 0
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        // A running clip (the stargaze outro, an Eat) finishes before the walk starts.
        if (eater.action != NameEaterEntity.Action.NONE) return
        if (eater.chainWalk.active) {
            walking = true
            return
        }
        if (walking) {
            walking = false
            legs.removeFirstOrNull()
            if (legs.isEmpty()) return
        }
        val leg = legs.firstOrNull() ?: return
        val level = eater.level() as? ServerLevel ?: return
        val ship = level.shipObjectWorld.loadedShips.getById(leg.fromShip) ?: return
        ship.transform.worldToShip.transformPosition(local.set(eater.x, eater.y, eater.z))
        val step = leg.fromStep
        val dx = local.x - (step.x + HALF)
        val dz = local.z - (step.z + HALF)
        if (dx * dx + dz * dz <= ARRIVE_SQR && Math.abs(local.y - step.y) <= ARRIVE_RISE) {
            eater.navigation.stop()
            eater.chainWalk.start(leg)
            walking = true
            repaths = 0
            return
        }
        if (eater.navigation.isDone) {
            if (++repaths > MAX_REPATHS) {
                failed = true
                return
            }
            val path = eater.navigation.createPath(step, 0)
            if (path == null || !eater.navigation.moveTo(path, NameEaterEntity.STROLL_SPEED)) failed = true
        }
    }

    override fun stop() {
        eater.navigation.stop()
        legs.clear()
        val level = eater.level() as? ServerLevel ?: return
        eater.scheduleTrip(level.gameTime, away = eater.currentShipId() != eater.homeShipId)
    }

    /** The legs of the next trip: out from home, or home after a stay; null when no walkable route exists. */
    private fun planTrip(level: ServerLevel): List<ChainLeg>? {
        val here = eater.currentShipId()
        if (here == NO_SHIP) return null
        val village = level.nameEaterVillage(eater.homeShipId) ?: return null
        val pairs = level.walkableVillagePairs(village)
        val target = if (here != eater.homeShipId) eater.homeShipId else pickTripShip(here, village, pairs, eater.random)
        if (target == NO_SHIP) return null
        return nameEaterRoute(here, target, pairs)?.takeIf { it.isNotEmpty() }
    }

    /**
     * The legs to the chapel for a due temple visit; null when it is there already ([NameEaterTempleGoal] takes over).
     * With no chapel or no route, the visit waits for the next one, so the route search does not run each check.
     */
    private fun templeTrip(level: ServerLevel): List<ChainLeg>? {
        val here = eater.currentShipId()
        val village = level.nameEaterVillage(eater.homeShipId)
        val chapel = village?.let(::chapelShip) ?: NO_SHIP
        if (here != NO_SHIP && here == chapel) return null
        val route = if (here == NO_SHIP || village == null || chapel == NO_SHIP) {
            null
        } else {
            nameEaterRoute(here, chapel, level.walkableVillagePairs(village))?.takeIf { it.isNotEmpty() }
        }
        if (route == null) eater.scheduleTemple(level.gameTime)
        return route
    }

    /**
     * The legs to the deck of a mourning; null when on it already ([NameEaterMournGoal] takes over). With no route the
     * Name Eater leaves the mourning, so the route search does not run each check.
     */
    private fun mournTrip(level: ServerLevel, m: NameEaterMourning): List<ChainLeg>? {
        val here = eater.currentShipId()
        if (m.arrived || here == m.shipId) return null
        val village = level.nameEaterVillage(eater.homeShipId)
        val route = if (here == NO_SHIP || m.shipId == NO_SHIP || village == null) {
            null
        } else {
            nameEaterRoute(here, m.shipId, level.walkableVillagePairs(village))?.takeIf { it.isNotEmpty() }
        }
        if (route == null) eater.mourning = null
        return route
    }

    private companion object {
        const val HALF = 0.5
        const val ARRIVE_SQR = 0.8 * 0.8
        const val ARRIVE_RISE = 1.5

        // A partial path ends short of the cell; past this many tries the step-off is out of reach.
        const val MAX_REPATHS = 5
    }
}
