package org.shipwrights.enderkinesis.body

import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Vector3d
import org.joml.Vector3dc
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.properties.BodyKinematics
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.internal.joints.VSD6Joint
import org.valkyrienskies.core.internal.joints.VSD6Joint.D6Axis
import org.valkyrienskies.core.internal.joints.VSD6Joint.D6Drive
import org.valkyrienskies.core.internal.joints.VSD6Joint.D6Motion
import org.valkyrienskies.core.internal.joints.VSJointPose
import org.valkyrienskies.core.internal.world.VsiPhysLevel
import java.util.EnumMap
import kotlin.math.abs
import kotlin.math.max

enum class GreatChainLinkMode { CONTACTS, D6 }

/** The D6 stand-in for the neighbour contacts, so the two can be compared in game. */
@OptIn(PhysTickOnly::class, VsBeta::class)
internal object GreatChainLinkJoints {
    /** Game thread writes, physics thread reads. Per server session, never saved. */
    @Volatile
    var mode = GreatChainLinkMode.CONTACTS

    /** Game thread only: new chains are native VS chains (the default); live chains keep their own path. Per session, never saved. */
    var newChainsNative = true

    private const val PX = 1.0 / 16.0
    private const val LATERAL_PX = 1.0
    private const val TWIST_DEGREES = 22.0

    // A link folds onto its neighbour's far bar at 180° about either bar; stop short of that and the cone singularity.
    private const val SWING_DEGREES = 150.0
    private const val GRAVITY = 9.81

    // The friction drives reach their cap at these slip rates.
    private const val SLIP_SPEED = 0.05
    private const val SLIP_SPIN = 0.1

    /** Links two apart clash when the mean pitch is under this; n/n+2 collision is off, so the joint keeps it. */
    private val minPitch: Double get() = GreatChainLinkMeasure.minPitch

    /** One link's weight on a contact times the contact friction. */
    val frictionForce: Double get() = GreatChains.LINK_DYNAMIC_FRICTION * GREAT_CHAIN_LINK_MASS * GRAVITY

    /** The friction force at the bar's half thickness, the arm of a rolling contact. */
    val frictionTorque: Double get() = frictionForce * GreatChainLinkMeasure.barThickness / 2.0

    /** True when every slot holds the joint and collision state of [mode]. Not a per-step call: the caller skips it once applied. */
    fun apply(physLevel: VsiPhysLevel, data: GreatChainData, mode: GreatChainLinkMode): Boolean {
        if (mode == GreatChainLinkMode.CONTACTS) {
            drop(physLevel, data)
            return true
        }
        var complete = true
        val last = data.d6Ids.size - 1
        for (slot in 0..last) {
            val id = data.d6Ids[slot]
            if (id != GreatChainData.NO_JOINT && physLevel.getJointById(id) != null) continue
            // A free end has no joint.
            if ((slot == 0 && data.anchorA == null) || (slot == last && data.anchorB == null)) continue
            val a = first(physLevel, data, slot)
            val b = second(physLevel, data, slot)
            if (a == null || b == null) {
                complete = false
                continue
            }
            val ka = physLevel.getBodyById(a)?.kinematics
            val kb = physLevel.getBodyById(b)?.kinematics
            if (ka == null || kb == null) {
                complete = false
                continue
            }
            val joint = when (slot) {
                0 -> stapleJoint(physLevel, data.anchorA, a, ka, b, kb)
                last -> stapleJoint(physLevel, data.anchorB, b, kb, a, ka)
                else -> linkJoint(a, ka, b, kb)
            }
            if (joint == null) {
                complete = false
                continue
            }
            data.d6Ids[slot] = physLevel.addJoint(joint)
            if (data.d6Ids[slot] == GreatChainData.NO_JOINT) {
                complete = false
                continue
            }
            // The staple keeps its contacts: its free turns let the end bar clip through the loop otherwise.
            // False only for a pair already off; nothing to do then.
            if (slot in 1 until last) physLevel.disableCollisionBetween(a, b)
        }
        return complete
    }

