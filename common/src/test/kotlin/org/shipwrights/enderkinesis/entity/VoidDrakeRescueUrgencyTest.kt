package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.joml.Vector3d
import org.junit.jupiter.api.Test

class VoidDrakeRescueUrgencyTest {

    private fun model(gapX: Double, gapY: Double, ownerVy: Double, impact: Int) =
        RescueUrgency(8, 0.35, DRAKE_DIVE_MAX).apply {
            gap.set(gapX, gapY, 0.0)
            ownerVelocity.set(0.0, ownerVy, 0.0)
            impactTicks = impact
        }

    @Test
    fun `a fall from rest drops 23 blocks in 27 ticks, as vanilla gravity does`() {
        ticksToDrop(23.0, 0.0, 400) shouldBe 27
        ticksToDrop(0.0, 0.0, 400) shouldBe 0
        ticksToDrop(1000.0, 0.0, 50) shouldBe 50
    }

    @Test
    fun `fall damage starts after three blocks and rounds up`() {
        fallDamage(3.0) shouldBe 0.0
        fallDamage(23.0) shouldBe 20.0
        fallDamage(3.2) shouldBe 1.0
    }

    @Test
    fun `a long fall keeps the base profile`() {
        model(4.0, -2.0, -0.7, 120).choose() shouldBe 0.0
    }

    @Test
    fun `no deadly impact keeps the base profile`() {
        model(30.0, -2.0, -0.7, Int.MAX_VALUE).choose() shouldBe 0.0
    }

    @Test
    fun `a short fall raises the urgency until the catch comes in time`() {
        val m = model(6.0, -2.0, -0.7, 16)
        val u = m.choose()
        u shouldBeGreaterThan 0.0
        m.catchTicks(u) shouldBeLessThanOrEqual 16 - IMPACT_MARGIN
    }

    @Test
    fun `out of reach even at full urgency asks for full urgency`() {
        val m = model(60.0, -2.0, -0.7, 12)
        m.choose() shouldBe 1.0
        m.catchTicks(1.0) shouldBeGreaterThan 12 - IMPACT_MARGIN
    }

    @Test
    fun `full urgency drops the react and scales accel and top speed`() {
        val m = model(0.0, 0.0, 0.0, 10)
        m.reactTicks(1.0) shouldBe 0
        m.reactTicks(0.0) shouldBe 8
        m.accel(1.0) shouldBe 0.35 * ACCEL_SCALE
        m.maxSpeed(1.0) shouldBe DRAKE_DIVE_MAX * SPEED_SCALE
    }

    @Test
    fun `the floor curve is flat for long falls and full near the floor`() {
        floorUrgency(200.0) shouldBe 0.0
        floorUrgency(FLOOR_FAR) shouldBe 0.0
        floorUrgency(FLOOR_NEAR) shouldBe 1.0
        floorUrgency(0.0) shouldBe 1.0
        floorUrgency((FLOOR_FAR + FLOOR_NEAR) / 2.0) shouldBe (0.5 plusOrMinus 1.0e-9)
    }

    @Test
    fun `the floor curve only rises as the floor comes near`() {
        var last = -1.0
        for (drop in 130 downTo 0) {
            val u = floorUrgency(drop.toDouble())
            (u >= last) shouldBe true
            last = u
        }
    }

    @Test
    fun `a short deadly drop gets full urgency and no react hover`() {
        floorUrgency(22.0) shouldBe 1.0
        floorUrgency(47.9) shouldBe 1.0
        model(4.0, -2.0, -0.7, 20).reactTicks(floorUrgency(40.0)) shouldBe 0
        floorUrgency(150.0) shouldBe 0.0
    }

    @Test
    fun `pursuit at no gap flies with the target`() {
        val out = pursuitVelocity(Vector3d(), Vector3d(0.3, -1.0, 0.0), 0.35, 5.0, Vector3d())
        out shouldBe Vector3d(0.3, -1.0, 0.0)
    }

    @Test
    fun `pursuit closes at a speed it can brake from, capped at the top speed`() {
        val still = Vector3d()
        val near = pursuitVelocity(Vector3d(0.0, -8.0, 0.0), still, 0.35, 5.0, Vector3d())
        val close = Math.sqrt(2.0 * 0.35 * 8.0)
        // The target falls under gravity over the ceil(8 / close) = 4 lead ticks, even from rest.
        var lead = 0.0
        repeat(Math.ceil(8.0 / close).toInt()) { lead = (lead - 0.08) * 0.98 }
        near.y shouldBe (-close + lead plusOrMinus 1.0e-9)
        val far = pursuitVelocity(Vector3d(100.0, 0.0, 0.0), still, 0.35, 5.0, Vector3d())
        far.x shouldBe (5.0 plusOrMinus 1.0e-9)
    }

    @Test
    fun `pursuit leads a falling target by its fall at the meeting`() {
        val out = pursuitVelocity(Vector3d(8.0, 0.0, 0.0), Vector3d(0.0, -1.0, 0.0), 0.35, 5.0, Vector3d())
        out.y shouldBeLessThan -1.0
    }

    @Test
    fun `turning freedom is none far off and full within two and a half blocks`() {
        proximityFreedom(20.0) shouldBe 0.0
        proximityFreedom(PROXIMITY_FAR) shouldBe 0.0
        proximityFreedom(PROXIMITY_NEAR) shouldBe 1.0
        proximityFreedom(0.0) shouldBe 1.0
        proximityFreedom((PROXIMITY_FAR + PROXIMITY_NEAR) / 2.0) shouldBe (0.5 plusOrMinus 1.0e-9)
        var last = -1.0
        for (i in 100 downTo 0) {
            val f = proximityFreedom(i / 10.0)
            (f >= last) shouldBe true
            last = f
        }
    }

    @Test
    fun `a fast pass through the seat between two ticks is seen by the swept test`() {
        // Starts 2 below, moves 4 up in the tick: passes the seat, though neither end is within 1.5.
        closestApproach(0.2, -2.0, 0.0, 0.0, 4.0, 0.0) shouldBe (0.2 plusOrMinus 1.0e-9)
        // Moving away: the closest point is the start.
        closestApproach(0.0, 3.0, 0.0, 0.0, 1.0, 0.0) shouldBe (3.0 plusOrMinus 1.0e-9)
        // Short of the seat: the closest point is the end.
        closestApproach(0.0, -5.0, 0.0, 0.0, 2.0, 0.0) shouldBe (3.0 plusOrMinus 1.0e-9)
        // No relative motion.
        closestApproach(1.0, 0.0, 0.0, 0.0, 0.0, 0.0) shouldBe (1.0 plusOrMinus 1.0e-9)
    }
}
