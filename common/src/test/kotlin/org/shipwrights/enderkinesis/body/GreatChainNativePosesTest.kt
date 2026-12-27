package org.shipwrights.enderkinesis.body

import org.joml.Quaterniond
import org.joml.Vector3d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class GreatChainNativePosesTest {

    private val pitch = 17.0 / 16.0
    private val minPitch = 11.5 / 16.0
    private fun poses() = NativeLinkPoses(pitch, minPitch)

    /** [k] nodes straight down from the origin, one pitch apart. */
    private fun hanging(k: Int): DoubleArray = DoubleArray(k * 3) { if (it % 3 == 1) -(it / 3) * pitch else 0.0 }

    @Test
    fun `a long frame does not blow up`() {
        val k = 7
        val nodes = hanging(k)
        val p = poses()
        p.derive(nodes, k)
        for (i in 0 until k) nodes[i * 3] += 0.5 * i
        p.update(nodes, k, null, null, 5.0)
        for (i in 0 until p.count) {
            assertTrue(p.rollSpeedOf(i).isFinite())
            assertEquals(1.0, p.rotation(i, Quaterniond()).lengthSquared(), 1e-9)
        }
    }

    @Test
    fun `mining a link keeps each side that still has a link`() {
        // 9 nodes, 8 links.
        assertEquals(Pair(0..3, 4 until 9), nativeCutLink(9, 3))
        val (before, after) = nativeCutLink(9, 0)
        assertNull(before)
        assertEquals(1 until 9, after)
        assertEquals(Pair(0..7, null), nativeCutLink(9, 7))
        assertEquals(Pair(null, null), nativeCutLink(2, 0))
        assertThrows<IllegalArgumentException> { nativeCutLink(9, 8) }
    }

    @Test
    fun `a cut piece opens short gaps from its pinned end`() {
        // Nodes 0 and 1 overlap, 1 to 2 is a good gap, 2 and 3 are too close.
        val positions = doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, -1.0, 0.0, 0.0, -1.1, 0.0)
        val fromStart = nativePiecePath(positions, 0..3, 0.5, fromEnd = false)
        assertEquals(Vector3d(0.0, 0.0, 0.0), fromStart[0])
        for (i in 1 until 4) assertTrue(fromStart[i].distance(fromStart[i - 1]) >= 0.5 - 1e-12)
        val fromEnd = nativePiecePath(positions, 1..3, 0.5, fromEnd = true)
        assertEquals(3, fromEnd.size)
        assertEquals(Vector3d(0.0, -1.1, 0.0), fromEnd[2])
        for (i in 1 until 3) assertTrue(fromEnd[i].distance(fromEnd[i - 1]) >= 0.5 - 1e-12)
    }
}