    /** Removes the D6 joints and turns the neighbour contacts back on. */
    fun drop(physLevel: VsiPhysLevel, data: GreatChainData) {
        for (slot in data.d6Ids.indices) {
            val id = data.d6Ids[slot]
            if (id == GreatChainData.NO_JOINT) continue
            data.d6Ids[slot] = GreatChainData.NO_JOINT
            if (physLevel.getJointById(id) != null) physLevel.removeJoint(id)
            val a = first(physLevel, data, slot) ?: continue
            val b = second(physLevel, data, slot) ?: continue
            // False for a body gone from physics; it collides again when it comes back.
            physLevel.enableCollisionBetween(a, b)
        }
    }

    private fun first(physLevel: VsiPhysLevel, data: GreatChainData, slot: Int): Long? =
        if (slot == 0) data.anchorA?.let { GreatChainStaples.stapleIn(physLevel.dimension, it)?.bodyId } else data.linkIds[slot - 1]

    private fun second(physLevel: VsiPhysLevel, data: GreatChainData, slot: Int): Long? =
        if (slot == data.linkIds.size) data.anchorB?.let { GreatChainStaples.stapleIn(physLevel.dimension, it)?.bodyId } else data.linkIds[slot]

    /**
     * Frames meet at the taut contact. Joint X runs from [a] to [b]; joint Y is A's thin axis, along which B's bar
     * lies at the 90° turn, so twist zero holds the alternation. The ends are read from the live poses: a lay may flip a link.
     */
    private fun linkJoint(a: Long, ka: BodyKinematics, b: Long, kb: BodyKinematics): VSD6Joint {
        val contact = GreatChainLinkMeasure.maxPitch / 2.0
        val ab = Vector3d(kb.position).sub(ka.position)
        val sA = if (ab.dot(ka.rotation.transform(Vector3d(0.0, 1.0, 0.0))) >= 0.0) 1.0 else -1.0
        val sB = if (ab.dot(kb.rotation.transform(Vector3d(0.0, 1.0, 0.0))) <= 0.0) 1.0 else -1.0
        val barB = kb.rotation.transform(Vector3d(0.0, 0.0, 1.0))
        val sZ = if (barB.dot(ka.rotation.transform(Vector3d(1.0, 0.0, 0.0))) >= 0.0) 1.0 else -1.0
        val lateral = (LATERAL_PX * PX).toFloat()
        val twist = Math.toRadians(TWIST_DEGREES).toFloat()
        val swing = Math.toRadians(SWING_DEGREES).toFloat()
        return VSD6Joint(
            shipId0 = a,
            pose0 = VSJointPose(Vector3d(0.0, sA * contact, 0.0), frame(Vector3d(0.0, sA, 0.0), Vector3d(1.0, 0.0, 0.0))),
            shipId1 = b,
            pose1 = VSJointPose(Vector3d(0.0, sB * contact, 0.0), frame(Vector3d(0.0, -sB, 0.0), Vector3d(0.0, 0.0, sZ))),
            maxForceTorque = null,
            motions = motions(LINK_MOTIONS),
            linearLimits = EnumMap<D6Axis, VSD6Joint.LinearLimitPair>(D6Axis::class.java).apply {
                put(D6Axis.X, hard(-(GreatChainLinkMeasure.maxPitch - minPitch), 0.0))
                put(D6Axis.Y, hard(-lateral.toDouble(), lateral.toDouble()))
                put(D6Axis.Z, hard(-lateral.toDouble(), lateral.toDouble()))
            },
            twistLimit = VSD6Joint.AngularLimitPair(-twist, twist, restitution = 0f),
            swingLimit = VSD6Joint.LimitCone(swing, swing, restitution = 0f),
            drives = frictionDrives(),
        )
    }

