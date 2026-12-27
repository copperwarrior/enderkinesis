package org.shipwrights.enderkinesis.worldgen.fragment

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GridSectionsTest {

    @Test
    fun `the sections cover each cell of the box once, also at negative coordinates`() {
        val minX = -20
        val minY = -7
        val minZ = 30
        val grid = FragmentGrid(37, 41, 19)
        val sections = GridSections(minX, minY, minZ, grid.sizeX, grid.sizeY, grid.sizeZ)
        val hits = IntArray(grid.cells.size)
        for (i in 0 until sections.count) {
            assertTrue(sections.firstX(i) <= sections.lastX(i))
            assertTrue(sections.lastX(i) - sections.firstX(i) < 16)
            for (y in sections.firstY(i)..sections.lastY(i)) for (z in sections.firstZ(i)..sections.lastZ(i)) {
                for (x in sections.firstX(i)..sections.lastX(i)) {
                    assertEquals(x shr 4, sections.sectionX(i))
                    assertEquals(y shr 4, sections.sectionY(i))
                    assertEquals(z shr 4, sections.sectionZ(i))
                    hits[grid.index(x - minX, y - minY, z - minZ)]++
                }
            }
        }
        assertTrue(hits.all { it == 1 })
    }
}
