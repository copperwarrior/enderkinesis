package org.shipwrights.enderkinesis.blockentity

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import org.shipwrights.enderkinesis.barnacle.QuasarWard
import org.shipwrights.enderkinesis.registry.EKBlockEntities

class QuasarOfPurityBlockEntity(pos: BlockPos, state: BlockState) :
    BlockEntity(EKBlockEntities.QUASAR_OF_PURITY.get(), pos, state) {

    /** Disintegrates one warded barnacle per pulse. No drops: Ygann'acuul comes only from a harvested core. */
    fun serverTick(level: ServerLevel, pos: BlockPos) {
        if (!QuasarWard.isPurgePulse(level.gameTime, pos.asLong())) return
        val target = QuasarWard.nearestWardedBarnacle(level, pos) ?: return
        // A normal break: YgannBarnacleBlock.onRemove sends the shrivel death, and the block entity cleans up.
        level.destroyBlock(target, false)
    }
}
