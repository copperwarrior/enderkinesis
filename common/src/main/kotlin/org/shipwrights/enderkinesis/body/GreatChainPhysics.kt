package org.shipwrights.enderkinesis.body

import org.joml.Quaterniond
import org.joml.Vector3d
import org.joml.Vector3dc
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.internal.joints.VSDistanceJoint
import org.valkyrienskies.core.internal.joints.VSJoint
import org.valkyrienskies.core.internal.joints.VSJointPose
import org.valkyrienskies.core.internal.world.VsiPhysLevel
import org.valkyrienskies.mod.api.vsApi

/**
 * The physics-thread half of the Great Chains. A body made on the game thread is in the physics world only some
 * ticks later, so the joints wait here until [VsiPhysLevel.getBodyById] finds every body.
 */
@OptIn(PhysTickOnly::class, VsBeta::class)
internal object GreatChainPhysics {

    @Volatile private var registered = false

    // Subscribes on the game thread; the callback runs on the physics thread.
    fun register() {
        if (registered) return
        registered = true
        vsApi.physTickEvent.on { event, _ ->
            val physLevel = event.world as? VsiPhysLevel ?: return@on
            val retired = GreatChains.retiredInVsDim(physLevel.dimension) ?: return@on
            // A split or a lost anchor retires a record; its pieces make their own joints.
            while (true) retire(physLevel, retired.poll() ?: break)
            GreatChainStaples.weldAll(physLevel)
            val chains = GreatChains.inVsDim(physLevel.dimension) ?: return@on
            for (data in chains.values) {
                if (!data.removed) step(physLevel, data)
            }
        }
    }

    private fun step(physLevel: VsiPhysLevel, data: GreatChainData) {
        val hooks = data.hooks
        val want = data.wantJoints && hooks != null
        val mode = GreatChainLinkJoints.mode
        if (want && data.jointsReady && data.inPhysics && data.appliedMode == mode) return
        if (!allBodiesIn(physLevel, data)) return
        if (!data.inPhysics) data.inPhysics = GreatChainStaples.inPhysics(physLevel, data.anchorA) && GreatChainStaples.inPhysics(physLevel, data.anchorB)
        if (!want || hooks == null) {
            dropJoints(physLevel, data)
            return
        }
        data.jointsReady = makeJoints(physLevel, data, hooks)
        if (!data.jointsReady) {
            data.physicsReady = false
            return
        }
        // D6 joints do not hold a clump apart, so links two apart must collide there.
        if (mode == GreatChainLinkMode.CONTACTS) {
            if (!data.pairsOff) setNextButOnePairs(physLevel, data, collide = false)
        } else if (!data.pairsOn) {
            setNextButOnePairs(physLevel, data, collide = true)
        }
        data.appliedMode = mode.takeIf { GreatChainLinkJoints.apply(physLevel, data, mode) }
        data.physicsReady = data.inPhysics && data.appliedMode == mode
    }

    private fun retire(physLevel: VsiPhysLevel, data: GreatChainData) {
        dropJoints(physLevel, data)
        // A piece no longer threads the links between its ends, so they collide again.
        setNextButOnePairs(physLevel, data, collide = true)
    }

    private fun allBodiesIn(physLevel: VsiPhysLevel, data: GreatChainData): Boolean {
        for (id in data.linkIds) if (physLevel.getBodyById(id) == null) return false
        return true
    }

    /** True when every slot that can hold a joint now holds one. */
    private fun makeJoints(physLevel: VsiPhysLevel, data: GreatChainData, hooks: GreatChainHooks): Boolean {
        var complete = true
        val last = data.jointIds.size - 1
        for (slot in 0..last) {
            if (data.jointIds[slot] != GreatChainData.NO_JOINT && physLevel.getJointById(data.jointIds[slot]) != null) continue
            val anchor = when (slot) {
                0 -> hooks.a
                last -> hooks.b
                else -> null
            }
            val joint = when {
                slot in 1 until last -> linkJoint(data.linkIds[slot - 1], data.linkIds[slot])
                // A free end has no anchor joint.
                anchor == null -> continue
                // An anchor ship that is not in the physics world yet gets its joint on a later tick.
                anchor.ship != null && physLevel.getShipById(anchor.ship) == null -> {
                    complete = false
                    continue
                }
                else -> anchorJoint(anchor, data.linkIds[if (slot == 0) 0 else last - 1])
            }
            data.jointIds[slot] = adopt(physLevel, joint) ?: physLevel.addJoint(joint)
            if (data.jointIds[slot] == GreatChainData.NO_JOINT) complete = false
        }
        return complete
    }

