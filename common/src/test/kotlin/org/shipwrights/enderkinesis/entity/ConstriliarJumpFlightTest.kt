package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConstriliarJumpFlightTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private fun launchVy(horizontal: Double, fall: Double): Double {
        val t = ConstriliarEntity.jumpFlightTime(horizontal, fall, GRAVITY)
        return -fall / t + 0.5 * GRAVITY * t
    }

    @Test
    fun `a deep drop lifts off the ledge, never down into it`() {
        for (fall in listOf(3.0, 6.0, 8.0, 12.0)) {
            for (horizontal in listOf(1.0, 2.0)) launchVy(horizontal, fall) shouldBeGreaterThanOrEqual DROP_LIFT_VY - 1.0e-9
        }
    }

    private companion object {
        const val GRAVITY = 9.8
        /** Lift-off of a 0.4 m hop: a deep drop leaves the ledge upward, not level. */
        val DROP_LIFT_VY = Math.sqrt(2.0 * GRAVITY * 0.4)
    }
}
