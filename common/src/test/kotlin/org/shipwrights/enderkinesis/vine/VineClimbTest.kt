package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class VineClimbTest {

    private val eps = 1.0e-9

    /** A straight vertical vine: node i at y = -i, each link 1 block. */
    private val straight = doubleArrayOf(0.0, 0.0, 0.0, 0.0, -1.0, 0.0, 0.0, -2.0, 0.0, 0.0, -3.0, 0.0)

    @Test
    fun `steps stop at the end nodes and do not go past them`() {
        climbAlong(straight, 4, 2.8, 1, 5.0) shouldBe (3.0 plusOrMinus eps)
        climbAlong(straight, 4, 0.2, -1, 5.0) shouldBe (0.0 plusOrMinus eps)
        climbAlong(straight, 4, 3.0, 1, 0.2) shouldBe (3.0 plusOrMinus eps)
        climbAlong(straight, 4, 0.0, -1, 0.2) shouldBe (0.0 plusOrMinus eps)
    }

    @Test
    fun `a zero length link is crossed without using distance`() {
        val doubled = doubleArrayOf(0.0, 0.0, 0.0, 0.0, -1.0, 0.0, 0.0, -1.0, 0.0, 0.0, -2.0, 0.0)
        climbAlong(doubled, 4, 0.5, 1, 1.0) shouldBe (2.5 plusOrMinus eps)
    }

    @Test
    fun `a knot node counts as crossed in both directions, but not from on it`() {
        crossesNode(1.9, 2.1, 2) shouldBe true
        crossesNode(2.1, 1.9, 2) shouldBe true
        crossesNode(1.8, 2.0, 2) shouldBe true
        crossesNode(2.0, 2.2, 2) shouldBe false
        crossesNode(2.0, 1.8, 2) shouldBe false
        crossesNode(1.1, 1.5, 2) shouldBe false
    }
}