    /**
     * Links i and i + 2 meet only when the chain bunches up; the interlock holds them apart. Turning their contact off
     * removes one always-overlapping broadphase pair per link. VS2 drops these pairs itself when a body unloads.
     */
    private fun setNextButOnePairs(physLevel: VsiPhysLevel, data: GreatChainData, collide: Boolean) {
        val ids = data.linkIds
        // False only for a pair already in the wanted state or a body gone from physics: both need nothing.
        for (i in 0 until ids.size - 2) {
            if (collide) physLevel.enableCollisionBetween(ids[i], ids[i + 2]) else physLevel.disableCollisionBetween(ids[i], ids[i + 2])
        }
        data.pairsOff = !collide
        data.pairsOn = collide
    }

    /** VS2 saves joints with the world; after a load the saved safety joint is taken over, not made twice. */
    private fun adopt(physLevel: VsiPhysLevel, wanted: VSJoint): Int? {
        for (id in physLevel.getJointsFromShip(wanted.shipId1 ?: return null)) {
            val joint = physLevel.getJointById(id) as? VSDistanceJoint ?: continue
            if (joint.shipId0 == wanted.shipId0 && joint.shipId1 == wanted.shipId1) return id
        }
        return null
    }

    private fun dropJoints(physLevel: VsiPhysLevel, data: GreatChainData) {
        data.physicsReady = false
        data.jointsReady = false
        data.appliedMode = null
        GreatChainLinkJoints.drop(physLevel, data)
        // An unload may have dropped the pairs in VS2; disabling them again later is harmless.
        data.pairsOff = false
        data.pairsOn = false
        for (slot in data.jointIds.indices) {
            val id = data.jointIds[slot]
            if (id == GreatChainData.NO_JOINT) continue
            data.jointIds[slot] = GreatChainData.NO_JOINT
            if (physLevel.getJointById(id) != null) physLevel.removeJoint(id)
        }
    }

    /** The anchor side holds the staple hook in its own frame: world (null ship), or the ship's shipyard. */
    private fun anchorJoint(anchor: GreatChainHook, linkId: Long): VSJoint =
        safetyJoint(anchor.ship, VSJointPose(Vector3d(anchor.hook), Quaterniond()), linkId, GreatChainJointReach.anchor)

    private fun linkJoint(before: Long, after: Long): VSJoint =
        safetyJoint(before, VSJointPose(Vector3d(), Quaterniond()), after, GreatChainJointReach.link)

    private fun safetyJoint(body0: Long?, pose0: VSJointPose, linkId: Long, reach: Float): VSJoint = VSDistanceJoint(
        shipId0 = body0,
        pose0 = pose0,
        shipId1 = linkId,
        pose1 = VSJointPose(Vector3d(), Quaterniond()),
        maxDistance = reach,
    )
}

/** An anchor's ship (null = world) and staple hook in that frame. Made on the game thread from the block state. */
class GreatChainHook(val ship: Long?, val hook: Vector3dc)

/** The hooks of the two ends; null is a free end. */
class GreatChainHooks(val a: GreatChainHook?, val b: GreatChainHook?)

/**
 * Safety joint lengths from the models. A joint acts only past the furthest pose of a real interlock, plus half a bar
 * of slack, so contacts do the holding.
 */
internal object GreatChainJointReach {
    val link: Float get() = (GreatChainLinkMeasure.maxPitch + GreatChainLinkMeasure.barThickness / 2.0).toFloat()

    /** The end bar may sit anywhere in the staple hole. */
    val anchor: Float
        get() {
            val s = GreatChainStapleMeasure
            val m = GreatChainLinkMeasure
            return (m.barToCentre + maxOf(s.holeHalfOut, s.holeHalfAcross) + m.barThickness / 2.0).toFloat()
        }
}
