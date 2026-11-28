package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.doubles.shouldBeLessThan
import org.joml.Matrix3f
import org.joml.Quaternionf
import org.joml.Vector3f
import org.junit.jupiter.api.Test

class VoidDrakeRollTest {

    @Test
    fun `a roll turns the part about its own long axis and keeps that axis`() {
        val x = 0.6f
        val y = -0.4f
        val z = 0.3f
        val roll = 2.5f
        val out = VoidDrakeAim.rollEuler(x, y, z, roll, Matrix3f(), Vector3f())
        val rolled = Quaternionf().rotationZYX(out.z, out.y, out.x)
        val expect = Quaternionf().rotationZYX(z, y, x).rotateZ(roll)
        // The long axis (model -Z, the snout) points the same way.
        val axis = rolled.transform(Vector3f(0f, 0f, -1f))
        val before = Quaternionf().rotationZYX(z, y, x).transform(Vector3f(0f, 0f, -1f))
        axis.distance(before).toDouble() shouldBeLessThan 1.0e-4
        // The underside (+Y) turns with the roll.
        rolled.transform(Vector3f(0f, 1f, 0f)).distance(expect.transform(Vector3f(0f, 1f, 0f))).toDouble() shouldBeLessThan 1.0e-4
    }
}
