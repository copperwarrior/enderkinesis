package org.shipwrights.enderkinesis.worldgen

import net.minecraft.util.RandomSource
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class CrepusculiteTearShapeTest {

    private val seeds = longArrayOf(1L, 7L, 42L, 1234L, 98765L, -3L)

    private fun forEachTear(check: (LeaningTear, Long, TearStructure) -> Unit) {
        for (variant in LeaningTear.entries) for (seed in seeds) {
            val random = RandomSource.create(seed)
            val tear = buildLeaningTear(variant, random.nextDouble() * 2 * Math.PI, random)
            check(variant, seed, tear)
        }
    }

    private fun TearStructure.count(kind: Byte): Int = cells.count { it == kind }

    @Test
    fun `every block links to the lattice by whole faces`() = forEachTear { v, seed, tear ->
        val seen = BooleanArray(tear.cells.size)
        val queue = IntArray(tear.cells.size)
        var head = 0
        var tail = 0
        val start = tearIndex(tear.lattice.x, tear.lattice.y, tear.lattice.z)
        seen[start] = true
        queue[tail++] = start
        while (head < tail) {
            val i = queue[head++]
            val x = i % TEAR_GRID
            val z = (i / TEAR_GRID) % TEAR_GRID
            val y = i / (TEAR_GRID * TEAR_GRID)
            for ((dx, dy, dz) in FACE_STEPS) {
                val nx = x + dx
                val ny = y + dy
                val nz = z + dz
                if (tear[nx, ny, nz] == TEAR_AIR) continue
                val n = tearIndex(nx, ny, nz)
                if (!seen[n]) {
                    seen[n] = true
                    queue[tail++] = n
                }
            }
        }
        val solid = tear.cells.count { it != TEAR_AIR }
        assertEquals(solid, tail, "$v seed $seed")
        assertTrue(solid > 200, "$v seed $seed is too small: $solid")
    }

    @Test
    fun `the tear stays inside the chunks a feature may write`() = forEachTear { v, seed, tear ->
        var reach = 0
        for (i in tear.cells.indices) {
            if (tear.cells[i] == TEAR_AIR && !tear.hollow[i]) continue
            reach = maxOf(reach, kotlin.math.abs(i % TEAR_GRID - tear.anchor.x))
            reach = maxOf(reach, kotlin.math.abs((i / TEAR_GRID) % TEAR_GRID - tear.anchor.z))
        }
        assertEquals(reach, tear.reach, "$v seed $seed")
        assertTrue(reach < 16, "$v seed $seed reaches $reach")
    }

    private companion object {
        const val YAW_STEPS = 720
        // VS2 vs_mass/building/stone/endstone.json; end stone is not in our mass datapack.
        const val END_STONE_MASS = 1000.0
        const val END_MIN_Y = 0
        const val END_MAX_Y = 256
        val FACE_STEPS = listOf(
            Triple(1, 0, 0), Triple(-1, 0, 0), Triple(0, 1, 0),
            Triple(0, -1, 0), Triple(0, 0, 1), Triple(0, 0, -1),
        )
    }
}
