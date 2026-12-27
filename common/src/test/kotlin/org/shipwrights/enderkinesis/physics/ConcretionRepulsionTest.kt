package org.shipwrights.enderkinesis.physics

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class ConcretionRepulsionTest {

    private val g = 9.81
    private val r = CONCRETION_REPEL_RANGE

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
}
