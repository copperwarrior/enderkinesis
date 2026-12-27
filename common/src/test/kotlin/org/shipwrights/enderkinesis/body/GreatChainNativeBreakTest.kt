package org.shipwrights.enderkinesis.body

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class GreatChainNativeBreakTest : FunSpec({

    test("two torn links in one tick give three pieces and no piece holds a torn link") {
        val pieces = nativeCutLinks(10, intArrayOf(2, 6))
        pieces shouldBe listOf(0..2, 3..6, 7 until 10)
        for (cut in intArrayOf(2, 6)) for (p in pieces) (cut in p && cut + 1 in p) shouldBe false
    }

    test("neighbouring torn links leave the lone node out") {
        nativeCutLinks(8, intArrayOf(3, 4)) shouldBe listOf(0..3, 5 until 8)
    }

    test("torn first and last links leave only the middle") {
        nativeCutLinks(6, intArrayOf(0, 4)) shouldBe listOf(1..4)
    }

    test("cuts out of order or out of range are refused") {
        shouldThrow<IllegalArgumentException> { nativeCutLinks(9, intArrayOf(4, 2)) }
        shouldThrow<IllegalArgumentException> { nativeCutLinks(9, intArrayOf(8)) }
        shouldThrow<IllegalArgumentException> { nativeCutLinks(9, IntArray(0)) }
    }
})
