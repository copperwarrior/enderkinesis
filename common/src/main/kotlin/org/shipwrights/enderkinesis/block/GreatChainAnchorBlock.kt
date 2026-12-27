package org.shipwrights.enderkinesis.block

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.RandomSource
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock
import net.minecraft.world.level.block.state.BlockBehaviour
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.StateDefinition
import net.minecraft.world.level.block.state.properties.AttachFace
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.phys.shapes.CollisionContext
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GreatChainStapleMeasure
import org.shipwrights.enderkinesis.body.GreatChainSignal
import org.shipwrights.enderkinesis.body.GreatChains
import org.shipwrights.enderkinesis.body.StapleFrame
import org.shipwrights.enderkinesis.body.stapleFrameAt
import org.shipwrights.enderkinesis.util.ShipMoves
import org.shipwrights.enderkinesis.util.ancriteDust

/** The staple axes of one anchor state: [out] from the plate, [across] along the top bar, [normal] through the hole. */
class StapleAxes(val out: Direction, val across: Direction, val normal: Direction)

/** The blockstate rotations in great_chain_anchor.json turn the floor model's Y, Z and X axes to these. */
fun stapleAxes(face: AttachFace, facing: Direction): StapleAxes = when (face) {
    AttachFace.FLOOR -> StapleAxes(Direction.UP, facing, facing.clockWise)
    AttachFace.CEILING -> StapleAxes(Direction.DOWN, facing, facing.clockWise)
    AttachFace.WALL -> StapleAxes(facing, Direction.UP, facing.clockWise)
}

/** The staple of the anchor at [pos], in the frame of [pos]: world, or the shipyard of the ship there. */
fun stapleFrame(pos: BlockPos, state: BlockState): StapleFrame {
    val axes = stapleAxes(state.getValue(FaceAttachedHorizontalDirectionalBlock.FACE), state.getValue(FaceAttachedHorizontalDirectionalBlock.FACING))
    return stapleFrameAt(Vector3d(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5), axes.out.toVector(), axes.across.toVector(), axes.normal.toVector())
}

private fun Direction.toVector() = Vector3d(stepX.toDouble(), stepY.toDouble(), stepZ.toDouble())

class GreatChainAnchorBlock(properties: BlockBehaviour.Properties) : FaceAttachedHorizontalDirectionalBlock(properties) {

    init {
        registerDefaultState(stateDefinition.any().setValue(FACE, AttachFace.FLOOR).setValue(FACING, Direction.NORTH).setValue(POWER, 0))
    }

    override fun createBlockStateDefinition(builder: StateDefinition.Builder<Block, BlockState>) {
        builder.add(FACE, FACING, POWER)
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun getShape(state: BlockState, level: BlockGetter, pos: BlockPos, context: CollisionContext): VoxelShape =
        SHAPES.getValue(state.getValue(FACE)).getValue(state.getValue(FACING))

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun isSignalSource(state: BlockState): Boolean = true

    /** Weak signal on every face but the plate side. [side] points from the reader to this block. */
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun getSignal(state: BlockState, level: BlockGetter, pos: BlockPos, side: Direction): Int {
        val out = stapleAxes(state.getValue(FACE), state.getValue(FACING)).out
        return if (side == out) 0 else state.getValue(POWER)
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun neighborChanged(
        state: BlockState, level: Level, pos: BlockPos,
        neighborBlock: Block, neighborPos: BlockPos, isMoving: Boolean,
    ) {
        super.neighborChanged(state, level, pos, neighborBlock, neighborPos, isMoving)
        if (level is ServerLevel) GreatChainSignal.refresh(level, pos)
    }

    // A random tick heals power that an unloaded far end left behind.
    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun isRandomlyTicking(state: BlockState): Boolean = state.getValue(POWER) > 0

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun randomTick(state: BlockState, level: ServerLevel, pos: BlockPos, random: RandomSource) {
        GreatChainSignal.refresh(level, pos)
    }

    override fun animateTick(state: BlockState, level: Level, pos: BlockPos, random: RandomSource) {
        val power = state.getValue(POWER)
        if (power == 0) return
        val out = stapleAxes(state.getValue(FACE), state.getValue(FACING)).out
        level.addParticle(
            ancriteDust(power),
            pos.x + 0.5 + out.stepX * 0.3 + (random.nextDouble() - 0.5) * 0.3,
            pos.y + 0.5 + out.stepY * 0.3 + (random.nextDouble() - 0.5) * 0.3,
            pos.z + 0.5 + out.stepZ * 0.3 + (random.nextDouble() - 0.5) * 0.3,
            0.0, 0.0, 0.0,
        )
    }

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun onRemove(state: BlockState, level: Level, pos: BlockPos, newState: BlockState, movedByPiston: Boolean) {
        // A VS2 move clears the old cell before it places the new one; the chain tick finds the anchor gone later.
        if (level is ServerLevel && !state.`is`(newState.block) && !ShipMoves.isMovingBlocks(level)) {
            GreatChains.onAnchorRemoved(level, pos)
        }
        super.onRemove(state, level, pos, newState, movedByPiston)
    }

    companion object {
        val POWER = BlockStateProperties.POWER

        /** The base only: VS2 would turn the whole model into a full cube. The staple loop is a VS body (GreatChainStaples). */
        private val SHAPES: Map<AttachFace, Map<Direction, VoxelShape>> = AttachFace.entries.associateWith { face ->
            Direction.Plane.HORIZONTAL.associateWith { facing -> greatChainAnchorShape(stapleAxes(face, facing)) }
        }
    }
}

/** The anchor base cuboids turned to [axes]. Model pixel x, y, z run along normal, out, across about the block centre. */
internal fun greatChainAnchorShape(axes: StapleAxes): VoxelShape {
    fun turn(x: Double, y: Double, z: Double): Vector3d =
        Vector3d(8.0, 8.0, 8.0)
            .fma(x - 8.0, axes.normal.toVector())
            .fma(y - 8.0, axes.out.toVector())
            .fma(z - 8.0, axes.across.toVector())
    var shape = Shapes.empty()
    for (c in GreatChainStapleMeasure.baseCuboids) {
        val a = turn(c[0], c[1], c[2])
        val b = turn(c[3], c[4], c[5])
        val lo = Vector3d(a).min(b).div(16.0)
        val hi = Vector3d(a).max(b).div(16.0)
        shape = Shapes.or(shape, Shapes.box(lo.x, lo.y, lo.z, hi.x, hi.y, hi.z))
    }
    return shape.optimize()
}
