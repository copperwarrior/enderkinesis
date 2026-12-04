package org.shipwrights.enderkinesis.body

import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Vector3d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sqrt
import kotlin.random.Random

class MundaneConcretionShapeTest {

    private val unitCube = ClumpCube(0f, CLUMP_ANCHOR_Y_PX, 0f, 0f, 0f, 0f, 16f, 0f, 0, 0)
    private val turnedCube = ClumpCube(0f, CLUMP_ANCHOR_Y_PX, 0f, 0.7854f, 0f, 0.5236f, 16f, 0f, 0, 0)

    private fun boxPoint(b: ConcretionBox, u: Double, v: Double, w: Double, out: Vector3d): Vector3d =
        out.set(u * b.hx, v * b.hy, w * b.hz).let { b.axes.transform(it) }.add(b.cx, b.cy, b.cz)

    @Test
    fun `a full block cube has the analytic mass data`() {
        val props = concretionMassProperties(listOf(unitCube), 6.0)
        assertEquals(0.0, props.modelCentre.x(), 1e-12)
        assertEquals(0.0, props.modelCentre.y(), 1e-12)
        assertEquals(0.0, props.modelCentre.z(), 1e-12)
        // A cube of mass m and side 1: m / 6 about each axis, no products.
        assertEquals(1.0, props.inertia.m00(), 1e-9)
        assertEquals(1.0, props.inertia.m11(), 1e-9)
        assertEquals(1.0, props.inertia.m22(), 1e-9)
        assertEquals(0.0, props.inertia.m01(), 1e-12)
        assertEquals(0.0, props.inertia.m12(), 1e-12)
        assertEquals(sqrt(3.0) / 2.0, props.boundingRadius, 1e-12)
    }

    @Test
    fun `a turned cube has the same inertia about the centre, and the corner radius`() {
        // The inertia of a cube is the same about every axis, so a turn changes nothing.
        val props = concretionMassProperties(listOf(turnedCube), 6.0)
        assertEquals(1.0, props.inertia.m00(), 0.02)
        assertEquals(1.0, props.inertia.m11(), 0.02)
        assertEquals(1.0, props.inertia.m22(), 0.02)
        assertEquals(0.0, props.inertia.m01(), 0.02)
        // The sampled centre of mass is off by a hair, so the radius is too.
        assertEquals(sqrt(3.0) / 2.0, props.boundingRadius, 5e-3)
    }

    @Test
    fun `overlapping cubes count one time`() {
        val one = concretionMassProperties(listOf(unitCube), 10.0)
        val twice = concretionMassProperties(listOf(unitCube, unitCube), 10.0)
        assertEquals(one.inertia.m00(), twice.inertia.m00(), 1e-12)
        assertEquals(2, twice.boxes.size)
    }

    @Test
    fun `the lump has one box for each cube of the model table`() {
        assertEquals(MUNDANE_CLUMP_CUBES.size, CONCRETION.boxes.size)
        for ((cube, box) in MUNDANE_CLUMP_CUBES.zip(CONCRETION.boxes)) assertEquals(cube.sizePx / 32.0, box.hx, 1e-6)
    }

    @Test
    fun `the lump's mass data is symmetric and its radius is the farthest corner`() {
        val i = CONCRETION.inertia
        assertEquals(i.m01(), i.m10(), 0.0)
        assertEquals(i.m02(), i.m20(), 0.0)
        assertEquals(i.m12(), i.m21(), 0.0)
        assertTrue(i.m00() > 0.0 && i.m11() > 0.0 && i.m22() > 0.0)
        var far = 0.0
        val p = Vector3d()
        for (b in CONCRETION.boxes) for (k in 0..7) {
            far = maxOf(far, boxPoint(b, if (k and 1 == 0) -1.0 else 1.0, if (k and 2 == 0) -1.0 else 1.0, if (k and 4 == 0) -1.0 else 1.0, p).length())
        }
        assertEquals(far, CONCRETION.boundingRadius, 1e-12)
        assertTrue(CONCRETION.boundingRadius < 1.45, "the cell test assumes at most four cells on an axis")
    }

    @Test
    fun `the centre of mass lies inside the lump's box hull`() {
        val com = CONCRETION.modelCentre
        assertTrue(com.length() < CONCRETION.boundingRadius)
        // The body origin is the centre of mass, so some box must hold it or sit within a block of it.
        assertTrue(concretionDistance(0.0, 0.0, 0.0) < 0.5)
    }

