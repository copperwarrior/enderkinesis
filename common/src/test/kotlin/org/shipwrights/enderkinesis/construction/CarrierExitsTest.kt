package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class CarrierExitsTest {

    /** A 5 x 5 plan footprint (0..4), walls on its edge three high (y 0..2), a roof at y 3 when [roof]; ground below 0. */
    private class Hut(val roof: Boolean, val door: Boolean) {
        val topY = if (roof) 3 else 2

        val solid = FutureSolid { x, y, z ->
            when {
                y < 0 -> true
                x !in 0..4 || z !in 0..4 -> false
                roof && y == 3 -> true
                y > 2 -> false
                x == 0 || x == 4 || z == 0 || z == 4 -> !(door && x == 2 && z == 0 && y <= 1)
                else -> false
            }
        }

        val out = OutOfPlan { x, y, z -> planLayerOut(y, x in 0..4 && z in 0..4, topY, GROUND_PLAN_BOTTOM) }
    }

    /** A map of [hut] for a body two cells tall and one wide, run to the end. */
    private fun exitsOf(hut: Hut): FutureExits {
        val exits = FutureExits()
        exits.start(1L, -3, -1, -3, 11, 8, 11, intArrayOf(0, 0), 2) shouldBe true
        var steps = 0
        while (!exits.step(64, hut.solid, hut.out)) check(++steps < 10_000) { "the map did not end" }
        return exits
    }

    @Test
    fun `a closed hut walls in a base inside it`() {
        val exits = exitsOf(Hut(roof = true, door = false))
        exits.keepsWayOut(2, 0, 2) shouldBe false
        exits.keepsWayOut(-2, 0, -2) shouldBe true
    }

    @Test
    fun `a door the body fits through is a way out`() {
        exitsOf(Hut(roof = true, door = true)).keepsWayOut(2, 0, 2) shouldBe true
    }

    @Test
    fun `a hut with no roof lets the body climb out over its walls`() {
        exitsOf(Hut(roof = false, door = false)).keepsWayOut(2, 0, 2) shouldBe true
    }

    @Test
    fun `a base out of the box or before the map is ready is no trap`() {
        val exits = FutureExits()
        exits.keepsWayOut(2, 0, 2) shouldBe true
        exits.start(1L, -3, -1, -3, 11, 8, 11, intArrayOf(0, 0), 2) shouldBe true
        exits.keepsWayOut(2, 0, 2) shouldBe true
        exitsOf(Hut(roof = true, door = false)).keepsWayOut(50, 0, 50) shouldBe true
    }

    @Test
    fun `a box past the volume cap gets no map`() {
        val exits = FutureExits()
        exits.start(1L, 0, 0, 0, 1024, 1024, 2, intArrayOf(0), 1) shouldBe false
        exits.ready shouldBe false
        exits.building shouldBe false
    }
}