    /**
     * The end bar's centre may sit anywhere in the staple hole, as the anchor safety reach assumes. The staple body's
     * axes are (normal, out, across), so the limit box is in staple axes; turns stay free.
     */
    private fun stapleJoint(
        physLevel: VsiPhysLevel, anchor: GreatChainAnchorRef?, staple: Long, ks: BodyKinematics, link: Long, kl: BodyKinematics,
    ): VSD6Joint? {
        val hook = GreatChainStaples.stapleIn(physLevel.dimension, anchor ?: return null)?.hookLocal ?: return null
        val hookWorld = ks.rotation.transform(Vector3d(hook)).add(ks.position)
        val toHook = hookWorld.sub(kl.position)
        val s = if (toHook.dot(kl.rotation.transform(Vector3d(0.0, 1.0, 0.0))) >= 0.0) 1.0 else -1.0
        val m = GreatChainLinkMeasure
        val st = GreatChainStapleMeasure
        val top = st.loopCuboids[0]
        val alongNormal = linkHoleHalfWidth - (top[3] - top[0]) / 2.0 * PX
        return VSD6Joint(
            shipId0 = staple,
            pose0 = VSJointPose(Vector3d(hook), Quaterniond()),
            shipId1 = link,
            pose1 = VSJointPose(Vector3d(0.0, s * m.barToCentre, 0.0), Quaterniond()),
            maxForceTorque = null,
            motions = motions(STAPLE_MOTIONS),
            linearLimits = EnumMap<D6Axis, VSD6Joint.LinearLimitPair>(D6Axis::class.java).apply {
                put(D6Axis.X, symmetric(alongNormal))
                put(D6Axis.Y, symmetric(st.holeHalfOut - m.barThickness / 2.0))
                put(D6Axis.Z, symmetric(st.holeHalfAcross - m.barThickness / 2.0))
            },
        )
    }

    /** Inner face of a link's side bar from its centre line: the half width of the hole. */
    private val linkHoleHalfWidth: Double by lazy { GREAT_CHAIN_LINK.boxes.maxBy { it.hy }.let { abs(it.cz) - it.hz } }

    private fun frame(x: Vector3dc, y: Vector3dc): Quaterniond =
        Quaterniond().setFromNormalized(Matrix3d(x, y, Vector3d(x).cross(y))).normalize()

    private fun hard(lower: Double, upper: Double) = VSD6Joint.LinearLimitPair(lower.toFloat(), upper.toFloat(), restitution = 0f)

    private fun symmetric(half: Double) = max(0.0, half).let { hard(-it, it) }

    private fun motions(table: Map<D6Axis, D6Motion>) = EnumMap<D6Axis, D6Motion>(D6Axis::class.java).apply { putAll(table) }

    private val LINK_MOTIONS = mapOf(
        D6Axis.X to D6Motion.LIMITED, D6Axis.Y to D6Motion.LIMITED, D6Axis.Z to D6Motion.LIMITED,
        D6Axis.TWIST to D6Motion.LIMITED, D6Axis.SWING1 to D6Motion.LIMITED, D6Axis.SWING2 to D6Motion.LIMITED,
    )

    private val STAPLE_MOTIONS = mapOf(
        D6Axis.X to D6Motion.LIMITED, D6Axis.Y to D6Motion.LIMITED, D6Axis.Z to D6Motion.LIMITED,
        D6Axis.TWIST to D6Motion.FREE, D6Axis.SWING1 to D6Motion.FREE, D6Axis.SWING2 to D6Motion.FREE,
    )

    /** Zero-stiffness drives toward zero relative speed, capped: a constant-force stand-in for contact friction. */
    private fun frictionDrives() = EnumMap<D6Drive, VSD6Joint.D6JointDrive>(D6Drive::class.java).apply {
        val force = frictionForce.toFloat()
        val linear = VSD6Joint.D6JointDrive(0f, (frictionForce / SLIP_SPEED).toFloat(), force)
        put(D6Drive.X, linear)
        put(D6Drive.Y, linear)
        put(D6Drive.Z, linear)
        put(D6Drive.SLERP, VSD6Joint.D6JointDrive(0f, (frictionTorque / SLIP_SPIN).toFloat(), frictionTorque.toFloat()))
    }
}