    @Test
    fun `the cell test finds every cell that a box point lies in`() {
        val rng = Random(11)
        val turn = Matrix3d()
        val p = Vector3d()
        repeat(200) {
            val q = uniformRotation(rng.nextDouble(), rng.nextDouble(), rng.nextDouble(), Quaterniond())
            turn.set(q)
            val cx = rng.nextDouble(-2.0, 2.0)
            val cy = rng.nextDouble(-2.0, 2.0)
            val cz = rng.nextDouble(-2.0, 2.0)
            repeat(50) {
                val b = CONCRETION.boxes[rng.nextInt(CONCRETION.boxes.size)]
                boxPoint(b, rng.nextDouble(-1.0, 1.0), rng.nextDouble(-1.0, 1.0), rng.nextDouble(-1.0, 1.0), p)
                q.transform(p).add(cx, cy, cz)
                val x = floor(p.x).toInt()
                val y = floor(p.y).toInt()
                val z = floor(p.z).toInt()
                assertTrue(lumpOverlapsCell(cx, cy, cz, turn, x, y, z, 0.0), "missed cell $x $y $z")
            }
        }
    }

    @Test
    fun `the cell test skips cells beyond the bounding radius`() {
        val rng = Random(5)
        val turn = Matrix3d()
        repeat(200) {
            turn.set(uniformRotation(rng.nextDouble(), rng.nextDouble(), rng.nextDouble(), Quaterniond()))
            val far = CONCRETION.boundingRadius + 0.9
            assertFalse(lumpOverlapsCell(0.5 + far, 0.5, 0.5, turn, 0, 0, 0, 0.0))
            assertFalse(lumpOverlapsCell(0.5, 0.5 - far, 0.5, turn, 0, 0, 0, 0.0))
        }
    }

    @Test
    fun `a turned lump reaches a cell that the unturned lump does not`() {
        // Turning a box about its own axis moves its extreme faces, so some cell flips with the turn.
        val cube = Matrix3d()
        val turn = Matrix3d().set(Quaterniond().rotateX(PI / 2).rotateY(PI / 3))
        var flips = 0
        for (x in -3..3) for (y in -3..3) for (z in -3..3) {
            if (lumpOverlapsCell(0.5, 0.5, 0.5, cube, x, y, z, 0.0) != lumpOverlapsCell(0.5, 0.5, 0.5, turn, x, y, z, 0.0)) flips++
        }
        assertTrue(flips > 0)
    }

    @Test
    fun `the mining ray enters a box face and ends inside the lump`() {
        val p = Vector3d()
        val d = Vector3d()
        for (b in CONCRETION.boxes) {
            // From 3 blocks out along the box's own x axis, aimed at its centre.
            d.set(b.axes.m00(), b.axes.m01(), b.axes.m02())
            val ox = b.cx + 3.0 * d.x
            val oy = b.cy + 3.0 * d.y
            val oz = b.cz + 3.0 * d.z
            val t = concretionRayEnter(ox, oy, oz, -d.x, -d.y, -d.z)
            assertTrue(t >= 0.0 && t <= 3.0 - b.hx + 1e-9, "t $t")
            assertEquals(0.0, concretionDistance(ox - t * d.x, oy - t * d.y, oz - t * d.z), 1e-9)
            p.set(b.cx, b.cy, b.cz)
            assertEquals(0.0, concretionRayEnter(p.x, p.y, p.z, 1.0, 0.0, 0.0), 0.0)
        }
        assertEquals(-1.0, concretionRayEnter(5.0, 0.0, 0.0, 1.0, 0.0, 0.0), 0.0)
        assertEquals(-1.0, concretionRayEnter(5.0, 5.0, 0.0, -1.0, 0.0, 0.0), 0.0)
    }

    @Test
    fun `the mining reach is to the box surface`() {
        val b = CONCRETION.boxes[0]
        val out = 0.25
        val reach = concretionDistance(
            b.cx + b.axes.m00() * (b.hx + out), b.cy + b.axes.m01() * (b.hx + out), b.cz + b.axes.m02() * (b.hx + out),
        )
        assertTrue(reach <= out + 1e-9, "reach $reach")
        assertEquals(0.0, concretionDistance(b.cx, b.cy, b.cz), 0.0)
        assertTrue(concretionDistance(10.0 + b.cx, 0.0, 0.0) > 5.0)
    }

