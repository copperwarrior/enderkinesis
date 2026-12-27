package org.shipwrights.enderkinesis.block

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.item.context.BlockPlaceContext
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.EntityBlock
import net.minecraft.world.level.block.Mirror
import net.minecraft.world.level.block.Rotation
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.BlockEntityTicker
import net.minecraft.world.level.block.entity.BlockEntityType
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.StateDefinition
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.DirectionProperty
import net.minecraft.world.phys.shapes.CollisionContext
import net.minecraft.world.phys.shapes.VoxelShape
import org.shipwrights.enderkinesis.blockentity.QuasarOfPurityBlockEntity
import org.shipwrights.enderkinesis.registry.EKBlockEntities

/** Wards its ship hull from Ygann barnacles. FACING points away from the support, end-rod style. */
class QuasarOfPurityBlock(props: Properties) : Block(props), EntityBlock {

    init {
        registerDefaultState(stateDefinition.any().setValue(FACING, Direction.UP))
    }

    override fun createBlockStateDefinition(builder: StateDefinition.Builder<Block, BlockState>) {
        builder.add(FACING)
    }

    @Suppress("OVERRIDE_DEPRECATION") // Forced by vanilla 1.20.1.
    override fun rotate(state: BlockState, rotation: Rotation): BlockState = state.rotateFacing(rotation)

    @Suppress("OVERRIDE_DEPRECATION") // Forced by vanilla 1.20.1.
    override fun mirror(state: BlockState, mirror: Mirror): BlockState = state.mirrorFacing(mirror)

    override fun getStateForPlacement(context: BlockPlaceContext): BlockState =
        defaultBlockState().setValue(FACING, context.clickedFace)

    @Suppress("OVERRIDE_DEPRECATION")
    override fun getShape(
        state: BlockState, level: BlockGetter, pos: BlockPos, context: CollisionContext,
    ): VoxelShape = SHAPES.getValue(state.getValue(FACING))

    override fun newBlockEntity(pos: BlockPos, state: BlockState): BlockEntity =
        QuasarOfPurityBlockEntity(pos, state)

    @Suppress("UNCHECKED_CAST")
    override fun <T : BlockEntity> getTicker(
        level: Level, state: BlockState, type: BlockEntityType<T>,
    ): BlockEntityTicker<T>? {
        if (level.isClientSide || type != EKBlockEntities.QUASAR_OF_PURITY.get()) return null
        val ticker = BlockEntityTicker<QuasarOfPurityBlockEntity> { lvl, pos, _, be ->
            be.serverTick(lvl as ServerLevel, pos)
        }
        return ticker as BlockEntityTicker<T>
    }

    companion object {
        val FACING: DirectionProperty = BlockStateProperties.FACING

        private val SHAPES: Map<Direction, VoxelShape> = mapOf(
            Direction.UP to box(5.0, 0.0, 5.0, 11.0, 11.0, 11.0),
            Direction.DOWN to box(5.0, 5.0, 5.0, 11.0, 16.0, 11.0),
            Direction.NORTH to box(5.0, 5.0, 5.0, 11.0, 11.0, 16.0),
            Direction.SOUTH to box(5.0, 5.0, 0.0, 11.0, 11.0, 11.0),
            Direction.EAST to box(0.0, 5.0, 5.0, 11.0, 11.0, 11.0),
            Direction.WEST to box(5.0, 5.0, 5.0, 16.0, 11.0, 11.0),
        )
    }
}
