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
class PlaceSupportTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private val queue = LongArrayFIFOQueue()
    private val seen = LongOpenHashSet()

    private fun p(x: Int, y: Int, z: Int) = BlockPos.asLong(x, y, z)

    /** Ground is y < 0; [built] are placed blocks; [plan] are plan cells still to place. */
    private fun hold(start: Long, plan: Set<Long>, built: Set<Long> = emptySet(), cap: Int = SUPPORT_SEARCH_CAP): PlaceHold {
        val solid = CellTest { BlockPos.getY(it) < 0 || it in built }
        val pending = CellTest { it in plan && it !in built }
        return placeSupport(start, solid, pending, queue, seen, cap)
    }

    private fun opened(start: Long, plan: Set<Long>, built: Set<Long>, cap: Int = OPEN_CAP): Set<Long> {
        val solid = CellTest { BlockPos.getY(it) < 0 || it in built }
        val pending = CellTest { it in plan && it !in built }
        val out = LongArray(cap)
        val n = openedCells(start, solid, pending, out, queue, seen)
        return out.take(n).toSet()
    }

    @Test
    fun `a mast cell opens the column above it, not cells that hold already`() {
        val built = setOf(p(0, 0, 0), p(0, 1, 0), p(1, 4, 0))
        val plan = setOf(p(0, 2, 0), p(0, 3, 0), p(0, 4, 0), p(0, 5, 0), p(2, 0, 0))
        opened(p(0, 2, 0), plan, built) shouldBe setOf(p(0, 3, 0))
        opened(p(0, 2, 0), plan, setOf(p(0, 0, 0), p(0, 1, 0))) shouldBe setOf(p(0, 3, 0), p(0, 4, 0), p(0, 5, 0))
    }

    @Test
    fun `a wall cell whose base is not placed yet waits for it`() {
        val wall = setOf(p(0, 0, 0), p(0, 1, 0), p(0, 2, 0))
        hold(p(0, 2, 0), wall) shouldBe PlaceHold.LATER
    }

    @Test
    fun `a plan part that touches nothing goes in unsupported`() {
        val island = setOf(p(0, 5, 0), p(1, 5, 0), p(2, 5, 0))
        hold(p(1, 5, 0), island) shouldBe PlaceHold.FLOATING
    }
}
