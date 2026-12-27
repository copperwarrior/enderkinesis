package org.shipwrights.enderkinesis.item

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.InteractionResultHolder
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.context.UseOnContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import org.shipwrights.enderkinesis.body.GreatChains
import org.shipwrights.enderkinesis.registry.EKBlocks

/** Use on one anchor, then on another, to hang a chain between them. Sneak-use clears the marked anchor. */
class GreatChainItem(properties: Properties) : Item(properties), MarkingItem {

    override val markTarget: Block get() = EKBlocks.GREAT_CHAIN_ANCHOR.get()

    override val glowColor: Int get() = ANCHOR_GLOW

    override fun marked(stack: ItemStack): OrbSelection? = OrbSelection.read(stack, FIRST_KEY)

    override fun forget(stack: ItemStack) = OrbSelection.clear(stack, FIRST_KEY)

    override fun useOn(context: UseOnContext): InteractionResult {
        val player = context.player
        if (player != null && player.isShiftKeyDown) return sneakUse(context.level, player, context.itemInHand)
        if (!context.level.getBlockState(context.clickedPos).`is`(EKBlocks.GREAT_CHAIN_ANCHOR.get())) return InteractionResult.PASS
        val level = context.level as? ServerLevel ?: return InteractionResult.SUCCESS
        selectAnchor(level, player, context.itemInHand, context.clickedPos.immutable())
        return InteractionResult.CONSUME
    }

    override fun use(level: Level, player: Player, hand: InteractionHand): InteractionResultHolder<ItemStack> {
        val stack = player.getItemInHand(hand)
        if (!player.isShiftKeyDown) return InteractionResultHolder.pass(stack)
        sneakUse(level, player, stack)
        return InteractionResultHolder.sidedSuccess(stack, level.isClientSide)
    }

    private fun sneakUse(level: Level, player: Player, stack: ItemStack): InteractionResult {
        if (level !is ServerLevel) return InteractionResult.SUCCESS
        forget(stack)
        return InteractionResult.CONSUME
    }

    private fun selectAnchor(level: ServerLevel, player: Player?, stack: ItemStack, pos: BlockPos) {
        val firstPos = OrbSelection.readIn(level, stack, FIRST_KEY)?.pos
        if (firstPos == null) {
            OrbSelection.write(stack, FIRST_KEY, pos, level.dimension().location())
            return
        }
        if (firstPos == pos) {
            forget(stack)
            return
        }
        val creative = player?.abilities?.instabuild == true
        val available = when {
            creative -> Int.MAX_VALUE
            player != null -> player.inventory.countItem(this)
            else -> stack.count
        }
        val outcome = GreatChains.link(level, firstPos, pos, available)
        if (outcome.failure != null) {
            outcome.error?.let { player?.displayClientMessage(it, true) }
            // The clicked block is an anchor, so the marked one is gone.
            if (outcome.failure == GreatChains.GONE) forget(stack)
            return
        }
        forget(stack)
        if (!creative) pay(player, stack, outcome.cost)
    }

    /** The held stack pays first; the rest comes from the inventory. */
    private fun pay(player: Player?, stack: ItemStack, cost: Int) {
        val fromHand = minOf(cost, stack.count)
        stack.shrink(fromHand)
        val rest = cost - fromHand
        if (rest > 0 && player != null) {
            val taken = player.inventory.clearOrCountMatchingItems({ it.`is`(this) }, rest, player.inventoryMenu.craftSlots)
            if (taken != rest) LOG.warn("Great Chain payment took {} of {}", taken, rest)
        }
    }

    private companion object {
        val LOG: org.slf4j.Logger = com.mojang.logging.LogUtils.getLogger()
        const val FIRST_KEY = "great_chain_first"
        /** The average colour of the anchor texture, at full brightness. */
        const val ANCHOR_GLOW = 0x92FFD4
    }
}
