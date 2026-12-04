package org.shipwrights.enderkinesis.physics

import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Vector3d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConcretionLiftTest {

    private val stone = 2500.0
    private val cap = ConcretionLift.HELD_STONE_BLOCKS * stone
    private val g = 10.0

    @Test
    fun `one concretion holds a five-block cube of stone`() {
        assertEquals(125, ConcretionLift.HELD_STONE_BLOCKS)
        assertEquals(125 * stone, concretionHeldMass(125 * stone, cap))
        assertEquals(0.0, concretionSinkSpeed(125 * stone, cap, g, ConcretionLift.LINEAR_DRAG))
    }

    @Test
    fun `lift never passes the cap, so heavy ships sink`() {
        assertEquals(cap, concretionHeldMass(10 * cap, cap))
        assertTrue(concretionSinkSpeed(1.1 * cap, cap, g, ConcretionLift.LINEAR_DRAG) in 1.0..4.0)
        assertTrue(concretionSinkSpeed(2 * cap, cap, g, ConcretionLift.LINEAR_DRAG) > concretionSinkSpeed(1.5 * cap, cap, g, ConcretionLift.LINEAR_DRAG))
    }

    @Test
    fun `concretions add up`() {
        assertEquals(0.0, concretionSinkSpeed(2 * cap, 2 * cap, g, ConcretionLift.LINEAR_DRAG))
    }

    @Test
    fun `the capped law settles at the sink speed`() {
        // Net force on a falling ship: (held − m)·g − c·held·v; Euler steps at the 60 Hz physics rate.
        val mass = 1.5 * cap
        val held = concretionHeldMass(mass, cap)
        var v = 0.0
        repeat(60 * 60) { v += ((held - mass) * g - ConcretionLift.LINEAR_DRAG * held * v) / mass / 60.0 }
        assertEquals(-concretionSinkSpeed(mass, cap, g, ConcretionLift.LINEAR_DRAG), v, 1e-3)
    }

    @Test
    fun `no ship mass means no lift`() {
        assertEquals(0.0, concretionHeldMass(0.0, cap))
        assertEquals(Double.POSITIVE_INFINITY, concretionSinkSpeed(0.0, cap, g, ConcretionLift.LINEAR_DRAG))
    }

    @Test
    fun `an upright ship gets no righting torque`() {
        val torque = concretionRightingTorque(Quaterniond().rotateY(1.2), 2.0, 3.0e6, Vector3d())
        assertEquals(0.0, torque.length(), 1e-6)
    }

    @Test
    fun `a tilted ship is turned back to upright by lift times arm times sine of tilt`() {
        val tilt = Math.toRadians(10.0)
        val lift = 3.0e6
        val arm = 2.0
        // +Z roll tips the ship's up axis toward −X; the righting torque is −Z.
        val roll = concretionRightingTorque(Quaterniond().rotateZ(tilt), arm, lift, Vector3d())
        assertEquals(-lift * arm * kotlin.math.sin(tilt), roll.z, 1e-6)
        assertEquals(0.0, roll.x, 1e-6)
        assertEquals(0.0, roll.y, 1e-6)
        // +X pitch tips the up axis toward +Z; the righting torque is −X.
        val pitch = concretionRightingTorque(Quaterniond().rotateX(tilt), arm, lift, Vector3d())
        assertEquals(-lift * arm * kotlin.math.sin(tilt), pitch.x, 1e-6)
        assertEquals(0.0, pitch.z, 1e-6)
    }

    @Test
    fun `yaw does not change the righting torque size`() {
        val tilted = Quaterniond().rotateZ(0.2)
        val yawedThenTilted = Quaterniond().rotateY(0.9).rotateZ(0.2)
        val a = concretionRightingTorque(tilted, 2.0, 1.0e6, Vector3d())
        val b = concretionRightingTorque(yawedThenTilted, 2.0, 1.0e6, Vector3d())
        assertEquals(a.length(), b.length(), 1e-6)
        assertEquals(0.0, b.y, 1e-6)
    }

    @Test
    fun `the righting torque adds to the drag torque`() {
        val tilt = Quaterniond().rotateZ(0.3)
        val alone = concretionRightingTorque(tilt, 2.0, 1.0e6, Vector3d())
        val summed = concretionRightingTorque(tilt, 2.0, 1.0e6, Vector3d(5.0, 6.0, 7.0))
        assertEquals(alone.add(5.0, 6.0, 7.0).distance(summed), 0.0, 1e-6)
    }

    @Test
    fun `the arm is the gyration radius about the level axes`() {
        // Solid 6 x 3.5 x 6 box of 300 t: I_x = I_z = m (6² + 3.5²) / 12.
        val mass = 300e3
        val i = mass * (36.0 + 12.25) / 12.0
        val inertia = Matrix3d().scaling(i, mass * 72.0 / 12.0, i)
        assertEquals(kotlin.math.sqrt(48.25 / 12.0) * ConcretionLift.RIGHTING_ARM_GYRATIONS, concretionRightingArm(inertia, mass), 1e-9)
    }
}
