package org.shipwrights.enderkinesis.item

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.InteractionResultHolder
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.context.UseOnContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import org.shipwrights.enderkinesis.block.OrbOfLinkingSounds
import org.shipwrights.enderkinesis.blockentity.UlderBeamAnchorBlockEntity
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.registry.EKSounds

/** Right-click an orb to select it. Anchors placed or right-clicked after that bend the orb's beams.
 *  Sneak-use on empty space clears the selection. */
class UlderBeamAnchorItem(block: Block, properties: Properties) : BlockItem(block, properties), MarkingItem {

    override val markTarget: Block get() = EKBlocks.ORB_OF_LINKING.get()

    override val glowColor: Int get() = OrbSelection.ORB_GLOW

    override fun marked(stack: ItemStack): OrbSelection? = OrbSelection.read(stack, NBT_ORB)

    override fun forget(stack: ItemStack) = OrbSelection.clear(stack, NBT_ORB)

    override fun use(level: Level, player: Player, hand: InteractionHand): InteractionResultHolder<ItemStack> =
        forgetOnSneakUse(level, player, hand) ?: super.use(level, player, hand)

    override fun useOn(context: UseOnContext): InteractionResult {
        val level = context.level
        val pos = context.clickedPos
        if (level.getBlockState(pos).block !== EKBlocks.ORB_OF_LINKING.get()) return super.useOn(context)
        if (level !is ServerLevel) return InteractionResult.SUCCESS
        OrbSelection.write(context.itemInHand, NBT_ORB, pos, level.dimension().location())
        OrbOfLinkingSounds.play(level, pos, EKSounds.ORB_OF_LINKING_SELECT)
        return InteractionResult.CONSUME
    }

    fun hasSelection(stack: ItemStack): Boolean = marked(stack) != null

    /** Binds the anchor at [anchorPos] to the orb that [stack] selects. Does nothing without a selection. */
    fun bind(level: ServerLevel, anchorPos: BlockPos, stack: ItemStack) {
        if (!hasSelection(stack)) return
        val anchor = level.getBlockEntity(anchorPos) as? UlderBeamAnchorBlockEntity ?: return
        val selection = OrbSelection.readIn(level, stack, NBT_ORB)
        if (selection == null || !anchor.claim(level, selection.pos)) {
            OrbOfLinkingSounds.play(level, anchorPos, EKSounds.ORB_OF_LINKING_REFUSE)
        }
    }

    private companion object {
        const val NBT_ORB = "SelectedOrb"
    }
}
