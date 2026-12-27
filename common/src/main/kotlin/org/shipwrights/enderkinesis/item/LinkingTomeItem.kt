package org.shipwrights.enderkinesis.item

import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.InteractionResultHolder
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.context.UseOnContext
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import org.shipwrights.enderkinesis.block.OrbOfLinkingSounds
import org.shipwrights.enderkinesis.blockentity.OrbOfLinkingBlockEntity
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.registry.EKSounds
import org.valkyrienskies.mod.common.getShipManagingPos

/**
 * Shared base for tomes that wire orb networks together via the send → receiver gesture loop.
 * Under the multi-tome substrate, each orb can participate in any number of tomes' networks at
 * once — this class scopes every operation to its subclass's [tomeKind] so tomes never step
 * on each other.
 *
 *  - **Right-click an orb (no selection)** → select this orb as the SEND end for the next link
 *    *for this tome*. The orb may already be part of other tomes' networks; that's fine.
 *  - **Right-click the same orb again** → clear the tome's selection.
 *  - **Right-click a different orb (with selection)** →
 *    - if the SEND→RECEIVE link for this tome already exists → unlink (toggle off).
 *    - else if the pair passes the 64-block cap and [joinsBodies] → create a fresh link.
 *  - **Sneak-right-click an orb** → drop ALL of this tome's links through the orb (incoming
 *    and outgoing). Other tomes' links through the orb are untouched.
 *  - **Sneak-right-click empty space** → clear the tome's selection.
 *
 * Subclasses contribute:
 *  - [tomeKind] — the [ResourceLocation] identifying this tome's links.
 *  - [writtenBook] — placeholder lore, like every [TomeItem] subclass.
 *  - [joinsBodies] (optional) — true for a tome whose link is a physics joint: it refuses
 *    world↔world and same-ship. The universal same-dim + 64-block checks are separate.
 */
abstract class LinkingTomeItem(properties: Properties) : TomeItem(properties), MarkingItem {

    abstract val tomeKind: ResourceLocation

    override val markTarget: Block get() = EKBlocks.ORB_OF_LINKING.get()

    override val glowColor: Int get() = TomeBeamPalette.colorFor(tomeKind) ?: OrbSelection.ORB_GLOW

    protected open val joinsBodies: Boolean get() = false

    /** The thought that refuses a joint between the two orbs, or null when at least one body can move. */
    private fun bodyRefusal(level: ServerLevel, send: BlockPos, recv: BlockPos): String? {
        if (!joinsBodies) return null
        val sendShip = level.getShipManagingPos(send)
        val recvShip = level.getShipManagingPos(recv)
        return when {
            sendShip == null && recvShip == null -> CANT_WORLD_WORLD
            sendShip?.id == recvShip?.id -> CANT_SAME_SHIP
            else -> null
        }
    }

    override fun useOn(context: UseOnContext): InteractionResult {
        val level = context.level
        val pos = context.clickedPos
        val state = level.getBlockState(pos)
        if (state.block !== EKBlocks.ORB_OF_LINKING.get()) return super.useOn(context)
        val be = level.getBlockEntity(pos) as? OrbOfLinkingBlockEntity ?: return InteractionResult.PASS
        val player = context.player ?: return InteractionResult.PASS
        val tome = context.itemInHand
        val sneak = player.isSecondaryUseActive
        if (level.isClientSide) return InteractionResult.sidedSuccess(true)
        val serverLevel = level as ServerLevel
        return if (sneak) handleSneak(serverLevel, tome, pos, be)
        else handlePlain(serverLevel, player, tome, pos, be)
    }

    /** Sneak-right-click on empty space clears a selection; otherwise right-click opens the pages. */
    override fun use(
        level: Level, player: Player, hand: InteractionHand,
    ): InteractionResultHolder<ItemStack> = forgetOnSneakUse(level, player, hand) ?: super.use(level, player, hand)

