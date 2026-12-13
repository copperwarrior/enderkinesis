package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class PickShareTest {
    @Test
    fun `one caller takes the whole budget`() {
        pickShareOf(8, 1) shouldBe 8
        pickShareOf(8, 0) shouldBe 8
    }

    @Test
    fun `every caller of a steady tick gets a pick`() {
        for (callers in 1..8) (pickShareOf(8, callers) * callers <= 8) shouldBe true
        pickShareOf(8, 6) shouldBe 1
    }

    @Test
    fun `more callers than picks still get one each`() {
        pickShareOf(8, 12) shouldBe 1
    }
}
