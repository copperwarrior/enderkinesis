package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class VoidDrakeFallWatchTest {

    /** Heights of a player under vanilla gravity from vertical speed [v0], one per tick, for [ticks] ticks. */
    private fun heights(v0: Double, ticks: Int): DoubleArray {
        var v = v0
        var y = 0.0
        return DoubleArray(ticks) { val now = y; y += v; v = (v - 0.08) * 0.98; now }
    }

    /** Samples every second tick, as the goal selector checks; the first tick it reports a fall, or -1. */
    private fun firstFall(ys: DoubleArray): Int {
        val watch = VoidDrakeFallWatch()
        for (t in ys.indices step 2) if (watch.sample(t.toLong(), ys[t])) return t
        return -1
    }

    @Test
    fun `standing still is no fall`() {
        firstFall(DoubleArray(40)) shouldBe -1
    }

    @Test
    fun `a jump that comes back down is no fall`() {
        // Up and down to the same height: 12 ticks of flight.
        firstFall(heights(0.42, 12)) shouldBe -1
    }

    @Test
    fun `stepping off an edge is a fall within half a second`() {
        val t = firstFall(heights(0.0, 40))
        (t in 0..10) shouldBe true
    }

    @Test
    fun `a gap in the samples starts the count again`() {
        val watch = VoidDrakeFallWatch()
        watch.sample(0L, 0.0) shouldBe false
        watch.sample(2L, -2.0) shouldBe false
        watch.sample(20L, -40.0) shouldBe false
        watch.sample(22L, -42.0) shouldBe false
        watch.sample(24L, -44.0) shouldBe true
    }

    @Test
    fun `a jump faster than any fall, as a teleport, starts the count again`() {
        val watch = VoidDrakeFallWatch()
        watch.sample(0L, 0.0)
        watch.sample(2L, -2.0)
        watch.sample(4L, -4.0)
        watch.sample(6L, -100.0) shouldBe false
        watch.sample(8L, -102.0) shouldBe false
    }
}
