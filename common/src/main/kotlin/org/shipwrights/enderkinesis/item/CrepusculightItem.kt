package org.shipwrights.enderkinesis.item

import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResultHolder
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.BlockItem
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import org.shipwrights.enderkinesis.body.CrepusculightHang
import org.shipwrights.enderkinesis.body.NO_GREAT_CHAIN_LINK
import org.shipwrights.enderkinesis.client.GreatChainPick

/** Places as a block; used on a Great Chain link, it hangs from that link as its own ship. */
class CrepusculightItem(block: Block, properties: Properties) : BlockItem(block, properties) {

    // A link hit is a MISS, so vanilla calls use, not useOn; only the client knows which link is under the crosshair.
    override fun use(level: Level, player: Player, hand: InteractionHand): InteractionResultHolder<ItemStack> {
        val stack = player.getItemInHand(hand)
        if (!level.isClientSide) return InteractionResultHolder.pass(stack)
        val key = GreatChainPick.targetKey()
        if (key == NO_GREAT_CHAIN_LINK) return InteractionResultHolder.pass(stack)
        CrepusculightHang.send(key, hand)
        return InteractionResultHolder.success(stack)
    }
}
