package org.shipwrights.enderkinesis.spell

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class GasCellsTest {

    /** Only the listed cells are open; everything else is solid. */
    private fun openOnly(vararg cells: Triple<Int, Int, Int>): CellTest {
        val set = cells.toSet()
        return CellTest { x, y, z -> Triple(x, y, z) in set }
    }

    private fun reached(walk: FaceWalk, count: Int): Set<Triple<Int, Int, Int>> =
        (0 until count).map { val c = walk.order[it]; Triple(walk.dx(c), walk.dy(c), walk.dz(c)) }.toSet()

    @Test
    fun `checkerboard of solid and air lets no gas cross`() {
        // (1,0,0) and (0,1,0) are solid; the two open cells touch only by an edge.
        val cells = openOnly(Triple(0, 0, 0), Triple(1, 1, 0))
        faceStepOpen(0, 0, 0, 1, 1, 0, cells) shouldBe false
        faceStepOpen(1, 1, 0, -1, -1, 0, cells) shouldBe false
        val walk = FaceWalk(4)
        reached(walk, walk.walk(0, 0, 0, 4, cells)) shouldBe setOf(Triple(0, 0, 0))
    }

    @Test
    fun `cells that touch only by a corner let no gas cross`() {
        // The other six cells of the 2x2x2 block are solid.
        val cells = openOnly(Triple(0, 0, 0), Triple(1, 1, 1))
        faceStepOpen(0, 0, 0, 1, 1, 1, cells) shouldBe false
        val walk = FaceWalk(4)
        reached(walk, walk.walk(0, 0, 0, 4, cells)) shouldBe setOf(Triple(0, 0, 0))
    }

    @Test
    fun `an L of solids that meet at an edge keeps the outside corner shut`() {
        // Solids (1,0,0) and (0,0,1) meet at an edge; the cell past that edge is (1,0,1).
        val cells = CellTest { x, y, z -> !(x == 1 && y == 0 && z == 0) && !(x == 0 && y == 0 && z == 1) && y == 0 && x in 0..1 && z in 0..1 }
        faceStepOpen(0, 0, 0, 1, 0, 1, cells) shouldBe false
        val walk = FaceWalk(4)
        reached(walk, walk.walk(0, 0, 0, 4, cells)) shouldBe setOf(Triple(0, 0, 0))
    }

    @Test
    fun `an open face lets gas cross`() {
        // (1,0,0) is open, so the diagonal cell is one face step past it.
        val cells = openOnly(Triple(0, 0, 0), Triple(1, 0, 0), Triple(1, 1, 0))
        faceStepOpen(0, 0, 0, 1, 1, 0, cells) shouldBe true
        faceStepOpen(0, 0, 0, 1, 0, 0, cells) shouldBe true
        val walk = FaceWalk(4)
        reached(walk, walk.walk(0, 0, 0, 4, cells)) shouldBe setOf(Triple(0, 0, 0), Triple(1, 0, 0), Triple(1, 1, 0))
    }

    @Test
    fun `a corner step crosses when one face path is open`() {
        val cells = openOnly(Triple(0, 0, 0), Triple(0, 1, 0), Triple(0, 1, 1), Triple(1, 1, 1))
        faceStepOpen(0, 0, 0, 1, 1, 1, cells) shouldBe true
    }

    @Test
    fun `the walk stays inside its radius and starts at its cell`() {
        val walk = FaceWalk(4)
        val count = walk.walk(10, 20, 30, 1, CellTest { _, _, _ -> true })
        count shouldBe 27
        walk.order[0].let { Triple(walk.dx(it), walk.dy(it), walk.dz(it)) } shouldBe Triple(0, 0, 0)
    }
}
