package org.shipwrights.enderkinesis.body

import com.mojang.logging.LogUtils
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.block.stapleFrame
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.VsBodyCreateData
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.internal.joints.VSFixedJoint
import org.valkyrienskies.core.internal.joints.VSJointPose
import org.valkyrienskies.core.internal.world.VsiPhysLevel
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.vsCore
import java.util.concurrent.ConcurrentHashMap

/**
 * The staple body of one anchor. [shipyardPos] and [shipyardRot] are the body's pose in its ship's shipyard; null on a
 * world anchor, whose staple body stays static. [hookLocal] is the hole centre in body axes.
 */
class GreatChainStaple(
    val anchor: GreatChainAnchorRef,
    val bodyId: Long,
    val shipyardPos: Vector3dc?,
    val shipyardRot: Quaterniondc?,
    val hookLocal: Vector3dc,
) {
    /** Physics thread only: the weld to the anchor's ship. */
    var jointId = GreatChainData.NO_JOINT
}

/**
 * The staple loop of each anchor that holds a chain, as a VS body. The links hang on it by body contact; the anchor
 * block keeps only its base, because VS2 makes the whole model a full cube. A staple body on a ship is welded to it.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object GreatChainStaples {
    private val LOG = LogUtils.getLogger()

    // Keyed by VS dimension id, then anchor pos. The physics thread reads it through weldAll and inPhysics.
    private val byDim = ConcurrentHashMap<String, ConcurrentHashMap<Long, GreatChainStaple>>()

    // Game thread only: the anchor state at a failed creation; ensure tries again only after that state changes.
    private val failedByDim = HashMap<String, HashMap<Long, BlockState>>()

    fun clearSession() {
        byDim.clear()
        failedByDim.clear()
    }

    /** Makes the staple body of [anchor] when it has none. The anchor is a loaded anchor block, and its ship is loaded. */
    fun ensure(level: ServerLevel, anchor: GreatChainAnchorRef) {
        val map = byDim.getOrPut(level.dimensionId) { ConcurrentHashMap() }
        if (map.containsKey(anchor.pos.asLong())) return
        val state = level.getBlockState(anchor.pos)
        val failed = failedByDim.getOrPut(level.dimensionId) { HashMap() }
        if (failed[anchor.pos.asLong()] === state) return
        val frame = stapleFrame(anchor.pos, state)
        // The floor states' (normal, out, across) is left-handed, and a mirror has no quaternion. The loop is
        // symmetric across its hole plane, so the right-handed normal gives the same boxes.
        val turn = Matrix3d(Vector3d(frame.out).cross(frame.across), frame.out, frame.across)
        val c = GREAT_CHAIN_STAPLE.modelCentre
        val local = Vector3d(anchor.pos.x + 0.5, anchor.pos.y + 0.5, anchor.pos.z + 0.5)
            .add(turn.transform(Vector3d(c.x() - 0.5, c.y() - 0.5, c.z() - 0.5)))
        val localRot = Quaterniond().setFromNormalized(turn).normalize()
        val ship = if (anchor.shipId == NO_SHIP) null else level.shipObjectWorld.loadedShips.getById(anchor.shipId)
        val worldPos = ship?.transform?.shipToWorld?.transformPosition(local, Vector3d()) ?: Vector3d(local)
        // VS2 rejects a body rotation that is not unit length; a ship rotation was seen at length 0.707.
        val worldRot = (ship?.transform?.shipToWorldRotation?.mul(localRot, Quaterniond()) ?: Quaterniond(localRot)).normalize()
        val id = try {
            level.shipObjectWorld.createBody(
                VsBodyCreateData(
                    dimensionId = level.dimensionId,
                    inertiaData = vsCore.newShipInertiaData(
                        Vector3d(), GREAT_CHAIN_STAPLE_MASS, Matrix3d(GREAT_CHAIN_STAPLE.inertia),
                    ),
                    kinematics = vsCore.newBodyKinematics(Vector3d(), Vector3d(), worldPos, worldRot, Vector3d(1.0), Vector3d()),
                    collisionShape = greatChainStapleShape,
                    // A static body welded to a ship would hold the ship still; it drops for a physics tick before the weld.
                    isStatic = ship == null,
                ),
            ).id
        } catch (t: Throwable) {
            LOG.warn("Great Chain staple body creation failed at {}", anchor.pos, t)
            failed[anchor.pos.asLong()] = state
            return
        }
        failed.remove(anchor.pos.asLong())
        level.markBodyCreated(id)
        level.shipObjectWorld.loadedBodies.getById(id)?.setAttachment(GreatChainLinkHold.forStaple())
        val hookLocal = turn.transformTranspose(Vector3d(frame.hook).sub(local))
        map[anchor.pos.asLong()] = GreatChainStaple(anchor, id, local.takeIf { ship != null }, localRot.takeIf { ship != null }, hookLocal)
    }

    /** Physics thread: welds each ship anchor's staple body to its ship once both are in the physics world. */
    @OptIn(PhysTickOnly::class)
    internal fun weldAll(physLevel: VsiPhysLevel) {
        val staples = byDim[physLevel.dimension] ?: return
        for (staple in staples.values) weld(physLevel, staple)
    }

    @OptIn(PhysTickOnly::class)
    private fun weld(physLevel: VsiPhysLevel, staple: GreatChainStaple) {
        val pos = staple.shipyardPos ?: return
        val rot = staple.shipyardRot ?: return
        if (staple.jointId != GreatChainData.NO_JOINT && physLevel.getJointById(staple.jointId) != null) return
        if (physLevel.getBodyById(staple.bodyId) == null || physLevel.getShipById(staple.anchor.shipId) == null) return
        staple.jointId = physLevel.addJoint(
            VSFixedJoint(
                shipId0 = staple.bodyId,
                pose0 = VSJointPose(Vector3d(), Quaterniond()),
                shipId1 = staple.anchor.shipId,
                pose1 = VSJointPose(Vector3d(pos), Quaterniond(rot)),
            ),
        )
    }

    /** The staple of [anchor] in a VS dimension; any thread. */
    internal fun stapleIn(dimId: String, anchor: GreatChainAnchorRef): GreatChainStaple? = byDim[dimId]?.get(anchor.pos.asLong())

    /** Physics thread: true when [anchor] is a free end or its staple body is in the physics world. */
    @OptIn(PhysTickOnly::class)
    internal fun inPhysics(physLevel: VsiPhysLevel, anchor: GreatChainAnchorRef?): Boolean {
        if (anchor == null) return true
        val staple = byDim[physLevel.dimension]?.get(anchor.pos.asLong()) ?: return false
        return physLevel.getBodyById(staple.bodyId) != null
    }

    /** Deletes each staple body whose anchor holds no chain now. */
    fun sweep(level: ServerLevel, holds: (Long) -> Boolean) {
        failedByDim[level.dimensionId]?.keys?.removeIf { !holds(it) }
        val map = byDim[level.dimensionId] ?: return
        val it = map.values.iterator()
        while (it.hasNext()) {
            val staple = it.next()
            if (holds(staple.anchor.pos.asLong())) continue
            it.remove()
            level.deleteBodyWhenLanded(staple.bodyId)
        }
    }
}
