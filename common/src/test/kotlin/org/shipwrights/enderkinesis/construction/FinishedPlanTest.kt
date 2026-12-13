package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.Vec3i
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.Level
import net.minecraft.world.level.LevelReader
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.Mirror
import net.minecraft.world.level.block.Rotation
import net.minecraft.world.level.block.state.BlockState
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FinishedPlanTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    // Lazy: a field would read Blocks in the constructor, before bootstrap() runs.
    private val stone by lazy { Blocks.STONE.defaultBlockState() }

    /** A 1 x 3 x 1 plan at the origin, air but for [blocks] (plan y to state), over a live world of stone and open sky. */
    private fun finished(vararg blocks: Pair<Int, BlockState>): Pair<FinishedPlan, LevelReader> {
        val size = Vec3i(1, 3, 1)
        val palette = arrayOf(Blocks.AIR.defaultBlockState(), Blocks.STRUCTURE_VOID.defaultBlockState()) + blocks.map { it.second }
        val ids = IntArray(PLAN_SECTION_CELLS)
        blocks.forEachIndexed { i, (y, _) -> ids[cellIndex(0, y, 0)] = PLAN_KEEP_ID + 1 + i }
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
        val live = mockk<LevelReader>(relaxed = true)
        every { live.getBlockState(any()) } returns stone
        every { live.isEmptyBlock(any()) } returns false
        every { live.canSeeSky(any()) } returns true
        val anchor = PlanAnchor(Level.OVERWORLD, BlockPos.ZERO, Rotation.NONE, Mirror.NONE)
        return FinishedPlan(live, plan, anchor) to live
    }

    @Test
    fun `a plan air cell is empty though the live world holds a block there`() {
        val (plan, _) = finished(2 to stone)
        plan.isEmptyBlock(BlockPos(0, 1, 0)) shouldBe true
        plan.isEmptyBlock(BlockPos(0, 2, 0)) shouldBe false
    }

    @Test
    fun `a plan block overhead hides the sky`() {
        val (plan, _) = finished(2 to stone)
        plan.canSeeSky(BlockPos(0, 0, 0)) shouldBe false
    }

    @Test
    fun `with plan air overhead the sky is read over the plan's top in the live world`() {
        // One plan block, so the section is not empty: an empty section reads as structure void.
        val (plan, live) = finished(0 to stone)
        plan.canSeeSky(BlockPos(0, 0, 0)) shouldBe true
        verify { live.canSeeSky(BlockPos(0, 3, 0)) }
    }
}
