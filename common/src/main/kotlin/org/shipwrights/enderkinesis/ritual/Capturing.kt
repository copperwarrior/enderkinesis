package org.shipwrights.enderkinesis.ritual

import net.minecraft.sounds.SoundSource
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.vine.LOG
import org.shipwrights.enderkinesis.vine.startVineStrike

/** Ritual of Capturing: Woggak Vines strike from the ground near the hit ship and hold it. */
object Capturing : RitualEffect {

    override fun resolve(context: RitualContext, offered: List<ItemStack>): ItemStack? {
        val level = context.level
        val shipId = context.targetShip ?: return null
        if (!level.startVineStrike(shipId)) {
            LOG.warn("Ritual of Capturing at {}: no block near ship {} gives a vine", context.center, shipId)
            return null
        }
        // As a pedestal rite closes: the center goes out, so one lighting fires the circle once.
        val state = level.getBlockState(context.center)
        if (state.hasProperty(BlockStateProperties.LIT)) level.setBlock(context.center, state.setValue(BlockStateProperties.LIT, false), Block.UPDATE_ALL_IMMEDIATE)
        level.playSound(
            null, context.center.x + 0.5, context.center.y + 0.5, context.center.z + 0.5,
            EKSounds.WOHLON_RITUAL_COMPLETE.get(), SoundSource.BLOCKS, 2f, 1f,
        )
        return ItemStack.EMPTY
    }
}
