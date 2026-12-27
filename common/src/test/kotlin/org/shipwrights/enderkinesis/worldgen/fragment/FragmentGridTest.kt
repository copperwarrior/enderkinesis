package org.shipwrights.enderkinesis.worldgen.fragment

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class FragmentGridTest {

    private fun FragmentGrid.fill(kind: Byte, x0: Int, y0: Int, z0: Int, x1: Int, y1: Int, z1: Int) {
        for (y in y0..y1) for (z in z0..z1) for (x in x0..x1) cells[index(x, y, z)] = kind
    }

    @Test
    fun `a lake in a closed bowl keeps its water`() {
        val grid = FragmentGrid(5, 3, 5)
        grid.fill(CELL_SOLID, 0, 0, 0, 4, 1, 4)
        grid.fill(CELL_FLUID, 1, 1, 1, 3, 1, 3)
        assertEquals(0, grid.drainOpenFluids())
        assertEquals(CELL_FLUID, grid[2, 1, 2])
    }

    @Test
    fun `only the largest body stays`() {
        val grid = FragmentGrid(9, 3, 3)
        grid.fill(CELL_SOLID, 0, 0, 0, 4, 2, 2)
        grid.fill(CELL_SOLID, 7, 0, 0, 8, 0, 0)
        assertEquals(2, grid.keepLargestBody())
        assertEquals(CELL_EMPTY, grid[8, 0, 0])
        assertEquals(CELL_SOLID, grid[2, 1, 1])
    }

    @Test
    fun `the copy rule drops air and no-copy blocks and keeps the rest, infested ones included`() {
        assertEquals(CopyRule.DROP, copyRule(isAir = true, noCopy = false))
        assertEquals(CopyRule.DROP, copyRule(isAir = false, noCopy = true))
        assertEquals(CopyRule.KEEP, copyRule(isAir = false, noCopy = false))
    }

    @Test
    fun `the no-copy tag holds the loot and mob holders`() {
        val stream = javaClass.classLoader.getResourceAsStream("data/enderkinesis/tags/blocks/ygann_fragment_no_copy.json")
        val values = stream!!.reader().use { JsonParser.parseReader(it).asJsonObject }.getAsJsonArray("values").map { it.asString }.toSet()
        val required = listOf(
            "minecraft:spawner", "minecraft:chest", "minecraft:trapped_chest", "minecraft:barrel", "#minecraft:shulker_boxes",
            "minecraft:hopper", "minecraft:dispenser", "minecraft:dropper", "minecraft:decorated_pot",
            "minecraft:suspicious_sand", "minecraft:suspicious_gravel", "minecraft:beehive", "minecraft:bee_nest",
        )
        for (id in required) assertTrue(id in values) { "$id is missing" }
    }
}
