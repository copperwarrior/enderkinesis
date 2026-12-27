package org.shipwrights.enderkinesis.item

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class WoodHeartsTest {

    @Test
    fun `the first look after a load gains no wood`() {
        val hearts = WoodHearts()
        hearts.load(2f)
        hearts.observe(20f, crownWorn = true)
        hearts.wood shouldBe 2f
    }

    @Test
    fun `regrowth never passes max health`() {
        val hearts = WoodHearts()
        var step = 0f
        repeat(TICKS_PER_HEART) { step = maxOf(step, hearts.regrow(19.5f, 20f, crownWorn = true)) }
        step shouldBe 0.5f
    }

    @Test
    fun `load rejects bad values and forces a resend`() {
        val hearts = WoodHearts()
        hearts.sentHalfHearts = 4
        hearts.load(Float.NaN)
        hearts.wood shouldBe 0f
        hearts.sentHalfHearts shouldBe -1
        hearts.load(-3f)
        hearts.wood shouldBe 0f
        hearts.load(6.5f)
        hearts.halfHearts shouldBe 7
    }

    private companion object {
        const val TICKS_PER_HEART = 200
    }
}