    private fun handlePlain(
        level: ServerLevel, player: Player, tome: ItemStack, pos: BlockPos, be: OrbOfLinkingBlockEntity,
    ): InteractionResult {
        val selection = getValidSelection(level, tome)
        return when {
            selection == null -> {
                // Fresh selection. Reject pure-receive orbs — they're committed to the
                // "receiver" direction across every tome they're in, and can't become senders
                // without first being fully unlinked.
                if (be.isPureReceive()) {
                    refuse(level, pos, player)
                    return InteractionResult.sidedSuccess(false)
                }
                setSelectedSend(tome, pos, level.dimension().location())
                OrbOfLinkingSounds.play(level, pos, EKSounds.ORB_OF_LINKING_SELECT)
                InteractionResult.sidedSuccess(false)
            }
            selection.pos == pos -> {
                // Toggle the selection off — useful escape hatch if the player picked wrong.
                forget(tome)
                InteractionResult.sidedSuccess(false)
            }
            else -> {
                val sendBe = level.getBlockEntity(selection.pos) as? OrbOfLinkingBlockEntity
                if (sendBe == null) {
                    forget(tome)
                    return InteractionResult.sidedSuccess(false)
                }
                // The selected orb may have flipped to pure-receive between selection and now
                // (e.g., another player linked to it). Force the player to restart selection.
                if (sendBe.isPureReceive()) {
                    forget(tome)
                    refuse(level, pos, player)
                    return InteractionResult.sidedSuccess(false)
                }
                // Already linked? Toggle off — same gesture both creates and removes a link.
                if (sendBe.hasOutgoingLink(tomeKind, pos)) {
                    sendBe.removeOutgoingLink(level, tomeKind, pos)
                    forget(tome)
                    OrbOfLinkingSounds.play(level, pos, EKSounds.ORB_OF_LINKING_UNLINK)
                    return InteractionResult.sidedSuccess(false)
                }
                // The clicked peer can't already be a sender — making it a receiver here would
                // violate the direction-commitment rule. Keep selection so the player can try
                // a different receiver without re-selecting the send orb.
                if (be.isPureSend()) {
                    refuse(level, pos, player)
                    return InteractionResult.sidedSuccess(false)
                }
                val sendCentre = sendBe.worldCenter() ?: return InteractionResult.sidedSuccess(false)
                val recvCentre = be.worldCenter() ?: return InteractionResult.sidedSuccess(false)
                if (sendCentre.distanceTo(recvCentre) > OrbOfLinkingBlockEntity.MAX_LINK_DISTANCE) {
                    refuse(level, pos, player, TOO_FAR)
                    return InteractionResult.sidedSuccess(false)
                }
                val veto = bodyRefusal(level, sendBe.blockPos, pos)
                if (veto != null) {
                    refuse(level, pos, player, veto)
                    return InteractionResult.sidedSuccess(false)
                }
                if (sendBe.addOutgoingLink(level, tomeKind, pos)) {
                    forget(tome)
                    OrbOfLinkingSounds.playLink(level, pos, tomeKind)
                }
                InteractionResult.sidedSuccess(false)
            }
        }
    }

    private fun handleSneak(
        level: ServerLevel, tome: ItemStack, pos: BlockPos, be: OrbOfLinkingBlockEntity,
    ): InteractionResult {
        val outgoing = be.outgoingPeers(tomeKind).size
        val incoming = be.incomingPeers(tomeKind).size
        if (outgoing == 0 && incoming == 0) {
            forget(tome)
            return InteractionResult.sidedSuccess(false)
        }
        be.removeAllForTome(level, tomeKind)
        forget(tome)
        OrbOfLinkingSounds.play(level, pos, EKSounds.ORB_OF_LINKING_DISMANTLE)
        return InteractionResult.sidedSuccess(false)
    }

    // --- Per-stack selection (NBT) -----------------------------------------------------------

    override fun marked(stack: ItemStack): OrbSelection? = OrbSelection.read(stack, NBT_SEND)

    private fun getValidSelection(level: ServerLevel, stack: ItemStack): OrbSelection? =
        OrbSelection.readIn(level, stack, NBT_SEND)

    private fun setSelectedSend(stack: ItemStack, pos: BlockPos, dim: ResourceLocation) =
        OrbSelection.write(stack, NBT_SEND, pos, dim)

    override fun forget(stack: ItemStack) = OrbSelection.clear(stack, NBT_SEND)

    // --- Helpers -----------------------------------------------------------------------------

    private fun refuse(level: ServerLevel, pos: BlockPos, player: Player, thought: String? = null) {
        thought?.let { player.displayClientMessage(Component.translatable(it).withStyle(ChatFormatting.RED), true) }
        OrbOfLinkingSounds.play(level, pos, EKSounds.ORB_OF_LINKING_REFUSE)
    }

    companion object {
        private const val NBT_SEND = "SelectedSend"
        private const val TOO_FAR = "item.enderkinesis.linking_tome.too_far"
        private const val CANT_SAME_SHIP = "item.enderkinesis.linking_tome.cant_same_ship"
        private const val CANT_WORLD_WORLD = "item.enderkinesis.linking_tome.cant_world_world"
    }
}