    @Test
    fun `an entity pushes an immovable lump with its own momentum`() {
        val out = Vector3d()
        entityPushImpulse(Vector3d(0.1, 0.0, 0.0), Vector3d(4.0, 0.0, 0.0), Vector3d(), 100.0, HEAVY, out)
        assertEquals(400.0, out.x, 1e-9)
        assertEquals(0.0, out.y, 0.0)
        entityPushImpulse(Vector3d(0.1, 0.0, 0.0), Vector3d(4.0, 0.0, 0.0), Vector3d(1.0, 0.0, 0.0), 100.0, HEAVY, out)
        assertEquals(300.0, out.x, 1e-9)
    }

    @Test
    fun `a push never speeds the lump past the cap or pulls it`() {
        val out = Vector3d()
        entityPushImpulse(Vector3d(0.0, 0.0, -1.0), Vector3d(0.0, 0.0, -20.0), Vector3d(), 100.0, HEAVY, out)
        assertEquals(-100.0 * CONCRETION_MAX_PUSH_SPEED, out.z, 1e-9)
        entityPushImpulse(Vector3d(1.0, 0.0, 0.0), Vector3d(4.0, 0.0, 0.0), Vector3d(6.0, 0.0, 0.0), 100.0, HEAVY, out)
        assertEquals(0.0, out.lengthSquared(), 0.0)
        entityPushImpulse(Vector3d(1.0, 0.0, 0.0), Vector3d(-4.0, 0.0, 0.0), Vector3d(), 100.0, HEAVY, out)
        assertEquals(0.0, out.lengthSquared(), 0.0)
        entityPushImpulse(Vector3d(), Vector3d(4.0, 0.0, 0.0), Vector3d(), 100.0, HEAVY, out)
        assertEquals(0.0, out.lengthSquared(), 0.0)
    }

    @Test
    fun `standing on a lump does not push it down`() {
        val out = Vector3d()
        entityPushImpulse(Vector3d(0.0, -0.08, 0.0), Vector3d(0.0, -1.6, 0.0), Vector3d(), 100.0, HEAVY, out)
        assertEquals(0.0, out.lengthSquared(), 0.0)
        entityPushImpulse(Vector3d(0.1, -0.08, 0.0), Vector3d(4.0, -1.6, 0.0), Vector3d(), 100.0, HEAVY, out)
        assertEquals(400.0, out.x, 1e-9)
        assertEquals(0.0, out.y, 0.0)
    }

    @Test
    fun `a hard landing or a rise pushes the lump vertically`() {
        val out = Vector3d()
        entityPushImpulse(Vector3d(0.0, -0.3, 0.0), Vector3d(0.0, -6.0, 0.0), Vector3d(), 100.0, HEAVY, out)
        assertEquals(-100.0 * CONCRETION_MAX_PUSH_SPEED, out.y, 1e-9)
        entityPushImpulse(Vector3d(0.0, -0.2, 0.0), Vector3d(0.0, -4.0, 0.0), Vector3d(), 100.0, HEAVY, out)
        assertEquals(-400.0, out.y, 1e-9)
        entityPushImpulse(Vector3d(0.0, 0.2, 0.0), Vector3d(0.0, 3.0, 0.0), Vector3d(), 100.0, HEAVY, out)
        assertEquals(300.0, out.y, 1e-9)
    }

    @Test
    fun `a diagonal push follows the full blocked direction`() {
        val out = Vector3d()
        entityPushImpulse(Vector3d(0.1, 0.1, 0.0), Vector3d(3.0, 3.0, 0.0), Vector3d(), 100.0, HEAVY, out)
        assertEquals(out.x, out.y, 1e-9)
        assertEquals(100.0 * 3.0 * Math.sqrt(2.0), out.length(), 1e-9)
    }

    @Test
    fun `a player barely moves a heavy lump`() {
        val out = Vector3d()
        entityPushImpulse(Vector3d(0.1, 0.0, 0.0), Vector3d(4.3, 0.0, 0.0), Vector3d(), 78.0, CONCRETION_MASS, out)
        val speed = out.x / CONCRETION_MASS
        assertTrue(speed > 0.0 && speed < 0.02) { "speed $speed" }
    }

    @Test
    fun `equal masses share the hit`() {
        val out = Vector3d()
        entityPushImpulse(Vector3d(0.1, 0.0, 0.0), Vector3d(4.0, 0.0, 0.0), Vector3d(), 100.0, 100.0, out)
        assertEquals(200.0, out.x, 1e-9)
    }

    private companion object {
        const val HEAVY = Double.POSITIVE_INFINITY
    }
}
