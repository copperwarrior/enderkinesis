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
    fun `the opened cells stop at the cap`() {
        val plan = (1..10).map { p(0, it, 0) }.toSet()
        opened(p(0, 1, 0), plan, setOf(p(0, 0, 0)), cap = 3) shouldBe setOf(p(0, 2, 0), p(0, 3, 0), p(0, 4, 0))
    }

    @Test
    fun `a cell on the ground or beside a placed block holds`() {
        hold(p(0, 0, 0), setOf(p(0, 0, 0))) shouldBe PlaceHold.WORLD
        hold(p(1, 1, 0), setOf(p(1, 1, 0)), built = setOf(p(0, 1, 0))) shouldBe PlaceHold.WORLD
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

    @Test
    fun `a part bigger than the cap is taken to reach the world`() {
        val island = setOf(p(0, 5, 0), p(1, 5, 0), p(2, 5, 0))
        hold(p(0, 5, 0), island, cap = 1) shouldBe PlaceHold.LATER
    }

    @Test
    fun `the batch goes on to the open cell nearest the last one`() {
        val positions = longArrayOf(BlockPos.asLong(9, 0, 0), BlockPos.asLong(1, 0, 0), BlockPos.asLong(0, 0, 5), BlockPos.asLong(2, 0, 0))
        val cells = intArrayOf(0, 2, 3, 1)
        nearestCell(cells, 4, positions, BlockPos.asLong(0, 0, 0)) shouldBe 3
        // Only the first count cells are open.
        nearestCell(cells, 3, positions, BlockPos.asLong(0, 0, 0)) shouldBe 2
    }

    @Test
    fun `a tie keeps the first cell`() {
        val positions = longArrayOf(BlockPos.asLong(1, 0, 0), BlockPos.asLong(-1, 0, 0))
        nearestCell(intArrayOf(0, 1), 2, positions, BlockPos.asLong(0, 0, 0)) shouldBe 0
    }
}
