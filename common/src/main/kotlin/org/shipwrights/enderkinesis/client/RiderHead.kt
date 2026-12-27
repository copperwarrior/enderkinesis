package org.shipwrights.enderkinesis.client

import net.minecraft.util.Mth
import org.joml.Quaternionf
import org.joml.Vector3f
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * The head turn, in the model of a body that is tilted as a whole, that leaves the head as it would be with no tilt. It
 * keeps the roll too: with pitch and yaw alone the head would flip when the look crosses the line of the body.
 */
class RiderHead internal constructor() {

    /** The look relative to the body, as vanilla's net head yaw and pitch in degrees: for arms and other models. */
    var netYaw = 0f
        private set
    var pitch = 0f
        private set

    /** The same turn with its roll, as model part angles in radians. */
    var xRot = 0f
        private set
    var yRot = 0f
        private set
    var zRot = 0f
        private set

    private val turn = Quaternionf()
    private val body = Quaternionf()
    private val inverse = Quaternionf()
    private val axis = Vector3f()

    /** [tilt] is the world turn of the body, drawn with [bodyYaw]; the vanilla [headYaw] and [headPitch] are net of it. Degrees. */
    fun set(tilt: Quaternionf, bodyYaw: Float, headYaw: Float, headPitch: Float) {
        // As LivingEntityRenderer places the model: the body turn, then the (-1, -1, 1) flip, which is a half turn about z.
        body.rotationY(rad(180f - bodyYaw)).rotateZ(PI.toFloat())
        body.invert(inverse).mul(tilt.conjugate(turn)).mul(body)
        turn.set(inverse).rotateY(rad(headYaw)).rotateX(rad(headPitch))
        turn.transform(axis.set(0f, 0f, -1f))
        val flat = sqrt(axis.x * axis.x + axis.z * axis.z)
        // A look along the body has no yaw of its own.
        netYaw = if (flat < DEGENERATE) headYaw else deg(atan2(-axis.x, -axis.z))
        pitch = deg(asin(axis.y.coerceIn(-1f, 1f)))
        angles()
    }

    // JOML's own ZYX read-out has no case for a yaw of 90 degrees, where a side-saddle rider looks ahead.
    private fun angles() {
        turn.transform(axis.set(1f, 0f, 0f))
        val m00 = axis.x
        val m10 = axis.y
        val m20 = axis.z
        turn.transform(axis.set(0f, 1f, 0f))
        val m11 = axis.y
        val m21 = axis.z
        turn.transform(axis.set(0f, 0f, 1f))
        val flat = sqrt(m00 * m00 + m10 * m10)
        yRot = atan2(-m20, flat)
        if (flat < DEGENERATE) {
            xRot = atan2(-axis.y, m11)
            zRot = 0f
            return
        }
        xRot = atan2(m21, axis.z)
        zRot = atan2(m10, m00)
        // Of the two equal triples, the one with the smaller roll: it is vanilla's when there is no tilt.
        if (abs(zRot) > HALF_PI) {
            xRot = wrap(xRot + PI.toFloat())
            yRot = wrap(PI.toFloat() - yRot)
            zRot = wrap(zRot + PI.toFloat())
        }
    }

    private fun wrap(angle: Float): Float = if (angle > PI.toFloat()) angle - 2f * PI.toFloat() else angle

    private fun rad(degrees: Float): Float = degrees * (PI.toFloat() / 180f)

    private fun deg(radians: Float): Float = radians * (180f / PI.toFloat())

    private companion object {
        const val DEGENERATE = 1.0e-3f
        const val HALF_PI = (PI / 2.0).toFloat()
    }
}

/** Vanilla's limit for the head of a boat rider. */
private const val HEAD_LIMIT = 105f
/** The last degrees before straight back, where the head swings over to its other side. */
private const val HEAD_SWING = 25f

/** The drawn head yaw of a pilot, net of the body. In free look the pilot can look back; the neck does not turn that far. */
internal fun pilotHeadYaw(netYaw: Float): Float {
    val yaw = Mth.wrapDegrees(netYaw)
    val side = abs(yaw)
    if (side <= HEAD_LIMIT) return yaw
    return Math.copySign(HEAD_LIMIT * ((180f - side) / HEAD_SWING).coerceAtMost(1f), yaw)
}
