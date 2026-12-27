package org.shipwrights.enderkinesis.dimension.tendril

import com.mojang.logging.LogUtils
import net.minecraft.server.level.ServerLevel
import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Vector3d
import org.shipwrights.enderkinesis.util.deleteStandaloneBody
import org.valkyrienskies.core.api.VsBeta
import org.shipwrights.enderkinesis.util.staticDebug // STATIC-DEBUG: strip
import org.valkyrienskies.core.api.bodies.BodyPhysicsListener
import org.valkyrienskies.core.api.bodies.LoadedServerVsBody
import org.valkyrienskies.core.api.bodies.PhysVsBody
import org.valkyrienskies.core.api.bodies.VsBodyCreateData
import org.valkyrienskies.core.api.bodies.shape.CompoundBodyShapeData
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.world.PhysLevel
import org.valkyrienskies.core.api.world.ServerShipWorld
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.vsCore

private val LOG = LogUtils.getLogger()

/** Static bodies do not use mass; the solver needs a finite value. */
private const val TENDRIL_BODY_MASS = 1000.0

/** Half of the central-difference step for the bone velocities. */
private const val VELOCITY_STEP_SEC = 1.0 / 240.0

/** Saved with each tendril body, so a body left by a crash is found and deleted after the next load. */
class YgannTendrilMark {
    var startTick: Long = 0L
}

/**
 * Moves the compound boxes of one tendril on each physics tick. The pose comes from the shared pose function, and each
 * box gets its true velocity, so the solver pushes ships by the motion. Transient: the event ends with the body.
 */
@OptIn(VsBeta::class)
class TendrilBodyDriver(
    private val anim: TendrilAnimSet,
    private val plan: TendrilPlan,
    private val index: Int,
    private val bodyX: Double,
    private val bodyY: Double,
    private val bodyZ: Double,
) : BodyPhysicsListener {

    /** Last server game tick. The server thread writes it; the physics thread adds its own time since the change. */
    @Volatile var gameTick: Long = plan.startTick

    // Physics thread only.
    private var seenTick = Long.MIN_VALUE
    private var sinceTick = 0.0
    private val now = TendrilPose(anim.rig.bones.size)
    private val before = TendrilPose(anim.rig.bones.size)
    private val after = TendrilPose(anim.rig.bones.size)
    private val dq = Quaterniond()

    override fun physTick(physBody: PhysVsBody, physLevel: PhysLevel) = physTick(physBody, physLevel, 0.0)

    override fun physTick(physBody: PhysVsBody, physLevel: PhysLevel, delta: Double) {
        val tick = gameTick
        if (tick != seenTick) {
            seenTick = tick
            sinceTick = 0.0
        } else {
            sinceTick = (sinceTick + delta).coerceAtMost(1.0 / 20.0)
        }
        val t = plan.elapsed(tick) + sinceTick
        val spec = plan.tendrils[index]
        anim.pose(spec, t, plan.seaY, now)
        anim.pose(spec, t - VELOCITY_STEP_SEC, plan.seaY, before)
        anim.pose(spec, t + VELOCITY_STEP_SEC, plan.seaY, after)
        val inv = 1.0 / (2.0 * VELOCITY_STEP_SEC)
        for (b in now.centre.indices) {
            val c = now.centre[b]
            val v = Vector3d(after.centre[b]).sub(before.centre[b]).mul(inv)
            after.rotation[b].mul(before.rotation[b].conjugate(dq), dq)
            if (dq.w < 0.0) dq.set(-dq.x, -dq.y, -dq.z, -dq.w)
            val omega = Vector3d(dq.x, dq.y, dq.z).mul(2.0 * inv)
            // Fresh vectors: core may keep the references in the segment PoseVel.
            physBody.setCollisionSegmentTransform(
                b,
                Vector3d(c.x - bodyX, c.y - bodyY, c.z - bodyZ),
                Quaterniond(now.rotation[b]),
                v,
                omega,
            )
        }
    }
}

/** Creates the static compound body of tendril [index] at its pose at [elapsed]. Returns the body id, or null. */
@OptIn(GameTickOnly::class, VsBeta::class)
internal fun ServerLevel.createTendrilBody(anim: TendrilAnimSet, plan: TendrilPlan, index: Int, elapsed: Double): Long? {
    val shipWorld = shipObjectWorld as? ServerShipWorld ?: return null
    val spec = plan.tendrils[index]
    val pose = TendrilPose(anim.rig.bones.size)
    anim.pose(spec, elapsed, plan.seaY, pose)
    val bodyPos = Vector3d(spec.x, plan.seaY, spec.z)
    val children = ArrayList<CompoundBodyShapeData.Child>(anim.rig.bones.size)
    for (b in anim.rig.bones.indices) {
        val lengths = Vector3d(
            2.0 * anim.rig.halfExtent(spec, b, 0),
            2.0 * anim.rig.halfExtent(spec, b, 1),
            2.0 * anim.rig.halfExtent(spec, b, 2),
        )
        children.add(
            vsCore.newCompoundBodyShapeChild(
                vsCore.newBoxBodyShape(lengths),
                Vector3d(pose.centre[b]).sub(bodyPos),
                Quaterniond(pose.rotation[b]),
                1.0,
                Vector3d(),
            ),
        )
    }
    return try {
        val body = shipWorld.createBody(
            VsBodyCreateData(
                dimensionId = dimensionId,
                inertiaData = vsCore.newShipInertiaData(
                    Vector3d(), TENDRIL_BODY_MASS, Matrix3d().identity().scale(TENDRIL_BODY_MASS),
                ),
                kinematics = vsCore.newBodyKinematics(
                    Vector3d(), Vector3d(), bodyPos, Quaterniond(), Vector3d(1.0), Vector3d(),
                ),
                collisionShape = vsCore.newCompoundBodyShape(children),
                isStatic = true,
            ),
        )
        staticDebug("TendrilBodies.create", body.id, true, null, dimensionId) // STATIC-DEBUG: strip
        val loaded = shipWorld.loadedBodies.getById(body.id)
        if (loaded == null) {
            LOG.warn("Tendril body {} is not loaded; deleting it", body.id)
            shipWorld.deleteBody(body)
            return null
        }
        loaded.setAttachment(YgannTendrilMark().apply { startTick = plan.startTick })
        loaded.setAttachment(TendrilBodyDriver(anim, plan, index, bodyPos.x, bodyPos.y, bodyPos.z))
        body.id
    } catch (t: Throwable) {
        LOG.warn("Tendril body creation failed at {} {}", spec.x, spec.z, t)
        null
    }
}

/** Server thread: hands the game tick to the physics driver of [bodyId]. */
@OptIn(GameTickOnly::class, VsBeta::class)
internal fun ServerLevel.feedTendrilBody(bodyId: Long, tick: Long) {
    shipObjectWorld.loadedBodies.getById(bodyId)?.getAttachment(TendrilBodyDriver::class.java)?.gameTick = tick
}

/** Deletes the tendril bodies [stray] of a run that a stop or a crash cut off; no event runs over a restart. */
@OptIn(VsBeta::class)
internal fun ServerLevel.deleteStrayTendrilBodies(stray: List<LoadedServerVsBody>) {
    for (body in stray) deleteStandaloneBody(body.id)
    if (stray.isNotEmpty()) LOG.info("Deleted {} stray Tendril Rise bodies", stray.size)
}
