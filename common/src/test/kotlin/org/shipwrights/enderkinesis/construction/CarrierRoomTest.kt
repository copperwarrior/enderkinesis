package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.shouldBe
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CarrierRoomTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private val queue = LongArrayFIFOQueue()
    private val seen = LongOpenHashSet()

    /** A 5 x 5 plan footprint (0..4) with walls on its edge, three high (y 0..2), and a roof at y 3 when [roof]. */
    private class Hut(val roof: Boolean, val door: Boolean, val extra: Long = Long.MIN_VALUE) {
        fun solid(x: Int, y: Int, z: Int): Boolean {
            if (y < 0) return true
            if (BlockPos.asLong(x, y, z) == extra) return true
            val inPlan = x in 0..4 && z in 0..4
            if (!inPlan) return false
            if (roof && y == 3) return true
            val edge = x == 0 || x == 4 || z == 0 || z == 4
            if (!edge || y > 2) return false
            return !(door && x == 2 && z == 0 && y <= 1)
        }

        /** A body two cells tall. */
        val room = BodyRoom { x, y, z -> !solid(x, y, z) && !solid(x, y + 1, z) }
        val out = OutOfPlan { x, y, z -> x !in 0..4 || z !in 0..4 || y > 3 }
    }

    private fun run(hut: Hut, cap: Int = 1024): WayOut = wayOut(2, 0, 2, -1, 4, hut.room, hut.out, queue, seen, cap)

    @Test
    fun `a carrier in a roofed hut with a door has a way out`() {
        run(Hut(roof = true, door = true)) shouldBe WayOut.OUT
    }

    @Test
    fun `the block that fills the door walls the carrier in`() {
        run(Hut(roof = true, door = true, extra = BlockPos.asLong(2, 1, 0))) shouldBe WayOut.SHUT
    }

    @Test
    fun `a closed hut is shut and the search keeps every reached spot`() {
        run(Hut(roof = true, door = false)) shouldBe WayOut.SHUT
        seen.contains(BlockPos.asLong(1, 0, 1)) shouldBe true
        seen.contains(BlockPos.asLong(2, 1, 2)) shouldBe true
    }

    @Test
    fun `a search past its cap is unknown`() {
        run(Hut(roof = true, door = false), cap = 2) shouldBe WayOut.UNKNOWN
    }
}
