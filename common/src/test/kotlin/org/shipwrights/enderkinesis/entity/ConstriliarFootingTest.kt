package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ConstriliarFootingTest {

    private fun deck(below: Long, last: Long, vararg feet: Long) = footDeck(below, last, feet)

    @Test
    fun `on a wall or ceiling the planted feet give the ship`() {
        deck(W, W, A, A, A, A) shouldBe A
        deck(W, W, A, NO_FOOT, NO_FOOT, A) shouldBe A
    }

    @Test
    fun `one foot on a hull does not board it, but holds a ship the walker is on`() {
        deck(W, W, A, W, W, W) shouldBe W
        deck(W, W, A, NO_FOOT, NO_FOOT, NO_FOOT) shouldBe W
        deck(W, A, A, NO_FOOT, NO_FOOT, NO_FOOT) shouldBe A
        deck(W, A, A, W, NO_FOOT, NO_FOOT) shouldBe A
    }

    @Test
    fun `a step to the world ends the ship when most feet are on the world`() {
        deck(W, A, A, W, W, NO_FOOT) shouldBe W
        deck(W, A, W, W, NO_FOOT, NO_FOOT) shouldBe W
    }

    @Test
    fun `a step to another ship takes the new ship`() {
        deck(W, A, A, B, B, NO_FOOT) shouldBe B
        deck(W, A, A, A, B, B) shouldBe A
        // The old hull is still under the body.
        deck(A, A, B, B, NO_FOOT, NO_FOOT) shouldBe B
        deck(A, A, A, B, B, B) shouldBe A
    }

    private fun falls(flailing: Boolean = true, jumping: Boolean = false, feet: Int = 0, topY: Double = 90.0, y: Double = 80.0) =
        fallsFree(flailing, jumping, feet, topY, y, longFall = 4.0)

    @Test
    fun `a long drop with nothing to hold the body is a fall`() {
        falls() shouldBe true
        falls(y = -103.0) shouldBe true
    }

    private companion object {
        const val W = -1L
        const val A = 39L
        const val B = 40L
        const val MARGIN = 1.0
        const val REACH = 0.25 + MARGIN
    }
}
