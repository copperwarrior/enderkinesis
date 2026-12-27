package org.shipwrights.enderkinesis.block

import io.kotest.matchers.shouldBe
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.BlockPos
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.max

class WohlonTreeRulesTest {
    private class FakeWorld : TreeCellReader {
        val cells = Long2ObjectOpenHashMap<TreeCell>()
        val distances = Long2IntOpenHashMap()
        var unloadedX = Int.MAX_VALUE

        fun put(x: Int, y: Int, z: Int, cell: TreeCell, distance: Int = 0) {
            cells.put(BlockPos.asLong(x, y, z), cell)
            if (cell == TreeCell.NATURAL_LEAF) distances.put(BlockPos.asLong(x, y, z), distance)
        }

        override fun cell(x: Int, y: Int, z: Int): TreeCell =
            if (x >= unloadedX) TreeCell.UNLOADED else cells.get(BlockPos.asLong(x, y, z)) ?: TreeCell.OTHER

        override fun leafDistance(x: Int, y: Int, z: Int): Int = distances.get(BlockPos.asLong(x, y, z))
    }

    /** Soil at y 0, a trunk at x = z = 0 from y 1 to 5, and a 5×5×3 leaf box round the top. */
    private fun oak(): FakeWorld {
        val w = FakeWorld()
        for (x in -3..3) for (z in -3..3) w.put(x, 0, z, TreeCell.SOIL)
        for (y in 1..TRUNK_TOP) w.put(0, y, 0, TreeCell.LOG)
        for (x in -2..2) for (y in 4..6) for (z in -2..2) {
            if (x == 0 && z == 0 && y <= TRUNK_TOP) continue
            w.put(x, y, z, TreeCell.NATURAL_LEAF, abs(x) + abs(z) + max(0, y - TRUNK_TOP))
        }
        return w
    }

    private val base = BlockPos.asLong(0, 1, 0)

    @Test
    fun `a rooted trunk with its own canopy is natural`() {
        val scan = scanTree(oak(), base)
        scan.verdict shouldBe TreeVerdict.NATURAL
        scan.logs.size shouldBe TRUNK_TOP
        scan.leaves.size shouldBe 5 * 5 * 3 - 2
    }

    @Test
    fun `a built block on a log face disqualifies the tree`() {
        val w = oak()
        w.put(1, 2, 0, TreeCell.BUILT)
        scanTree(w, base).verdict shouldBe TreeVerdict.BUILT
    }

    @Test
    fun `a built block on an outer leaf face disqualifies the tree`() {
        val w = oak()
        w.put(3, 5, 0, TreeCell.BUILT)
        scanTree(w, base).verdict shouldBe TreeVerdict.BUILT
    }

    @Test
    fun `persistent leaves do not count toward the canopy`() {
        val w = FakeWorld()
        w.put(0, 0, 0, TreeCell.SOIL)
        for (y in 1..3) w.put(0, y, 0, TreeCell.LOG)
        for (x in -2..2) for (z in -2..2) if (x != 0 || z != 0) w.put(x, 3, z, TreeCell.PERSISTENT_LEAF)
        w.put(0, 4, 0, TreeCell.NATURAL_LEAF, 1)
        scanTree(w, base).verdict shouldBe TreeVerdict.BARE
    }

    @Test
    fun `a leaf nearer to another trunk stays out of this canopy`() {
        val w = oak()
        // DISTANCE 1 at depth 3 from this trunk: it hangs on a different log.
        w.put(3, 5, 0, TreeCell.NATURAL_LEAF, 1)
        scanTree(w, base).leaves.contains(BlockPos.asLong(3, 5, 0)) shouldBe false
    }

    @Test
    fun `a trunk with no soil below is rootless`() {
        val w = oak()
        for (x in -3..3) for (z in -3..3) w.put(x, 0, z, TreeCell.OTHER)
        scanTree(w, base).verdict shouldBe TreeVerdict.ROOTLESS
    }

    @Test
    fun `a log cluster past the cap is too big`() {
        val w = FakeWorld()
        w.put(0, 0, 0, TreeCell.SOIL)
        for (y in 1..MAX_TREE_LOGS + 4) w.put(0, y, 0, TreeCell.LOG)
        scanTree(w, base).verdict shouldBe TreeVerdict.TOO_BIG
    }

    @Test
    fun `an unloaded neighbour stops the scan`() {
        val w = oak()
        w.unloadedX = 2
        scanTree(w, base).verdict shouldBe TreeVerdict.UNLOADED
    }

    /** [crownBase] defaults to the height and [crownDepth] to 1: a round crown on top. */
    private fun size(
        height: Int, footprint: Int = 1, spread: Int = 2, leanX: Double = 0.0,
        crownBase: Int = height, crownDepth: Int = 1,
    ) = TreeSize(0, 0, 0, height, footprint, spread, leanX, 0.0, crownBase, crownDepth)

    private val oak = size(6, spread = 3, crownBase = 3, crownDepth = 4)

    @Test
    fun `excess logs go top first, then branch tips before the trunk, and kept logs stay`() {
        val trunkTop = BlockPos.asLong(0, 5, 0)
        val tip = BlockPos.asLong(3, 5, 0)
        val branch = BlockPos.asLong(1, 5, 0)
        val low = BlockPos.asLong(0, 2, 0)
        val kept = BlockPos.asLong(0, 1, 0)
        val logs = longArrayOf(low, kept, trunkTop, branch, tip)
        excessLogs(logs, LongOpenHashSet(longArrayOf(kept)), 0, 0).toList() shouldBe listOf(tip, branch, trunkTop, low)
    }

    @Test
    fun `only a wood bud that does not replace an old log moves one`() {
        movesOldLog(wood = true, replacedOldLog = false) shouldBe true
        movesOldLog(wood = true, replacedOldLog = true) shouldBe false
        movesOldLog(wood = false, replacedOldLog = false) shouldBe false
    }

    private companion object {
        const val TRUNK_TOP = 5
    }
}
