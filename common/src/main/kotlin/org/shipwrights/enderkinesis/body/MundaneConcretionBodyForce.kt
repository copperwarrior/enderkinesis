package org.shipwrights.enderkinesis.body

import org.joml.Vector3d
import org.shipwrights.enderkinesis.physics.ConcretionLift
import org.shipwrights.enderkinesis.physics.physicsStepSeconds
import org.shipwrights.enderkinesis.util.gravity
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.PhysVsBody
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.api.world.PhysLevel
import org.valkyrienskies.mod.api.vsApi

/**
 * Each dynamic concretion body cancels its own gravity. A free one also resists every move up to the hold of one
 * concretion; a welded one leaves the drag to [ConcretionLift] on its host ship.
 */
@OptIn(PhysTickOnly::class, VsBeta::class)
object MundaneConcretionBodyForce {

    @Volatile private var registered = false

    // Subscribes on the game thread; the callback runs on the physics thread.
    fun register() {
        if (registered) return
        registered = true
        vsApi.physTickEvent.on { event, _ ->
            val physLevel = event.world
            val step = physicsStepSeconds(event.delta)
            val map = MundaneConcretions.inVsDim(physLevel.dimension) ?: return@on
            if (map.isEmpty()) return@on
            val gravity = physLevel.gravity()
            for (data in map.values) {
                // A body in world stone is static and needs nothing.
                if (!data.free && data.hostShipId == NO_SHIP && data.collisionOffWith == NO_SHIP) continue
                val body = physLevel.getBodyById(data.bodyId) ?: continue
                syncHostCollision(physLevel, data)
                if (body.isStatic) continue
                if (data.free) resist(body, data.takePush(), gravity, step) else floatUp(body, gravity)
            }
        }
    }

    /** The welded body sits inside its host's stone, so contacts with that ship would fight the weld. */
    private fun syncHostCollision(physLevel: PhysLevel, data: MundaneConcretionData) {
        val wanted = if (data.free) NO_SHIP else data.hostShipId
        val current = data.collisionOffWith
        if (current == wanted) return
        if (current != NO_SHIP) {
            physLevel.enableCollisionBetween(data.bodyId, current)
            data.collisionOffWith = NO_SHIP
        }
        if (wanted == NO_SHIP) return
        // False also means "already off", which is the case when both bodies exist.
        if (physLevel.disableCollisionBetween(data.bodyId, wanted) || physLevel.getShipById(wanted) != null) {
            data.collisionOffWith = wanted
        }
    }

    // Body variants scale a force by s³ and a torque by s⁵; the mass here is already world mass, so apply world vectors. VS2 queues vectors by reference.
    private fun floatUp(body: PhysVsBody, gravity: Double) {
        val mass = body.inertiaData.mass
        if (mass <= 0.0) return
        val force = Vector3d(0.0, mass * gravity, 0.0)
        if (force.isFinite) body.applyWorldForceToBodyPos(force, Vector3d())
    }

    /** The entity push is part of the move that the lump resists, so a push moves it only slowly. */
    private fun resist(body: PhysVsBody, push: ConcretionPush?, gravity: Double, step: Double) {
        val mass = body.inertiaData.mass
        if (mass <= 0.0) return
        val kinematics = body.kinematics
        val rotation = kinematics.rotation
        val capForce = ConcretionLift.capMassEach * gravity
        val momentum = Vector3d(kinematics.velocity).mul(mass)
        if (push != null) momentum.add(push.impulse)
        val force = concretionResistance(momentum, step, capForce, Vector3d()).add(0.0, mass * gravity, 0.0)
        if (force.isFinite) body.applyWorldForceToBodyPos(force, Vector3d())
        if (push != null) applyEntityPush(body, push, step)
        // CONCRETION.inertia is for s = 1: scale it by s⁵, and the cap lever arm by s, as the old applyBodyTorque did.
        val scale = kinematics.scaling.x()
        val spin = CONCRETION.inertia.transform(rotation.transformInverse(Vector3d(kinematics.angularVelocity))).mul(scale * scale * scale * scale * scale)
        val torque = concretionResistance(spin, step, capForce * CONCRETION.boundingRadius * scale, Vector3d())
        if (torque.isFinite) body.applyWorldTorque(rotation.transform(torque))
    }

    /** The impulse spread over one physics step. */
    private fun applyEntityPush(body: PhysVsBody, push: ConcretionPush, step: Double) {
        val rotation = body.kinematics.rotation
        val force = Vector3d(push.impulse).div(step)
        // The body offset is world length, turned into body axes only.
        val at = rotation.transformInverse(Vector3d(push.offset))
        if (!force.isFinite || !at.isFinite) return
        body.applyWorldForceToBodyPos(force, at)
    }
}
