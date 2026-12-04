package org.shipwrights.enderkinesis.physics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.Test

class ConcretionRepulsionTest {

    private val g = 9.81
    private val r = CONCRETION_REPEL_RANGE

    @Test
    fun `the falloff is 1 at touch, 0 at range, and falls smoothly`() {
        assertEquals(1.0, concretionRepelFalloff(0.0, r))
        assertEquals(1.0, concretionRepelFalloff(-3.0, r))
        assertEquals(0.25, concretionRepelFalloff(r / 2, r), 1e-12)
        assertEquals(0.0, concretionRepelFalloff(r, r))
        assertEquals(0.0, concretionRepelFalloff(2 * r, r))
        // Zero slope at the range: one step inside is second order small.
        assertTrue(concretionRepelFalloff(r - 0.01, r) < 1e-7)
        var last = 1.0
        for (i in 1..100) {
            val f = concretionRepelFalloff(r * i / 100.0, r)
            assertTrue(f <= last)
            last = f
        }
    }

    @Test
    fun `the gap is between box surfaces in plan`() {
        assertEquals(0.0, aabbHorizontalGap(0.0, 10.0, 0.0, 10.0, 5.0, 15.0, 5.0, 15.0))
        assertEquals(4.0, aabbHorizontalGap(0.0, 10.0, 0.0, 10.0, 14.0, 20.0, 2.0, 8.0))
        assertEquals(4.0, aabbHorizontalGap(14.0, 20.0, 2.0, 8.0, 0.0, 10.0, 0.0, 10.0))
        assertEquals(5.0, aabbHorizontalGap(0.0, 1.0, 0.0, 1.0, 4.0, 5.0, 5.0, 6.0))
    }

    @Test
    fun `the push uses the lighter held weight and needs lift on both ships`() {
        assertEquals(CONCRETION_REPEL_STRENGTH * 30e3 * g, concretionRepelForce(0.0, 30e3, 100e3, g), 1e-6)
        assertEquals(0.0, concretionRepelForce(0.0, 0.0, 1000e3, g))
        assertEquals(0.0, concretionRepelForce(r, 300e3, 300e3, g))
    }

    @Test
    fun `no pair pushes harder than the cap`() {
        assertEquals(CONCRETION_REPEL_MAX_FORCE, concretionRepelForce(0.0, 5000e3, 5000e3, g))
    }

    @Test
    fun `a pair gets equal and opposite pushes along the centre line`() {
        val pushX = DoubleArray(2)
        val pushZ = DoubleArray(2)
        ConcretionRepulsion().solve(
            2, doubleArrayOf(0.0, 30.0), doubleArrayOf(10.0, 40.0), doubleArrayOf(0.0, 30.0), doubleArrayOf(10.0, 40.0),
            doubleArrayOf(300e3, 1000e3), g, pushX, pushZ,
        )
        assertEquals(0.0, pushX[0] + pushX[1], 1e-6)
        assertEquals(0.0, pushZ[0] + pushZ[1], 1e-6)
        assertTrue(pushX[0] < 0.0 && pushZ[0] < 0.0)
        assertEquals(pushX[0], pushZ[0], 1e-6)
        val gap = aabbHorizontalGap(0.0, 10.0, 0.0, 10.0, 30.0, 40.0, 30.0, 40.0)
        assertEquals(concretionRepelForce(gap, 300e3, 1000e3, g), Math.hypot(pushX[0], pushZ[0]), 1e-6)
    }

