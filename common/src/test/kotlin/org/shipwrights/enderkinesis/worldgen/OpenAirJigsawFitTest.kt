package org.shipwrights.enderkinesis.worldgen

import io.kotest.matchers.shouldBe
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.world.level.ChunkPos
import org.junit.jupiter.api.Test

class OpenAirJigsawFitTest {

    private fun hull(vararg cells: Triple<Int, Int, Int>): Long2ObjectOpenHashMap<IntArrayList> {
        val map = Long2ObjectOpenHashMap<IntArrayList>()
        for ((x, y, z) in cells) {
            val key = ChunkPos.asLong(x, z)
            (map.get(key) ?: IntArrayList().also { map.put(key, it) }).add(y)
        }
        return map
    }

    /** Terrain is solid at and below [top] in column (stoneX, stoneZ) only. */
    private fun island(stoneX: Int, stoneZ: Int, top: Int): (Int, Int) -> TerrainColumn = { x, z ->
        TerrainColumn { y -> !(x == stoneX && z == stoneZ && y <= top) }
    }

    private val ship = hull(Triple(0, 60, 0), Triple(0, 61, 0), Triple(1, 60, 0), Triple(-2, 62, 5))

    @Test
    fun `a hull in open void fits`() {
        hullFitsInAir(ship) { _, _ -> TerrainColumn { true } } shouldBe true
    }

    @Test
    fun `one hull cell in stone rejects the whole start`() {
        hullFitsInAir(ship, island(-2, 5, 62)) shouldBe false
    }

    @Test
    fun `stone below the hull in the same column fits`() {
        hullFitsInAir(ship, island(0, 0, 59)) shouldBe true
    }

    @Test
    fun `stone in a column the hull does not occupy fits`() {
        hullFitsInAir(ship, island(3, 3, 200)) shouldBe true
    }

    @Test
    fun `negative coordinates keep their own column`() {
        hullFitsInAir(hull(Triple(-1, 70, -1)), island(-1, -1, 70)) shouldBe false
        hullFitsInAir(hull(Triple(-1, 70, -1)), island(1, 1, 70)) shouldBe true
    }

    @Test
    fun `a footprint over the column cap does not spawn`() {
        val cells = Array(MAX_HULL_COLUMNS + 1) { Triple(it, 64, 0) }
        hullFitsInAir(hull(*cells)) { _, _ -> TerrainColumn { true } } shouldBe false
    }
}
