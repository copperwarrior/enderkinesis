package org.shipwrights.enderkinesis.barnacle

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class YgannBarnacleGasBreakTest {

    @Test
    fun `no gas gives no break`() {
        firstGassedArc(100.0, STEP, MIN_BREAK, MIN, { 0f }) shouldBe -1.0
    }

    @Test
    fun `the break is at the gassed sample nearest the core`() {
        firstGassedArc(100.0, STEP, MIN_BREAK, MIN, { if (it >= 30.0) 0.5f else 0f }) shouldBe 32.0
    }

    @Test
    fun `thin gas does not break`() {
        firstGassedArc(100.0, STEP, MIN_BREAK, MIN, { 0.01f }) shouldBe -1.0
    }

    @Test
    fun `a tip in gas breaks only with enough limb past the break`() {
        val tipGas = ArcDensity { if (it >= 48.0) 1f else 0f }
        firstGassedArc(51.0, STEP, MIN_BREAK, MIN, tipGas) shouldBe -1.0
        firstGassedArc(52.0, STEP, MIN_BREAK, MIN, tipGas) shouldBe 48.0
    }

    @Test
    fun `an unrevealed limb gives no break`() {
        firstGassedArc(0.0, STEP, MIN_BREAK, MIN, { 1f }) shouldBe -1.0
        firstGassedArc(-5.0, STEP, MIN_BREAK, MIN, { 1f }) shouldBe -1.0
        firstGassedArc(Double.NaN, STEP, MIN_BREAK, MIN, { 1f }) shouldBe -1.0
    }

    @Test
    fun `gas at the root breaks the whole limb`() {
        firstGassedArc(100.0, STEP, MIN_BREAK, MIN, { 1f }) shouldBe 0.0
    }

    private companion object {
        const val STEP = 8.0
        const val MIN_BREAK = 4.0
        const val MIN = 0.05f
    }
}
