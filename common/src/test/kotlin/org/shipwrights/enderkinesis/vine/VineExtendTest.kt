package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class VineExtendTest {

    @Test
    fun `a pay-out never gives more than the item paid, and the rest stays as credit`() {
        val (links, credit) = extendLinks(0.0, 0.4)
        links shouldBe 2
        credit shouldBe (0.2 plusOrMinus 1e-9)
    }

    @Test
    fun `items paid in, length out and the refund agree over many pay-outs`() {
        for (spacing in listOf(0.4, 0.39, 0.37, 0.35, 0.3)) {
            var credit = 0.0
            var length = 0.0
            for (items in 1..40) {
                val (links, next) = extendLinks(credit, spacing)
                length += links * spacing
                credit = next
                (credit < BLOCKS_PER_ITEM) shouldBe true
                (length + credit) shouldBe (items.toDouble() plusOrMinus 1e-6)
                woggakVineRefund(length + credit) shouldBe items
            }
        }
    }
}
