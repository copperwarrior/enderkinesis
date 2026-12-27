package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class VineJunctionTest {

    private val held = 1L
    private val other = 2L

    /** Level along +x: node i at x = i. */
    private val level = doubleArrayOf(0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 2.0, 0.0, 0.0, 3.0, 0.0, 0.0, 4.0, 0.0, 0.0)

    /** Hangs down from its start node at (2, 0, 0): node i at y = -i. */
    private val hangingFromStart = doubleArrayOf(2.0, 0.0, 0.0, 2.0, -1.0, 0.0, 2.0, -2.0, 0.0)

    /** The knot at node 2 of the level vine, where the start of [hangingFromStart] is joined. */
    private fun branchAtInterior() = JunctionWays().apply {
        addVineWays(held, level, 5, 2)
        addVineWays(other, hangingFromStart, 3, 0)
    }

    @Test
    fun `a wish along the held vine crosses the knot in both directions`() {
        val ways = branchAtInterior()
        val forward = ways.best(1.0, 0.0, 0.0, MOVE_MIN_COS, held, 1)
        ways.chain[forward] shouldBe held
        ways.dir[forward] shouldBe 1
        val back = ways.best(-1.0, 0.0, 0.0, MOVE_MIN_COS, held, -1)
        ways.chain[back] shouldBe held
        ways.dir[back] shouldBe -1
    }

    @Test
    fun `a move finds the first knot it reaches, not the one it starts on`() {
        val knots = setOf(2, 3)
        firstNodeCrossed(1.5, 2.0) { it in knots } shouldBe 2
        firstNodeCrossed(1.5, 3.5) { it in knots } shouldBe 2
        firstNodeCrossed(2.0, 2.4) { it in knots } shouldBe -1
        firstNodeCrossed(3.6, 2.9) { it in knots } shouldBe 3
        firstNodeCrossed(3.0, 2.6) { it in knots } shouldBe -1
        firstNodeCrossed(2.0, 2.0) { it in knots } shouldBe -1
    }
}
