package org.shipwrights.enderkinesis.worldgen.fragment

import kotlin.math.hypot
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FragmentMathTest {

    @Test
    fun `every quarry is 10 to 25 million blocks out and clear of the VS2 shipyard band`() {
        val width = QUARRY_CHUNKS * 16.0
        for (seed in 0L until 200L) for (index in 0 until 8) {
            val c = quarryCorner(seed * 7919L, "minecraft:the_end", index)
            val x = c.chunkX * 16.0
            val z = c.chunkZ * 16.0
            val r = hypot(x, z)
            assertTrue(r >= QUARRY_MIN_RADIUS - 32.0 && r <= QUARRY_MAX_RADIUS + width + 32.0) { "radius $r" }
            assertTrue(z + width < SHIPYARD_MIN_BLOCK_Z) { "z $z enters the shipyard" }
            assertTrue(kotlin.math.abs(x) < 29_000_000 && kotlin.math.abs(z) < 29_000_000)
        }
    }

    @Test
    fun `a gap too wide for the spread gives fewer members, never a hang`() {
        assertEquals(1, clusterOffsets(9L, 7, 10, 0, 1000).size)
    }

    /** vs-core ShipTeleportDataImpl.createNewShipTransform, then shipyard [p] to world. */
    private fun vsTeleportWorld(newPos: Vector3dc, rot: Quaterniondc, newPosInShip: Vector3dc, oldPosInShip: Vector3dc, p: Vector3dc): Vector3d {
        val position = Vector3d(newPosInShip).sub(oldPosInShip).rotate(rot).add(newPos)
        return Vector3d(p).sub(newPosInShip).rotate(rot).add(position)
    }

    private val site = Vector3d(120.5, 90.5, -40.5)
    private val shipCentre = Vector3d(28_000_008.5, 70.5, 12_288_008.5)

    // The fill moved the COM below and aside of the surface-row centre.
    private val com = Vector3d(28_000_007.2, 66.1, 12_288_009.9)

    @Test
    fun `the corrected teleport puts the ship centre on the site`() {
        for (yawAngle in doubleArrayOf(0.0, 0.7, 2.4, -1.9)) {
            val yaw = Quaterniond().rotationY(yawAngle)
            val newPos = fragmentTeleportPos(site, shipCentre, com, yaw, Vector3d())
            assertTrue(vsTeleportWorld(newPos, yaw, shipCentre, com, shipCentre).distance(site) < 1e-6)
        }
    }
}
