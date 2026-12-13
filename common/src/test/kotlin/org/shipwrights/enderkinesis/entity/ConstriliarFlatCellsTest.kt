package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.shouldBe
import org.joml.primitives.AABBd
import org.junit.jupiter.api.Test

class ConstriliarFlatCellsTest {
    @Test
    fun `a cell keeps its flags until the next recentre`() {
        val cells = ConstriliarFlatCells()
        cells.recentre(100, -58, -20)
        val slot = cells.slot(120, -50, -40)
        cells.get(slot) shouldBe 0
        cells.put(slot, 7)
        cells.get(slot) shouldBe 7
        cells.recentre(100, -58, -20)
        cells.get(slot) shouldBe 0
    }

    @Test
    fun `cells outside the box have no slot`() {
        val cells = ConstriliarFlatCells()
        cells.recentre(0, 0, 0)
        cells.slot(-32, -16, -32) shouldBe 0
        cells.slot(31, 15, 31) shouldBe ConstriliarFlatCells.SIZE - 1
        cells.slot(32, 0, 0) shouldBe -1
        cells.slot(0, -17, 0) shouldBe -1
    }

    @Test
    fun `box gaps`() {
        val a = AABBd(0.0, 0.0, 0.0, 1.0, 1.0, 1.0)
        a.gapTo(AABBd(4.0, 0.0, 5.0, 5.0, 1.0, 6.0)) shouldBe 5.0
        a.gapTo(AABBd(0.5, 0.5, 0.5, 2.0, 2.0, 2.0)) shouldBe 0.0
        a.gapTo(1.0, 4.0, 0.5) shouldBe 3.0
    }
}
