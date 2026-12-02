package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.phys.Vec3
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

    @Test
    fun `level gaps and up-jumps keep the old flight time`() {
        ConstriliarEntity.jumpFlightTime(3.0, 0.0, GRAVITY) shouldBe (0.35 + 0.07 * 3.0)
        ConstriliarEntity.jumpFlightTime(2.0, -2.0, GRAVITY) shouldBe (0.35 + 0.07 * 2.0)
    }

    @Test
    fun `a deep drop leaves from over its landing column`() {
        val takeoff = Vec3(10.5, 64.5, 10.5)
        ConstriliarEntity.jumpTakeoffPoint(takeoff, Vec3(12.5, 60.5, 10.5)) shouldBe Vec3(12.5, 64.5, 10.5)
    }

    @Test
    fun `gap jumps still leave from the take-off node`() {
        val takeoff = Vec3(10.5, 64.5, 10.5)
        ConstriliarEntity.jumpTakeoffPoint(takeoff, Vec3(13.5, 62.5, 10.5)) shouldBe takeoff
        ConstriliarEntity.jumpTakeoffPoint(takeoff, Vec3(13.5, 65.5, 10.5)) shouldBe takeoff
    }

    private companion object {
        const val GRAVITY = 9.8
        /** Lift-off of a 0.4 m hop: a deep drop leaves the ledge upward, not level. */
        val DROP_LIFT_VY = Math.sqrt(2.0 * GRAVITY * 0.4)
    }
}
