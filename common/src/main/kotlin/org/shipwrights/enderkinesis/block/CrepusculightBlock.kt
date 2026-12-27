package org.shipwrights.enderkinesis.block

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.shapes.CollisionContext
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.CrepusculightChains
import org.shipwrights.enderkinesis.util.ShipMoves

/** One model for every placement: under a block its top chain meets the ceiling, so it looks hung there. */
class CrepusculightBlock(properties: Properties) : Block(properties) {

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun getShape(state: BlockState, level: BlockGetter, pos: BlockPos, context: CollisionContext): VoxelShape = SHAPE

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // Forced by vanilla 1.20.1.
    override fun onRemove(state: BlockState, level: Level, pos: BlockPos, newState: BlockState, movedByPiston: Boolean) {
        // A VS2 move clears the old cell before it places the new one; the lamp tick finds the block gone later.
        if (level is ServerLevel && !state.`is`(newState.block) && !ShipMoves.isMovingBlocks(level)) {
            CrepusculightChains.onLampRemoved(level, pos)
        }
        super.onRemove(state, level, pos, newState, movedByPiston)
    }

    companion object {
        // Glass body and cap only: VS2 makes a block with more boxes a full cube.
        private val SHAPE: VoxelShape = Shapes.or(
            Block.box(3.0, 0.0, 3.0, 13.0, 11.0, 13.0),
            Block.box(2.0, 10.0, 2.0, 14.0, 13.0, 14.0),
        )

        /** Centre of the model's top loop (its cross planes span 14..16 px), where the mini-chains are pinned. */
        const val LOOP_Y = 15.0 / 16.0

        fun loop(pos: BlockPos, out: Vector3d): Vector3d = out.set(pos.x + 0.5, pos.y + LOOP_Y, pos.z + 0.5)
    }
}
