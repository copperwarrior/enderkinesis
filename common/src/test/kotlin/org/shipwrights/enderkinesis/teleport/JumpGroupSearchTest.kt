package org.shipwrights.enderkinesis.teleport

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class JumpGroupSearchTest {

    /** Joint groups as lists of members; a body in no list is alone. */
    private fun joints(vararg groups: LongArray): (Long) -> LongArray = { id -> groups.firstOrNull { id in it } ?: longArrayOf(id) }

    /** Undirected chain or vine links. */
    private fun links(vararg pairs: Pair<Long, Long>): (Long) -> LongArray = { id ->
        pairs.flatMap { (a, b) -> listOfNotNull(b.takeIf { a == id }, a.takeIf { b == id }) }.toLongArray()
    }

    private val all: (Long) -> Boolean = { true }

    @Suppress("LongParameterList") // Test helper: defaults for each lookup.
    private fun search(
        start: Long, jointGroup: (Long) -> LongArray, link: (Long) -> LongArray, canJump: (Long) -> Boolean = all, cap: Int = 64,
        isShip: (Long) -> Boolean = all,
    ) = widenJumpGroup(start, cap, jointGroup, link, canJump, isShip)

    @Test
    fun jointGroupJumpsWithOneRoot() {
        val g = search(1L, joints(longArrayOf(1L, 2L, 3L)), links()).shouldNotBeNull()
        g.members.toSet() shouldBe setOf(1L, 2L, 3L)
        g.roots.toList() shouldBe listOf(1L)
    }

    @Test
    fun chainAddsTheOtherJointGroupWithItsOwnRoot() {
        val g = search(1L, joints(longArrayOf(1L, 2L), longArrayOf(5L, 6L)), links(2L to 5L)).shouldNotBeNull()
        g.members.toSet() shouldBe setOf(1L, 2L, 5L, 6L)
        g.roots.toList() shouldBe listOf(1L, 5L)
    }

    @Test
    fun linksAreFollowedTransitively() {
        val g = search(1L, joints(), links(1L to 2L, 2L to 3L, 3L to 4L)).shouldNotBeNull()
        g.members.toSet() shouldBe setOf(1L, 2L, 3L, 4L)
        g.roots.toList() shouldBe listOf(1L, 2L, 3L, 4L)
    }

    @Test
    fun aJointPartnerReachedByAChainIsNotASecondRoot() {
        val g = search(1L, joints(longArrayOf(1L, 2L)), links(1L to 2L)).shouldNotBeNull()
        g.roots.toList() shouldBe listOf(1L)
    }

    @Test
    fun aShipThatCannotJumpStaysAndStopsTheSearchThere() {
        val g = search(1L, joints(), links(1L to 2L, 2L to 3L), canJump = { it != 2L }).shouldNotBeNull()
        g.members.toSet() shouldBe setOf(1L)
    }

    @Test
    fun cyclesEnd() {
        val g = search(1L, joints(), links(1L to 2L, 2L to 3L, 3L to 1L)).shouldNotBeNull()
        g.members.toSet() shouldBe setOf(1L, 2L, 3L)
    }

    @Test
    fun groupOverTheCapIsRefused() {
        val pairs = (1L until 65L).map { it to it + 1 }.toTypedArray()
        search(1L, joints(), links(*pairs)).shouldBeNull()
    }

    @Test
    fun largeJointGroupReachedByAChainCountsToTheCap() {
        val big = LongArray(10) { 100L + it }
        search(1L, joints(big), links(1L to 100L), cap = 8).shouldBeNull()
    }

    @Test
    fun startJointGroupOverTheCapIsRefused() {
        search(1L, joints(LongArray(5) { it + 1L }), links(), cap = 4).shouldBeNull()
    }
}