    @Test
    fun `many ships in a row still conserve momentum, and far ships get nothing`() {
        val n = 20
        val minX = DoubleArray(n) { it * 12.0 }
        val maxX = DoubleArray(n) { it * 12.0 + 8.0 }
        val minZ = DoubleArray(n) { (it % 3) * 5.0 }
        val maxZ = DoubleArray(n) { (it % 3) * 5.0 + 8.0 }
        // Light ships: an end ship's one-sided sum stays far under the ship cap, which does not keep momentum.
        val held = DoubleArray(n) { 1e3 + it * 100.0 }
        val pushX = DoubleArray(n)
        val pushZ = DoubleArray(n)
        ConcretionRepulsion().solve(n, minX, maxX, minZ, maxZ, held, g, pushX, pushZ)
        assertEquals(0.0, pushX.sum(), 1e-3)
        assertEquals(0.0, pushZ.sum(), 1e-3)
        assertTrue(pushX[0] < 0.0 && pushX[n - 1] > 0.0)

        val far = DoubleArray(2)
        val farZ = DoubleArray(2)
        ConcretionRepulsion().solve(
            2, doubleArrayOf(0.0, 10.0 + r), doubleArrayOf(10.0, 20.0 + r), doubleArrayOf(0.0, 0.0), doubleArrayOf(10.0, 10.0),
            doubleArrayOf(300e3, 300e3), g, far, farZ,
        )
        assertEquals(0.0, far[0])
        assertEquals(0.0, far[1])
    }

    @Test
    fun `a chained group gets no push inside it`() {
        val pushX = DoubleArray(2)
        ConcretionRepulsion().solve(
            2, doubleArrayOf(0.0, 20.0), doubleArrayOf(10.0, 30.0), doubleArrayOf(0.0, 0.0), doubleArrayOf(10.0, 10.0),
            doubleArrayOf(30e3, 30e3), g, pushX, DoubleArray(2), intArrayOf(0, 0),
        )
        assertEquals(0.0, pushX[0])
        assertEquals(0.0, pushX[1])
    }

    @Test
    fun `a chained group drifts as one, so its chain carries no push`() {
        val minX = doubleArrayOf(0.0, 20.0, 40.0)
        val maxX = doubleArrayOf(10.0, 30.0, 50.0)
        val minZ = doubleArrayOf(0.0, 0.0, 0.0)
        val maxZ = doubleArrayOf(10.0, 10.0, 10.0)
        val held = doubleArrayOf(20e3, 60e3, 30e3)
        val pushX = DoubleArray(3)
        ConcretionRepulsion().solve(3, minX, maxX, minZ, maxZ, held, g, pushX, DoubleArray(3), intArrayOf(0, 0, 2))
        assertEquals(0.0, pushX.sum(), 1e-6)
        // The same push for each kilogram in the group: no relative drift between the chained ships.
        assertEquals(pushX[0] / held[0], pushX[1] / held[1], 1e-12)
        assertTrue(pushX[0] < 0.0 && pushX[2] > 0.0)
    }

    @Test
    fun `no ship gets more than the cap, alone or in a group`() {
        val minX = doubleArrayOf(0.0, 12.0, 24.0, 36.0)
        val maxX = doubleArrayOf(10.0, 22.0, 34.0, 46.0)
        val minZ = DoubleArray(4)
        val maxZ = DoubleArray(4) { 10.0 }
        val held = doubleArrayOf(1000e3, 3000e3, 5000e3, 5000e3)
        val pushX = DoubleArray(4)
        val pushZ = DoubleArray(4)
        ConcretionRepulsion().solve(4, minX, maxX, minZ, maxZ, held, g, pushX, pushZ, intArrayOf(0, 0, 2, 3))
        for (i in 0 until 4) assertTrue(Math.hypot(pushX[i], pushZ[i]) <= CONCRETION_REPEL_MAX_FORCE + 1e-6)
        // The heaviest group member is at the cap, and the shares keep the group's push for each kilogram the same.
        assertEquals(CONCRETION_REPEL_MAX_FORCE, Math.abs(pushX[1]), 1e-6)
        assertEquals(pushX[0] / held[0], pushX[1] / held[1], 1e-12)
    }

    @Test
    fun `a group index outside the ships is refused`() {
        assertThrows<IllegalArgumentException> {
            ConcretionRepulsion().solve(
                1, DoubleArray(1), DoubleArray(1), DoubleArray(1), DoubleArray(1), DoubleArray(1), g,
                DoubleArray(1), DoubleArray(1), intArrayOf(3),
            )
        }
    }
}
