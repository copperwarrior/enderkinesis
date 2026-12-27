package org.shipwrights.enderkinesis.physics

import org.joml.Matrix4d
import org.joml.Quaterniond
import org.joml.Vector3d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class DeckFrameTest {

    private fun shipToWorld(position: Vector3d, rotation: Quaterniond, shipyardOrigin: Vector3d): Matrix4d =
        Matrix4d().translation(position).rotate(rotation).translate(-shipyardOrigin.x, -shipyardOrigin.y, -shipyardOrigin.z)

    private fun assertVec(expected: Vector3d, actual: Vector3d, eps: Double = 1.0e-9) {
        assertEquals(expected.x, actual.x, eps, "x of $actual")
        assertEquals(expected.y, actual.y, eps, "y of $actual")
        assertEquals(expected.z, actual.z, eps, "z of $actual")
    }

    @Test
    fun `a point fixed to the deck follows the deck's move and turn`() {
        val origin = Vector3d(1.2e7, 64.0, 1.2e7)
        val thenRot = Quaterniond().rotationXYZ(0.05, 0.3, -0.02)
        val nowRot = Quaterniond().rotationXYZ(0.08, 0.45, 0.01)
        val then = shipToWorld(Vector3d(100.0, 70.0, -40.0), thenRot, origin)
        val now = shipToWorld(Vector3d(101.5, 69.6, -39.2), nowRot, origin)
        val deckPoint = Vector3d(origin).add(3.0, 1.0, -2.0)
        val worldThen = then.transformPosition(Vector3d(deckPoint))
        val delta = deckMotion(now, Matrix4d(then).invert(), Matrix4d())
        assertVec(now.transformPosition(Vector3d(deckPoint)), delta.transformPosition(worldThen), 1.0e-6)
    }

    @Test
    fun `a heading turned by the deck yaw step matches the deck's turn`() {
        // Body pose is rotationY(-yaw) (MC yaw, degrees); the deck turn about +Y must give the same pose.
        val yaw = 37.0
        val turn = Quaterniond().rotationY(0.03)
        val spun = Quaterniond(turn).mul(Quaterniond().rotationY(-Math.toRadians(yaw)))
        val step = deckTwistYawDegrees(turn, Vector3d(0.0, 1.0, 0.0)).toDouble()
        val stepped = Quaterniond().rotationY(-Math.toRadians(yaw + step))
        assertEquals(1.0, Math.abs(spun.dot(stepped)), 1.0e-9)
    }
}
