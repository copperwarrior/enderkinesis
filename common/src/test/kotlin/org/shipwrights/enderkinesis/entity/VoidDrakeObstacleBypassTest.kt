package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class VoidDrakeObstacleBypassTest {

    @Test
    fun `the sweep looks three ticks of flight ahead, within its bounds and the route`() {
        bypassLook(2.0, 100.0) shouldBe 6.0
        bypassLook(0.0, 100.0) shouldBe MIN_LOOK
        bypassLook(10.0, 100.0) shouldBe MAX_LOOK
        bypassLook(10.0, 5.0) shouldBe 5.0
    }

    @Test
    fun `a teleport stays short of the route end and within the longest jump`() {
        bypassReach(10.0) shouldBe 10.0 - TARGET_KEEP_OFF
        bypassReach(200.0) shouldBe MAX_JUMP
        (bypassReach(3.0) < MIN_JUMP) shouldBe true
    }
}
