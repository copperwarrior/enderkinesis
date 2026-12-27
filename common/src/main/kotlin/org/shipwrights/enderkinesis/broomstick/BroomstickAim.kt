package org.shipwrights.enderkinesis.broomstick

import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** The horizontal unit direction of a Minecraft [yaw]: 0 is south (+z), 90 is west (-x). */
internal fun headingX(yaw: Float): Double = -sin(Math.toRadians(yaw.toDouble()))

internal fun headingZ(yaw: Float): Double = cos(Math.toRadians(yaw.toDouble()))

/** The horizontal length of a unit look vector with height [lookY]. */
internal fun levelPart(lookY: Double): Double = sqrt((1.0 - lookY * lookY).coerceAtLeast(0.0))

/**
 * How fast the broomstick turns to its side, positive to the left, for its unit [front]. A spin about the stick is a roll
 * and does not count: near vertical it is most of a yaw turn, and the bank would feed itself through it.
 */
internal fun sideTurn(front: Vector3dc, spin: Vector3dc): Double {
    val level = levelPart(front.y())
    return if (level < LEVEL_EPSILON) 0.0 else (spin.y() - front.y() * front.dot(spin)) / level
}

/**
 * The push along the unit vector ([x], [y], [z]) that cancels the part of [drag] against it, as an acceleration of at most
 * [limit]. It has no memory: a broomstick that a wall holds has no drag, so it gets no push.
 */
@Suppress("LongParameterList") // One direction, as plain values so the physics thread allocates nothing.
internal fun dragPush(drag: Vector3dc, mass: Double, x: Double, y: Double, z: Double, limit: Double): Double {
    val push = -(drag.x() * x + drag.y() * y + drag.z() * z) / mass
    // Also false for NaN.
    return if (push > 0.0) push.coerceAtMost(limit) else 0.0
}

private const val LEVEL_EPSILON = 1.0e-6

/** The steering law, for a broomstick whose front in ship axes is ([frontX], 0, [frontZ]). One thread only: it keeps scratch. */
internal class BroomstickSteering(private val frontX: Double, private val frontZ: Double) {

    /** The wanted axes in the world, after [aim]. */
    val front = Vector3d()
    val up = Vector3d()
    val right = Vector3d()

    private val worldBasis = Matrix3d()
    private val worldToShipAxes = Matrix3d(
        Vector3d(-frontZ, 0.0, frontX), Vector3d(0.0, 1.0, 0.0), Vector3d(frontX, 0.0, frontZ),
    ).transpose()
    private val target = Quaterniond()
    private val inverse = Quaterniond()
    private val error = Quaterniond()

    /** The present front of a ship with this [rotation], into [out]. */
    fun frontOf(rotation: Quaterniondc, out: Vector3d): Vector3d = rotation.transform(out.set(frontX, 0.0, frontZ))

    /**
     * Sets the wanted axes. The heading is separate from [lookY] because a vertical look has none. [sway] tips the nose up
     * and [bank] leans to the left, in radians.
     */
    @Suppress("LongParameterList") // One attitude, as plain values so the physics thread allocates nothing.
    fun aim(headingX: Double, headingZ: Double, lookY: Double, sway: Double, bank: Double) {
        val flat = levelPart(lookY)
        val c = cos(sway)
        val s = sin(sway)
        val y = lookY * c + flat * s
        // Negative when the sway tips the nose past vertical; the heading still holds.
        val level = flat * c - lookY * s
        front.set(headingX * level, y, headingZ * level)
        // From the heading, not from front × up: that has no direction at vertical.
        right.set(-headingZ, 0.0, headingX)
        up.set(-headingX * y, level, -headingZ * y)
        if (bank == 0.0) return
        val cb = cos(bank)
        val sb = sin(bank)
        val rx = right.x; val ry = right.y; val rz = right.z
        right.set(rx * cb + up.x * sb, ry * cb + up.y * sb, rz * cb + up.z * sb)
        up.set(up.x * cb - rx * sb, up.y * cb - ry * sb, up.z * cb - rz * sb)
    }

    /** The angular acceleration in the world from [rotation] and [spin] toward the wanted axes, into [out]. */
    fun turn(rotation: Quaterniondc, spin: Vector3dc, stiffness: Double, damping: Double, out: Vector3d): Vector3d {
        worldBasis.set(right, up, front)
        target.setFromNormalized(worldBasis.mul(worldToShipAxes))
        target.mul(rotation.invert(inverse), error).normalize()
        if (error.w < 0.0) error.set(-error.x, -error.y, -error.z, -error.w)
        return out.set(error.x * 2.0, error.y * 2.0, error.z * 2.0).mul(stiffness)
            .sub(spin.x() * damping, spin.y() * damping, spin.z() * damping)
    }
}
