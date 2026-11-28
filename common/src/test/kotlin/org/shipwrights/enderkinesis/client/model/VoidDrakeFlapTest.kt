package org.shipwrights.enderkinesis.client.model

import io.kotest.matchers.shouldBe
import net.minecraft.client.animation.AnimationDefinition
import org.junit.jupiter.api.Test
import org.shipwrights.enderkinesis.entity.VoidDrakeWingStroke

class VoidDrakeFlapTest {

    /** Ticks in [ticks] on which the stroke finder fires for [clip] at [weight], one sample a tick. */
    private fun flaps(
        clip: AnimationDefinition, ticks: IntRange, weight: Float = 1f, offset: (Int) -> Float = { 0f },
    ): List<Int> {
        val stroke = VoidDrakeWingStroke()
        return ticks.filter { stroke.sample(wingRoll(clip, it * MILLIS_PER_TICK, weight) + offset(it)) }
    }

    @Test
    fun `flying loop flaps once per stroke, just after each top at 1_225 s and 3_725 s`() {
        flaps(VoidDrakeAnimations.flying, 0 until 300) shouldBe listOf(26, 76, 126, 176, 226, 276)
    }

    @Test
    fun `fast loop flaps once per stroke, just after its top at 1_217 s`() {
        flaps(VoidDrakeAnimations.flyingFast, 0 until 120) shouldBe listOf(25, 65, 105)
    }

    @Test
    fun `a flying bite overlay flaps on its own stroke`() {
        flaps(VoidDrakeAnimations.flyingBiteLeft, 0 until 40) shouldBe listOf(26)
    }

    @Test
    fun `small wing moves do not flap`() {
        flaps(VoidDrakeAnimations.standing, 0 until 200) shouldBe emptyList()
        flaps(VoidDrakeAnimations.sittingIdle2, 0 until 40) shouldBe emptyList()
        flaps(VoidDrakeAnimations.flying, 0 until 300, weight = 0.5f) shouldBe emptyList()
    }

    @Test
    fun `jitter does not fire a second flap in one stroke`() {
        val jitter = 0.01f
        flaps(VoidDrakeAnimations.flying, 0 until 300) { if (it % 2 == 0) jitter else -jitter }.size shouldBe 6
    }

    private companion object {
        const val MILLIS_PER_TICK = 50L
    }
}
