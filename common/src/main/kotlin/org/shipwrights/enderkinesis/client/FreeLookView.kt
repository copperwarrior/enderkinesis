package org.shipwrights.enderkinesis.client

import net.minecraft.util.Mth

/** The view of a free look: held at the press, and turned back to that view after the release. Angles in degrees. */
internal class FreeLookView {

    private enum class Phase { OFF, HELD, RETURNING }

    private var phase = Phase.OFF
    private var heldYaw = 0f
    private var heldPitch = 0f
    private var fromYaw = 0f
    private var fromPitch = 0f
    private var turnYaw = 0f
    private var releasedAt = 0L

    /** The view to show, after [advance]. */
    var yaw = 0f
        private set
    var pitch = 0f
        private set

    /** True while something else than the present view steers. */
    val holds: Boolean get() = phase != Phase.OFF

    val returning: Boolean get() = phase == Phase.RETURNING

    /** True when this starts a new hold. A press during the return goes on with the old one, so the flight does not swerve. */
    fun press(yaw: Float, pitch: Float): Boolean {
        val fresh = phase == Phase.OFF
        if (fresh) {
            heldYaw = yaw
            heldPitch = pitch
        }
        phase = Phase.HELD
        return fresh
    }

    /** Starts the return from the present view. Does nothing unless the key was held. */
    fun release(yaw: Float, pitch: Float, nanos: Long) {
        if (phase != Phase.HELD) return
        phase = Phase.RETURNING
        fromYaw = yaw
        fromPitch = pitch
        turnYaw = Mth.wrapDegrees(heldYaw - yaw)
        releasedAt = nanos
    }

    /** Sets [yaw] and [pitch] for this time of the return. True when the view is back, which ends the hold. */
    fun advance(nanos: Long): Boolean {
        val t = ((nanos - releasedAt).toFloat() / RETURN_NANOS).coerceIn(0f, 1f)
        val eased = t * t * (3f - 2f * t)
        yaw = fromYaw + turnYaw * eased
        pitch = Mth.lerp(eased, fromPitch, heldPitch)
        if (t < 1f) return false
        phase = Phase.OFF
        return true
    }

    fun clear() {
        phase = Phase.OFF
    }

    companion object {
        const val RETURN_NANOS = 200_000_000L
    }
}
