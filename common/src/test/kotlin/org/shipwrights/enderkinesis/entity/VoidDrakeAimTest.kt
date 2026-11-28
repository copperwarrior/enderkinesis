package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.shouldBe
import org.joml.Quaternionf
import org.joml.Vector3d
import org.joml.Vector3f
import org.junit.jupiter.api.Test

class VoidDrakeAimTest {

    @Test
    fun `a target on the drake's left picks the bite that turns left`() {
        // Facing south (yaw 0), east (+X) is the drake's left.
        val side = VoidDrakeAim.leftOffset(0f, 1.0, 0.0)
        side shouldBeGreaterThan 0.0
        VoidDrakeAim.pickBite(side, flying = true) shouldBe VoidDrakeAction.FLYING_BITE_RIGHT
        VoidDrakeAim.pickBite(side, flying = false) shouldBe VoidDrakeAction.SITTING_BITE_RIGHT
    }

    @Test
    fun `a target on the drake's right picks the bite that turns right`() {
        // Facing west (yaw 90), north (-Z) is the drake's right.
        val side = VoidDrakeAim.leftOffset(90f, 0.0, -1.0)
        side shouldBeLessThan 0.0
        VoidDrakeAim.pickBite(side, flying = true) shouldBe VoidDrakeAction.FLYING_BITE_LEFT
        VoidDrakeAim.pickBite(side, flying = false) shouldBe VoidDrakeAction.SITTING_BITE_LEFT
    }

    @Test
    fun `the inner eye of a south-facing drake is in front of it`() {
        val mouth = VoidDrakeAim().mouthWorld(0, 0.0, 0.0, 0.0, 0f, VoidDrakeAimAngles(), Vector3d())
        // The breath clip rolls the torso a little, so the eye sits a hair off the middle.
        mouth.x shouldBe (0.0 plusOrMinus 0.01)
        mouth.z shouldBeGreaterThan 0.4
        mouth.y shouldBeGreaterThan 0.5
    }

    @Test
    fun `aiming turns the head toward a target on the right and down toward a low one`() {
        val aim = VoidDrakeAim()
        val angles = VoidDrakeAimAngles()
        // South-facing drake; west (-X) is its right.
        aim.solve(0, 0.0, 0.0, 0.0, 0f, -4.0, 1.0, 4.0, angles)
        angles.neckYaw shouldBeGreaterThan 0.0
        angles.headYaw shouldBeGreaterThan 0.0
        aim.solve(0, 0.0, 0.0, 0.0, 0f, 0.0, -3.0, 4.0, angles)
        (angles.neckPitch + angles.headPitch) shouldBeGreaterThan 0.0
    }

    @Test
    fun `a target behind leaves yaw for the body to turn`() {
        val missing = VoidDrakeAim().solve(0, 0.0, 0.0, 0.0, 0f, 0.5, 1.0, -6.0, VoidDrakeAimAngles())
        Math.abs(missing) shouldBeGreaterThan 90.0
    }

    @Test
    fun `aiming moves the mouth toward the target`() {
        val aim = VoidDrakeAim()
        val angles = VoidDrakeAimAngles()
        val target = Vector3d(-3.0, 0.5, 3.0)
        val rest = aim.mouthWorld(0, 0.0, 0.0, 0.0, 0f, angles, Vector3d())
        aim.solve(0, 0.0, 0.0, 0.0, 0f, target.x, target.y, target.z, angles)
        val aimed = aim.mouthWorld(0, 0.0, 0.0, 0.0, 0f, angles, Vector3d())
        aimed.distance(target) shouldBeLessThan rest.distance(target)
    }

    @Test
    fun `the leak leaves both mouth corners outward, only while the mouth is open`() {
        val yawn = VoidDrakeAction.STANDING_YAWN.leakClip
        VoidDrakePoseData.cornerRow(yawn, 0) shouldBe -1
        val row = VoidDrakePoseData.cornerRow(yawn, YAWN_WIDE_TICK)
        (row >= 0) shouldBe true
        // Left corner (model +X) first and pointing out to +X, then the right corner pointing to -X.
        VoidDrakePoseData.corner(row, 0).toDouble() shouldBeGreaterThan 0.0
        VoidDrakePoseData.corner(row, 3).toDouble() shouldBeGreaterThan 0.0
        VoidDrakePoseData.corner(row, 6).toDouble() shouldBeLessThan 0.0
        VoidDrakePoseData.corner(row, 9).toDouble() shouldBeLessThan 0.0
        VoidDrakeAction.BREATH.leakClip shouldBe -1
    }

    @Test
    fun `the fast flight leaks from both corners all loop long`() {
        val clip = VoidDrakePoseData.FLYING_FAST_LEAK
        for (tick in 0 until VoidDrakePoseData.FLYING_FAST_TICKS) {
            val row = VoidDrakePoseData.cornerRow(clip, tick)
            (row >= 0) shouldBe true
            VoidDrakePoseData.corner(row, 3).toDouble() shouldBeGreaterThan 0.0
            VoidDrakePoseData.corner(row, 9).toDouble() shouldBeLessThan 0.0
        }
    }

    @Test
    fun `no flight turn leaves the model to world mapping as it is`() {
        val m = Vector3d(4.5, 9.4, -14.2)
        val plain = VoidDrakeAim.modelToWorld(m, 1.0, 2.0, 3.0, 30f, Vector3d())
        val turned = VoidDrakeAim.turnedModelToWorld(m, false, 1.0, 2.0, 3.0, 30f, Quaternionf(), 0.7, Vector3f(), Vector3d())
        turned.distance(plain) shouldBeLessThan 1.0e-5
        val d = Vector3d(0.9, -0.3, 0.1)
        val plainDir = VoidDrakeAim.modelDirToWorld(d, 30f, Vector3d())
        val turnedDir = VoidDrakeAim.turnedModelToWorld(d, true, 1.0, 2.0, 3.0, 30f, Quaternionf(), 0.7, Vector3f(), Vector3d())
        turnedDir.distance(plainDir) shouldBeLessThan 1.0e-5
    }

    @Test
    fun `a model direction turns with the body`() {
        // Model +X is the drake's left: east when it faces south.
        val d = VoidDrakeAim.modelDirToWorld(Vector3d(1.0, 0.0, 0.0), 0f, Vector3d())
        d.x shouldBe (1.0 plusOrMinus 1e-9)
        d.z shouldBe (0.0 plusOrMinus 1e-9)
    }

    @Test
    fun `the bite aim eases in to the snap, holds it, and eases out`() {
        val snap = VoidDrakeAction.FLYING_BITE_LEFT.snapTick
        VoidDrakeAim.biteEnvelope(0f, snap).toDouble() shouldBe (0.0 plusOrMinus 1e-6)
        VoidDrakeAim.biteEnvelope(snap.toFloat(), snap).toDouble() shouldBe (1.0 plusOrMinus 1e-6)
        VoidDrakeAim.biteEnvelope(snap + 8f, snap).toDouble() shouldBe (0.0 plusOrMinus 1e-6)
        VoidDrakeAim.biteEnvelope(snap / 2f, snap).toDouble() shouldBeGreaterThan 0.2
    }

    private companion object {
        const val YAWN_WIDE_TICK = 20
    }
}
