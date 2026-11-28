package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.joml.Matrix4d
import org.joml.Quaterniond
import org.joml.Vector3d
import org.junit.jupiter.api.Test

class VoidDrakeBiteReachTest {

    /** The snout through the renderer's own stack: LivingEntityRenderer's turn, flip and lift, then ModelPart.translateAndRotate. */
    @Suppress("LongParameterList")
    private fun rendered(clip: Int, tick: Int, x: Double, y: Double, z: Double, yaw: Float, a: VoidDrakeAimAngles): Vector3d {
        val m = Matrix4d().translate(x, y, z).rotateY(Math.toRadians(180.0 - yaw)).scale(-1.0, -1.0, 1.0).translate(0.0, -1.501, 0.0)
        for (part in 0 until VoidDrakePoseData.AIM_CHAIN_PARTS) {
            fun c(i: Int) = VoidDrakePoseData.biteChain(clip, tick, part, i).toDouble()
            var rx = c(3)
            var ry = c(4)
            if (part == 3) { rx += a.neckPitch; ry += a.neckYaw }
            if (part == 4) { rx += a.headPitch; ry += a.headYaw }
            m.translate(c(0) / 16.0, c(1) / 16.0, c(2) / 16.0).rotate(Quaterniond().rotationZYX(c(5), ry, rx))
        }
        return m.transformPosition(Vector3d(0.0, 1.0 / 16.0, -13.0 / 16.0))
    }

    @Test
    fun `the solver's snout matches the renderer's transform stack`() {
        val aim = VoidDrakeAim()
        val a = VoidDrakeAimAngles().apply { neckYaw = 0.2; neckPitch = -0.1; headYaw = 0.3; headPitch = 0.2 }
        for (clip in 0 until 4) for (yaw in floatArrayOf(0f, 90f, -137f)) {
            val fk = aim.snoutWorld(clip, SNAP.toDouble(), 3.0, 64.0, -2.0, yaw, a, Vector3d())
            fk.distance(rendered(clip, SNAP, 3.0, 64.0, -2.0, yaw, a)) shouldBeLessThan 1.0e-6
        }
    }

    @Test
    fun `a known pose puts the snout where the bake script puts it`() {
        // Bite clip 0 at the snap tick, south-facing at the origin, no aim (bake.py FK of the same rows).
        val s = VoidDrakeAim().snoutWorld(0, SNAP.toDouble(), 0.0, 0.0, 0.0, 0f, VoidDrakeAimAngles(), Vector3d())
        s.x shouldBe (-0.4463 plusOrMinus 1e-3)
        s.y shouldBe (0.7120 plusOrMinus 1e-3)
        s.z shouldBe (1.2733 plusOrMinus 1e-3)
    }

    @Test
    fun `a fractional clip time lies between its ticks`() {
        val aim = VoidDrakeAim()
        val zero = VoidDrakeAimAngles()
        val a = aim.snoutWorld(2, 20.0, 0.0, 0.0, 0.0, 0f, zero, Vector3d())
        val b = aim.snoutWorld(2, 21.0, 0.0, 0.0, 0.0, 0f, zero, Vector3d())
        val mid = aim.snoutWorld(2, 20.5, 0.0, 0.0, 0.0, 0f, zero, Vector3d())
        mid.distance(a) shouldBeLessThan a.distance(b)
        mid.distance(b) shouldBeLessThan a.distance(b)
    }

    @Test
    fun `the reach puts the snout on a target above it and closes most of a side gap`() {
        val aim = VoidDrakeAim()
        val zero = VoidDrakeAimAngles()
        val yaw = 30f
        // The drake's left for this yaw: (cos, sin) of the yaw.
        val leftX = Math.cos(Math.toRadians(yaw.toDouble()))
        val leftZ = Math.sin(Math.toRadians(yaw.toDouble()))
        for (clip in 0 until 4) {
            val rest = aim.snoutWorld(clip, SNAP.toDouble(), 0.0, 0.0, 0.0, yaw, zero, Vector3d())
            val up = VoidDrakeAimAngles()
            aim.reach(clip, SNAP.toDouble(), 0.0, 0.0, 0.0, yaw, rest.x, rest.y + GAP, rest.z, up) shouldBeLessThan 0.01
            for (k in doubleArrayOf(GAP, -GAP)) {
                val t = Vector3d(rest.x + leftX * k, rest.y, rest.z + leftZ * k)
                val out = VoidDrakeAimAngles()
                val left = aim.reach(clip, SNAP.toDouble(), 0.0, 0.0, 0.0, yaw, t.x, t.y, t.z, out)
                left shouldBeLessThan GAP * 0.5
                aim.snoutWorld(clip, SNAP.toDouble(), 0.0, 0.0, 0.0, yaw, out, Vector3d()).distance(t) shouldBe (left plusOrMinus 1e-9)
            }
        }
    }

    @Test
    fun `the hover offset turns and moves with the ship`() {
        val target0 = Vector3d(10.0, 70.0, -4.0)
        val body0 = Vector3d(9.0, 69.2, -5.5)
        val start = Quaterniond().rotateY(Math.toRadians(20.0))
        val scratch = Vector3d()
        // Plan: the body's offset from the segment in ship axes, and the yaw against the ship's heading.
        val local = start.transformInverse(Vector3d(body0).sub(target0))
        val yawLocal = 35f - start.headingDeg(scratch)
        // The ship turns 50 degrees more about +Y and moves; the segment moves with it.
        val turn = Quaterniond().rotateY(Math.toRadians(50.0))
        val now = Quaterniond(turn).mul(start)
        val target1 = Vector3d(target0).add(3.0, -1.0, 2.0)
        val body1 = now.shipOffsetToWorld(target1, local, Vector3d())
        val expect = turn.transform(Vector3d(body0).sub(target0)).add(target1)
        body1.distance(expect) shouldBeLessThan 1.0e-9
        body1.distance(target1) shouldBe (body0.distance(target0) plusOrMinus 1e-9)
        val yaw = yawLocal + now.headingDeg(scratch)
        // Minecraft yaw grows clockwise from above; a +Y (anticlockwise) turn of 50 degrees takes 50 off.
        val off = ((yaw - 35f + 50f) % 360f + 540f) % 360f - 180f
        off.toDouble() shouldBe (0.0 plusOrMinus 1e-3)
    }

    @Test
    fun `a point on a turning ship moves with the spin as well as the drift`() {
        // Spin of 1 rad/s about +Y through the origin, drift (2, 0, 0): a point at +X moves toward -Z.
        val v = pointVelocity(Vector3d(2.0, 0.0, 0.0), Vector3d(0.0, 1.0, 0.0), Vector3d(), Vector3d(1.0, 0.0, 0.0), Vector3d())
        v.distance(Vector3d(2.0, 0.0, -1.0)) shouldBeLessThan 1.0e-12
        // The centre of mass only drifts.
        val c = pointVelocity(Vector3d(2.0, 0.0, 0.0), Vector3d(0.0, 1.0, 0.0), Vector3d(5.0, 1.0, 3.0), Vector3d(5.0, 1.0, 3.0), Vector3d())
        c.distance(Vector3d(2.0, 0.0, 0.0)) shouldBeLessThan 1.0e-12
    }

    private companion object {
        val SNAP = VoidDrakeAction.FLYING_BITE_LEFT.snapTick
        const val GAP = 0.15
    }
}
