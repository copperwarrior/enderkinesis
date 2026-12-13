package org.shipwrights.enderkinesis.construction

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class ClawhodRulesTest {

    private val ballast = Any()
    private val stone = Any()

    @Test
    fun `a refused item waits while nothing changes`() {
        val r = FetchRefusal()
        r.refuse(ballast, epoch = 3, held = null, count = 0)
        r.refuses(ballast, epoch = 3, held = null, count = 0) shouldBe true
        r.refuses(stone, epoch = 3, held = null, count = 0) shouldBe false
    }

    @Test
    fun `a supply change ends the wait`() {
        val r = FetchRefusal()
        r.refuse(ballast, epoch = 3, held = null, count = 0)
        r.refuses(ballast, epoch = 4, held = null, count = 0) shouldBe false
    }

    @Test
    fun `a hand change ends the wait`() {
        val r = FetchRefusal()
        r.refuse(ballast, epoch = 3, held = stone, count = 5)
        r.refuses(ballast, epoch = 3, held = stone, count = 4) shouldBe false
        r.refuses(ballast, epoch = 3, held = null, count = 0) shouldBe false
    }

    @Test
    fun `a cleared refusal refuses nothing`() {
        val r = FetchRefusal()
        r.refuse(ballast, epoch = 0, held = null, count = 0)
        r.clear()
        r.refuses(ballast, epoch = 0, held = null, count = 0) shouldBe false
    }

    @Test
    fun `a negative held count is refused`() {
        shouldThrow<IllegalArgumentException> { FetchRefusal().refuse(ballast, epoch = 0, held = null, count = -1) }
    }

    @Test
    fun `pretend solids hold each cell once`() {
        val set = PretendSolids(3)
        set.add(7L)
        set.add(7L)
        set.add(-2L)
        set.size shouldBe 2
        set.contains(7L) shouldBe true
        set.contains(-2L) shouldBe true
        set.contains(8L) shouldBe false
        set.overflow shouldBe false
    }

    @Test
    fun `a full pretend set marks overflow`() {
        val set = PretendSolids(2)
        set.add(1L)
        set.add(2L)
        set.add(3L)
        set.overflow shouldBe true
        set.contains(3L) shouldBe false
        set.clear()
        set.size shouldBe 0
        set.overflow shouldBe false
        set.contains(1L) shouldBe false
    }

    @Test
    fun `a pretend set needs room`() {
        shouldThrow<IllegalArgumentException> { PretendSolids(0) }
    }

    @Test
    fun `near feet is a cube round the feet`() {
        nearFeet(25, -35, 28, 23, -37, 30, 2) shouldBe true
        nearFeet(25, -35, 28, 22, -37, 30, 2) shouldBe false
        nearFeet(25, -35, 28, 25, -32, 28, 3) shouldBe true
        nearFeet(25, -35, 28, 25, -31, 28, 3) shouldBe false
    }

    @Test
    fun `zone slabs cover the plan side once, in order, for any carrier count`() {
        for (count in 1..4) {
            var next = -5
            for (rank in 0 until count) {
                val lo = zoneSlabStart(-5, 17, rank, count)
                val hi = zoneSlabStart(-5, 17, rank + 1, count) - 1
                lo shouldBe next
                (hi >= lo) shouldBe true
                next = hi + 1
            }
            next shouldBe 12
        }
    }
}
