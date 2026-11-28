package org.shipwrights.enderkinesis.worldgen

import com.google.gson.JsonParser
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
    fun `every tear has exactly one lattice`() = forEachTear { v, seed, tear ->
        assertEquals(1, tear.count(TEAR_LATTICE), "$v seed $seed")
        assertEquals(TEAR_LATTICE, tear[tear.lattice.x, tear.lattice.y, tear.lattice.z], "$v seed $seed")
    }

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
    fun `at least one opening shows the lattice`() = forEachTear { v, seed, tear ->
        assertTrue(tear.openingsSeeingLattice() >= 1, "$v seed $seed")
    }

    @Test
    fun `accents are one lightstone and at most one crepusculite block`() = forEachTear { v, seed, tear ->
        assertEquals(1, tear.count(TEAR_LIGHT), "$v seed $seed")
        assertTrue(tear.count(TEAR_BLOCK) <= 1, "$v seed $seed")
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

    @Test
    fun `the placed height range keeps every tear inside the End build height`() {
        val stream = javaClass.classLoader.getResourceAsStream(
            "data/enderkinesis/worldgen/placed_feature/crepusculite_geode.json",
        )
        val height = stream!!.reader().use { JsonParser.parseReader(it).asJsonObject }
            .getAsJsonArray("placement").map { it.asJsonObject }
            .first { it["type"].asString == "minecraft:height_range" }["height"].asJsonObject
        val lowest = height["min_inclusive"].asJsonObject["absolute"].asInt
        val highest = height["max_inclusive"].asJsonObject["absolute"].asInt
        for (variant in LeaningTear.entries) for (step in 0 until YAW_STEPS) {
            val tear = buildLeaningTear(variant, step * 2 * Math.PI / YAW_STEPS, RandomSource.create(step.toLong()))
            for (i in tear.cells.indices) {
                if (tear.cells[i] == TEAR_AIR && !tear.hollow[i]) continue
                val y = i / (TEAR_GRID * TEAR_GRID) - tear.anchor.y
                assertTrue(lowest + y >= END_MIN_Y, "$variant yaw step $step goes below the End floor")
                assertTrue(highest + y < END_MAX_Y, "$variant yaw step $step goes above the build height")
            }
        }
    }

    @Test
    fun `the mass centre lies below the geometric centre`() {
        val stream = javaClass.classLoader.getResourceAsStream("data/enderkinesis/vs_mass/blocks.json")
        val masses = stream!!.reader().use { JsonParser.parseReader(it).asJsonArray }
            .map { it.asJsonObject }.associate { it["block"].asString to it["mass"].asDouble }
        fun mass(id: String) = requireNotNull(masses["enderkinesis:$id"]) { "no mass for $id" }
        val massOf = mapOf(
            TEAR_STONE to END_STONE_MASS,
            TEAR_ORE to mass("crepusculite_ore"),
            TEAR_BLOCK to mass("crepusculite_block"),
            TEAR_GLASS to mass("crepusculite_glass"),
            TEAR_LATTICE to mass("crepusculite_lattice"),
            TEAR_LIGHT to mass("crepusculite_lightstone"),
        )
        for (variant in LeaningTear.entries) for (seed in seeds) for (step in 0 until 8) {
            val tear = buildLeaningTear(variant, step * Math.PI / 4, RandomSource.create(seed))
            var weight = 0.0
            var weightedY = 0.0
            var count = 0
            var sumY = 0.0
            for (i in tear.cells.indices) {
                val c = tear.cells[i]
                if (c == TEAR_AIR) continue
                val y = i / (TEAR_GRID * TEAR_GRID) + 0.5
                val m = massOf.getValue(c)
                weight += m
                weightedY += m * y
                count++
                sumY += y
            }
            assertTrue(weightedY / weight < sumY / count, "$variant seed $seed yaw step $step is top-heavy")
        }
    }

    @Test
    fun `the same seed gives the same tear`() {
        val a = buildLeaningTear(LeaningTear.W7, 1.0, RandomSource.create(5L))
        val b = buildLeaningTear(LeaningTear.W7, 1.0, RandomSource.create(5L))
        assertTrue(a.cells.contentEquals(b.cells))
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
