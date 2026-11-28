package org.shipwrights.enderkinesis.entity

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import org.joml.Vector3d
import org.junit.jupiter.api.Test

class VoidDrakeHoverOffsetTest {

    private fun offsets(start: Int): List<Vector3d> = (0 until HOVER_SPOTS).map { hoverOffset(it, start, Vector3d()) }

    @Test
    fun `the four sides come first, each at a different side, then the spot above`() {
        val spots = offsets(0)
        spots.take(HOVER_SIDES).map { it.x to it.z }.toSet().size shouldBe HOVER_SIDES
        spots.take(HOVER_SIDES).forEach { it.y shouldBe HOVER_UP }
        spots.last() shouldBe Vector3d(0.0, HOVER_ABOVE, 0.0)
    }

    @Test
    fun `a side spot keeps the drake box clear of the owner box`() {
        val drakeHalf = VoidDrakeEntity.WIDTH / 2.0
        val playerHalf = 0.3
        offsets(0).take(HOVER_SIDES).forEach { Math.max(Math.abs(it.x), Math.abs(it.z)) shouldBeGreaterThan drakeHalf + playerHalf }
    }

    @Test
    fun `the start side turns the order but keeps the same set`() {
        offsets(1)[0] shouldBe offsets(0)[1]
        offsets(3).take(HOVER_SIDES).toSet() shouldBe offsets(0).take(HOVER_SIDES).toSet()
    }

    @Test
    fun `an index outside the spots is refused`() {
        shouldThrow<IllegalArgumentException> { hoverOffset(HOVER_SPOTS, 0, Vector3d()) }
    }
}
