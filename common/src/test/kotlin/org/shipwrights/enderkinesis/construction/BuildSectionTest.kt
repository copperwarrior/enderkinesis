package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.shouldBe
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.Vec3i
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.Mirror
import net.minecraft.world.level.block.Rotation
import net.minecraft.world.level.block.state.BlockState
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class BuildSectionTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    /** Plan air everywhere except [blocks] and the structure void cells in [keep]. */
    private fun section(
        vararg blocks: Pair<Int, BlockState>,
        size: Vec3i = Vec3i(16, 16, 16),
        keep: IntArray = IntArray(0),
    ): BuildSection {
        val palette = arrayOf(Blocks.AIR.defaultBlockState(), Blocks.STRUCTURE_VOID.defaultBlockState()) +
            blocks.map { it.second }
        val ids = IntArray(PLAN_SECTION_CELLS)
        for (local in keep) ids[local] = PLAN_KEEP_ID
        blocks.forEachIndexed { i, (local, _) -> ids[local] = PLAN_KEEP_ID + 1 + i }
        val data = PlanSectionData.of(ids)?.let { PlanSection(it, palette) }
        val plan = object : PlanSections {
            override val size = size
            override val grid = PlanGrid(size)
            override val nonAir = (data?.nonAir ?: 0).toLong()
            override val nonEmptyCount = 1
            override fun nonEmptyIndex(i: Int) = 0
            override fun state(index: Int) = PlanSectionState.READY
            override fun sectionAt(index: Int) = data
        }
        val anchor = PlanAnchor(Level.OVERWORLD, BlockPos.ZERO, Rotation.NONE, Mirror.NONE)
        return BuildSection(0, LongArray(SECTION_WORDS), data, BlockPos.ZERO, anchor, plan, 0L)
    }

    @Test
    fun `CLEAR looks at every cell of the plan box, top layer first`() {
        val s = section(size = Vec3i(3, 2, 2))
        val clear = s.pass(BuildPattern.SCAN).clear
        clear.size shouldBe 12
        clear.take(6).all { planCellLocalY(it) == 1 } shouldBe true
        clear.drop(6).all { planCellLocalY(it) == 0 } shouldBe true
        clear.take(3).toList() shouldBe listOf(planCellLocal(0, 1, 0), planCellLocal(1, 1, 0), planCellLocal(2, 1, 0))
    }

    @Test
    fun `a pass that changed nothing turns deferred cells into blocked ones`() {
        val s = section(0 to Blocks.STONE.defaultBlockState())
        val p = s.pass(BuildPattern.SCAN)
        s.setStatus(0, CellStatus.DEFERRED)
        s.endPass(p)
        s.status(0) shouldBe CellStatus.BLOCKED
        s.stalled shouldBe true
    }

    @Test
    fun `a cell that only a stall blocked is still due until a real block`() {
        val s = section(0 to Blocks.STONE.defaultBlockState())
        s.setStatus(0, CellStatus.DEFERRED)
        s.endPass(s.pass(BuildPattern.SCAN))
        s.hardBlocked(0) shouldBe false
        s.setStatus(0, CellStatus.BLOCKED)
        s.hardBlocked(0) shouldBe true
    }
}
