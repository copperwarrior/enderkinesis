package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.round

class VineThrowTest {

    @Test
    fun `a throw is one block of vine for each item`() {
        throwLength(1) shouldBe 1.0
        throwLength(64) shouldBe 64.0
    }

    @Test
    fun `the pay-out target is whole spacings, never over the hand distance or the thrown items`() {
        val s = throwSpacing(40.0)
        for (items in listOf(1, 3, 64)) {
            val maxLinks = maxThrowLinks(throwLength(items), s)
            (maxLinks * s <= throwLength(items) + 1e-9) shouldBe true
            for (distance in listOf(0.0, 0.1, s, 2.5 * s, 10.0, 100.0)) {
                val target = throwPayoutTarget(distance, s, maxLinks)
                abs(target / s - round(target / s)) shouldBe (0.0 plusOrMinus 1e-7)
                (target >= s - 1e-12) shouldBe true
                (target <= maxOf(distance, s) + 1e-9) shouldBe true
                (target <= throwLength(items) + 1e-9) shouldBe true
            }
        }
    }
}
