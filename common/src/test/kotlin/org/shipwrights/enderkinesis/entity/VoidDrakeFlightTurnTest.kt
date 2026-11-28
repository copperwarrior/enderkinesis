package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.doubles.shouldBeLessThan
import org.joml.Quaternionf
import org.joml.Vector3f
import org.junit.jupiter.api.Test

class VoidDrakeFlightTurnTest {

    /** The snout direction in the world: the renderer's turn by 180 - body yaw, then the flight turn, on -Z. */
    private fun snoutDir(turn: Quaternionf, bodyYaw: Float): Vector3f =
        Quaternionf().rotateY(Math.toRadians(180.0 - bodyYaw).toFloat()).mul(turn).transform(Vector3f(0f, 0f, -1f))

    @Test
    fun `level flight along the body yaw needs no turn`() {
        // Yaw 0 faces +Z.
        val turn = VoidDrakeAim.flightTurn(0.0, 0.0, 0.5, 0f, 1.0, Quaternionf())
        (1.0 - Math.abs(turn.w)) shouldBeLessThan 1.0e-6
    }

    @Test
    fun `the snout points along the velocity, climbing, diving and off to the side`() {
        val cases = arrayOf(
            floatArrayOf(0f, 0.3f, 0.3f, 0f),
            floatArrayOf(0.2f, -0.6f, 0.1f, -40f),
            floatArrayOf(-0.4f, 0.1f, 0.2f, 40f),
        )
        for (c in cases) {
            val turn = VoidDrakeAim.flightTurn(c[0].toDouble(), c[1].toDouble(), c[2].toDouble(), c[3], 1.0, Quaternionf())
            val want = Vector3f(c[0], c[1], c[2]).normalize()
            snoutDir(turn, c[3]).distance(want).toDouble() shouldBeLessThan 1.0e-4
        }
    }

    @Test
    fun `climbing lifts the snout and diving drops it`() {
        val up = snoutDir(VoidDrakeAim.flightTurn(0.0, 0.3, 0.3, 0f, 1.0, Quaternionf()), 0f)
        val down = snoutDir(VoidDrakeAim.flightTurn(0.0, -0.3, 0.3, 0f, 1.0, Quaternionf()), 0f)
        (-up.y.toDouble()) shouldBeLessThan 0.0
        down.y.toDouble() shouldBeLessThan 0.0
    }

    @Test
    fun `no speed or no weight leaves the body level`() {
        (1.0 - VoidDrakeAim.flightTurn(0.0, 0.0, 0.0, 10f, 1.0, Quaternionf()).w) shouldBeLessThan 1.0e-9
        (1.0 - VoidDrakeAim.flightTurn(0.3, -0.5, 0.1, 10f, 0.0, Quaternionf()).w) shouldBeLessThan 1.0e-9
    }

    @Test
    fun `with a rider the pitch stops at 15 degrees and the yaw does not change`() {
        val limit = VoidDrakeAim.CARRY_PITCH
        val dive = snoutDir(VoidDrakeAim.flightTurn(0.1, -1.0, 0.3, 20f, 1.0, Quaternionf(), limit), 20f)
        val climb = snoutDir(VoidDrakeAim.flightTurn(0.1, 1.0, 0.3, 20f, 1.0, Quaternionf(), limit), 20f)
        val free = snoutDir(VoidDrakeAim.flightTurn(0.1, -1.0, 0.3, 20f, 1.0, Quaternionf()), 20f)
        Math.abs(Math.asin(dive.y.toDouble()) + limit) shouldBeLessThan 1.0e-5
        Math.abs(Math.asin(climb.y.toDouble()) - limit) shouldBeLessThan 1.0e-5
        // The free dive is steeper than the limit.
        Math.asin(free.y.toDouble()) shouldBeLessThan -limit
        val heading = Math.atan2(dive.x.toDouble(), dive.z.toDouble())
        Math.abs(heading - Math.atan2(free.x.toDouble(), free.z.toDouble())) shouldBeLessThan 1.0e-5
    }

    @Test
    fun `a gentle climb under the limit is not changed by it`() {
        val limited = VoidDrakeAim.flightTurn(0.0, 0.1, 0.5, 0f, 1.0, Quaternionf(), VoidDrakeAim.CARRY_PITCH)
        val free = VoidDrakeAim.flightTurn(0.0, 0.1, 0.5, 0f, 1.0, Quaternionf())
        (1.0 - Math.abs(limited.dot(free))) shouldBeLessThan 1.0e-6
    }
}
