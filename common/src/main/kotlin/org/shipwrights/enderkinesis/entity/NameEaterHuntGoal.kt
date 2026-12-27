@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import java.util.EnumSet
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.ai.goal.Goal
import org.joml.Vector3d
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.util.GameTickOnly

/**
 * Now and then, holding no name, seeks a named creature on the ship it stands on, walks up to it and eats its name
 * (the Eat clip). The walk target is the prey's position in the ship's frame, read each repath, so a drifting ship
 * never misleads it. The name moves when the clip ends ([NameEaterEntity.finishEat]).
 */
internal class NameEaterHuntGoal(private val eater: NameEaterEntity) : Goal() {
    private var prey: LivingEntity? = null
    private var eating = false
    private var repaths = 0
    private var lost = false
    private val local = Vector3d()
    private val preyLocal = Vector3d()

    init {
        flags = EnumSet.of(Flag.MOVE, Flag.LOOK, Flag.JUMP)
    }

    override fun canUse(): Boolean {
        if (eater.eatenName != null || eater.mourning != null || eater.action != NameEaterEntity.Action.NONE || eater.chainWalk.active) return false
        if (eater.random.nextInt(CHANCE_TICKS) != 0) return false
        val ship = eater.deckShip() ?: return false
        val box = eater.boundingBox.inflate(RANGE)
        prey = eater.level().getEntitiesOfClass(LivingEntity::class.java, box) {
            it.isNameEaterPrey() && !eater.hasEaten(it) && it.deckShipUnder()?.id == ship.id
        }.minByOrNull { it.distanceToSqr(eater) }
        return prey != null
    }

    override fun start() {
        eating = false
        lost = false
        repaths = 0
    }

    override fun canContinueToUse(): Boolean {
        if (eating) return eater.action == NameEaterEntity.Action.EAT
        val p = prey ?: return false
        return !lost && p.isNameEaterPrey() && p.distanceToSqr(eater) < GIVE_UP_SQR
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        val p = prey ?: return
        eater.lookControl.setLookAt(p, LOOK_TURN, LOOK_TURN)
        if (eating) return
        val ship = eater.deckShip() ?: return
        toShip(ship, eater.x, eater.y, eater.z, local)
        toShip(ship, p.x, p.y, p.z, preyLocal)
        if (local.distanceSquared(preyLocal) <= REACH_SQR) {
            eater.navigation.stop()
            eater.startEat(p)
            eating = true
            return
        }
        if (eater.navigation.isDone || eater.tickCount % REPATH_TICKS == 0) {
            if (eater.navigation.isDone && ++repaths > MAX_REPATHS) {
                lost = true
                return
            }
            eater.navigation.moveTo(preyLocal.x, preyLocal.y, preyLocal.z, NameEaterEntity.STROLL_SPEED)
        }
    }

    override fun stop() {
        eater.navigation.stop()
        prey = null
    }

    private fun toShip(ship: Ship, x: Double, y: Double, z: Double, out: Vector3d) {
        ship.transform.worldToShip.transformPosition(out.set(x, y, z))
    }

    private companion object {
        // Goals check every 2nd tick: about one hunt per 30 s of free time with prey in reach.
        const val CHANCE_TICKS = 300
        const val RANGE = 16.0
        const val REACH_SQR = 2.5 * 2.5
        const val GIVE_UP_SQR = 24.0 * 24.0
        const val REPATH_TICKS = 20
        const val MAX_REPATHS = 6
        const val LOOK_TURN = 30f
    }
}
