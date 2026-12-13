package org.shipwrights.enderkinesis.construction

import net.minecraft.core.BlockPos
import net.minecraft.world.level.LevelReader
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.FluidState

/**
 * The world as it will be when [plan] is built at [anchor]: plan cells read as the plan (air included), structure void
 * and cells outside the box read the real [level]. Light reads as dark, as the finished build's light is unknown.
 */
class FinishedPlan(private val level: LevelReader, private val plan: PlanSections, private val anchor: PlanAnchor) :
    LevelReader by level {

    private val skyCell = BlockPos.MutableBlockPos()

    /**
     * The user's rule: a plan cell is skipped only when its block's own survival rule fails in the finished plan
     * (a plant over plan air). A floating block with no survival rule is still built.
     */
    fun cannotStand(x: Int, y: Int, z: Int): Boolean {
        if (plan.isKeep(x, y, z)) return false
        val raw = plan.stateAt(x, y, z) ?: return false
        if (raw.planCost() !is PlanCost.Items) return false
        return !anchor.cellWorldState(raw).canSurvive(this, anchor.cellWorldPos(BlockPos(x, y, z)))
    }

    override fun getBlockState(pos: BlockPos): BlockState {
        val packed = planLocal(anchor, pos.x, pos.z)
        val x = planLocalX(packed)
        val y = pos.y - anchor.pos.y
        val z = planLocalZ(packed)
        val size = plan.size
        if (x !in 0 until size.x || y !in 0 until size.y || z !in 0 until size.z) return level.getBlockState(pos)
        if (plan.isKeep(x, y, z)) return level.getBlockState(pos)
        return plan.stateAt(x, y, z)?.let(anchor::cellWorldState) ?: Blocks.AIR.defaultBlockState()
    }

    // The delegate would read these from the live world: chorus survival asks isEmptyBlock, crops fall back to canSeeSky.
    override fun isEmptyBlock(pos: BlockPos): Boolean = getBlockState(pos).isAir

    /** No plan or kept block over [pos] up to the plan's top, and open sky over that in the real world. */
    override fun canSeeSky(pos: BlockPos): Boolean {
        val top = anchor.pos.y + plan.size.y - 1
        for (y in pos.y + 1..top) {
            if (!getBlockState(skyCell.set(pos.x, y, pos.z)).isAir) return false
        }
        return level.canSeeSky(skyCell.set(pos.x, if (pos.y >= top) pos.y else top + 1, pos.z))
    }

    override fun getFluidState(pos: BlockPos): FluidState = getBlockState(pos).fluidState

    // Block entities of the finished build do not exist yet.
    override fun getBlockEntity(pos: BlockPos): BlockEntity? = null

    override fun getBrightness(lightType: LightLayer, pos: BlockPos): Int = 0

    override fun getRawBrightness(pos: BlockPos, amount: Int): Int = 0

    override fun getMaxLocalRawBrightness(pos: BlockPos): Int = 0

    override fun getMaxLocalRawBrightness(pos: BlockPos, amount: Int): Int = 0
}
