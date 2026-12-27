package org.shipwrights.enderkinesis.entity

import net.minecraft.world.entity.player.Inventory
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.ClickType
import net.minecraft.world.inventory.MerchantContainer
import net.minecraft.world.inventory.MerchantMenu
import net.minecraft.world.item.ItemStack

/**
 * The server menu of a Name Eater trade. The client keeps the vanilla merchant screen, which redraws from each offers
 * packet; this menu lets the server find open Name Eater trades and rejects a stale trade index.
 */
class NameEaterMenu(containerId: Int, inventory: Inventory, val eater: NameEaterEntity) :
    MerchantMenu(containerId, inventory, eater) {

    // The client picks trades by index; after a live update its index may point at a sold-out tag.
    override fun setSelectionHint(index: Int) {
        if (index in 0 until offers.size) super.setSelectionHint(index)
    }

    override fun tryMoveItems(index: Int) {
        val list = offers
        if (index !in 0 until list.size || list[index].isOutOfStock) return
        super.tryMoveItems(index)
    }

    /**
     * A name buy-back gives no tag: any take of a restore result pays and trades through the slot's own onTake, with
     * nothing moved. The server's carried stack stays empty, so the click handler corrects the client's predicted take.
     */
    override fun clicked(slotId: Int, button: Int, clickType: ClickType, player: Player) {
        val result = slots[RESULT_SLOT]
        val offer = (result.container as? MerchantContainer)?.activeOffer
        if (slotId != RESULT_SLOT || offer == null || !offer.isNameRestore()) {
            super.clicked(slotId, button, clickType, player)
            return
        }
        if (clickType in BUY_CLICKS && result.hasItem()) result.onTake(player, ItemStack.EMPTY)
    }

    /** Re-checks the result slot, so a tag that just sold out cannot be taken. */
    fun refreshResult() = slotsChanged(slots[0].container)

    private companion object {
        const val RESULT_SLOT = 2

        // CLONE (creative copy), PICKUP_ALL and QUICK_CRAFT never buy; they fall through to nothing.
        val BUY_CLICKS = setOf(ClickType.PICKUP, ClickType.QUICK_MOVE, ClickType.SWAP, ClickType.THROW)
    }
}
