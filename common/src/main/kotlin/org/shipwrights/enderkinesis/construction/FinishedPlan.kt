package org.shipwrights.enderkinesis.construction

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.LevelReader
import net.minecraft.world.level.LightLayer
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.Mirror
import net.minecraft.world.level.block.Rotation
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate
import net.minecraft.world.level.material.FluidState

/**
 * The world as it will be when [plan] is built at [anchor]: plan cells read as the plan (air included), structure void
 * and cells outside the box read the real [level]. Light reads as dark, as the finished build's light is unknown.
 */
class FinishedPlan(private val level: ServerLevel, private val plan: PlanSections, private val anchor: PlanAnchor) :
    LevelReader by level {

    private val unRotation = when (anchor.rotation) {
        Rotation.CLOCKWISE_90 -> Rotation.COUNTERCLOCKWISE_90
        Rotation.COUNTERCLOCKWISE_90 -> Rotation.CLOCKWISE_90
        else -> anchor.rotation
    }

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
        val local = StructureTemplate.transform(
            StructureTemplate.transform(pos.subtract(anchor.pos), Mirror.NONE, unRotation, BlockPos.ZERO),
            anchor.mirror, Rotation.NONE, BlockPos.ZERO,
        )
        val size = plan.size
        if (local.x !in 0 until size.x || local.y !in 0 until size.y || local.z !in 0 until size.z) return level.getBlockState(pos)
        if (plan.isKeep(local.x, local.y, local.z)) return level.getBlockState(pos)
        return plan.stateAt(local.x, local.y, local.z)?.let(anchor::cellWorldState) ?: Blocks.AIR.defaultBlockState()
    }

    override fun getFluidState(pos: BlockPos): FluidState = getBlockState(pos).fluidState

    // Block entities of the finished build do not exist yet.
    override fun getBlockEntity(pos: BlockPos): BlockEntity? = null

    override fun getBrightness(lightType: LightLayer, pos: BlockPos): Int = 0

    override fun getRawBrightness(pos: BlockPos, amount: Int): Int = 0

    override fun getMaxLocalRawBrightness(pos: BlockPos): Int = 0

    override fun getMaxLocalRawBrightness(pos: BlockPos, amount: Int): Int = 0
}
