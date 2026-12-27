package org.shipwrights.enderkinesis.broomstick

import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class BroomstickTravelTest {

    private class Left(val name: String, val ship: Long?, val pilot: Boolean, val travelled: Boolean, val saved: Boolean = false)

    private fun followed(vararg left: Left): List<String> =
        leavingPilots(left.toList(), { it.ship }, { broomstickFate(it.pilot, it.travelled, it.saved) }).map { it.name }

    @Test
    fun `one trip when both leave, in each order`() {
        // The passenger is first on the seat once the pilot is off it.
        followed(Left("pilot", 1, true, true), Left("passenger", 1, true, true)) shouldContainExactly listOf("pilot")
        followed(Left("passenger", 1, false, true), Left("pilot", 1, true, true)) shouldContainExactly listOf("pilot")
    }

    @Test
    fun `each broomstick has its own trip, and a lost ship has none`() {
        followed(Left("a", 1, true, true), Left("b", 2, true, true), Left("c", null, true, true)) shouldContainExactly listOf("a", "b")
    }

    @Test
    fun `a pilot saved from death gets an item, in the same level and in another one`() {
        broomstickFate(pilot = true, travelled = false, saved = true) shouldBe BroomstickFate.ITEM
        broomstickFate(pilot = true, travelled = true, saved = true) shouldBe BroomstickFate.ITEM
        broomstickFate(pilot = true, travelled = true, saved = false) shouldBe BroomstickFate.FOLLOW
        broomstickFate(pilot = false, travelled = true, saved = true) shouldBe BroomstickFate.STAY
    }

    @Test
    fun `one item when both riders are saved in the same tick`() {
        followed(Left("pilot", 1, true, true, saved = true), Left("passenger", 1, true, true, saved = true)) shouldContainExactly listOf("pilot")
        followed(Left("passenger", 1, false, true, saved = true), Left("pilot", 1, true, false, saved = true)) shouldContainExactly listOf("pilot")
    }
}
