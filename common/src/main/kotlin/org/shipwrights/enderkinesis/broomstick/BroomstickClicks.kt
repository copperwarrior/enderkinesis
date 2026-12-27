package org.shipwrights.enderkinesis.broomstick

import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.PlayerEvent
import dev.architectury.networking.NetworkManager
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.network.ServerGamePacketListenerImpl
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.block.state.BlockState
import org.joml.Vector3d
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.valkyrienskies.core.api.util.GameTickOnly
import java.util.UUID

/** What a right click on a broomstick block does when no block and no item used it. */
internal enum class BroomstickLastStep {
    NONE, RIDE, PICK_UP;

    companion object {
        /** [cooldown]: a held item would have taken the click but for its cooldown. */
        fun of(sneaking: Boolean, riding: Boolean, blockHasAction: Boolean, cooldown: Boolean): BroomstickLastStep = when {
            cooldown -> NONE
            sneaking -> PICK_UP
            riding || blockHasAction -> NONE
            else -> RIDE
        }

        fun of(player: Player, state: BlockState): BroomstickLastStep = of(
            sneaking = player.isSecondaryUseActive,
            riding = player.isPassenger,
            blockHasAction = BroomstickShips.hasAction(state),
            cooldown = InteractionHand.entries.any { player.cooldowns.isOnCooldown(player.getItemInHand(it).item) },
        )
    }
}

/**
 * Riding and picking up come last: the client asks for them only after its whole click passed, for both hands. The
 * request names no block. The server takes the block from its own record, which holds only clicks that passed there too.
 */
@OptIn(GameTickOnly::class) // Packets of the game connection are handled on the server thread.
object BroomstickClicks {

    val C2S_PASSED: ResourceLocation = EnderkinesisMod.id("broomstick/click_passed")

    // Server thread only: the broomstick block of each player's last click, while nothing has used that click.
    private val passed = HashMap<UUID, BlockPos>()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, C2S_PASSED) { _, ctx ->
            val player = ctx.player as? ServerPlayer ?: return@registerReceiver
            ctx.queue { lastStep(player) }
        }
        PlayerEvent.PLAYER_QUIT.register { player -> passed.remove(player.uuid) }
        LifecycleEvent.SERVER_STOPPED.register { _ -> passed.clear() }
    }

    /** Called with the result of each use on a block. A click starts with the main hand. */
    @JvmStatic
    fun onUseItemOn(player: ServerPlayer, hand: InteractionHand, pos: BlockPos, result: InteractionResult) {
        val onBroomstick = BroomstickShips.isBroomstick(player.level(), pos)
        // The client may have placed the block and taken it from its stack; vanilla sends back only the block.
        if (result == InteractionResult.FAIL && onBroomstick) player.inventoryMenu.sendAllDataToRemote()
        val fresh = hand == InteractionHand.MAIN_HAND && onBroomstick
        if (result == InteractionResult.PASS && (fresh || passed[player.uuid] == pos)) passed[player.uuid] = pos.immutable()
        else passed.remove(player.uuid)
    }

    /** Called with the result of each use of an item in the air. Vanilla lets a FAIL go on to the other hand. */
    @JvmStatic
    fun onUseItem(player: ServerPlayer, result: InteractionResult) {
        if (result.consumesAction()) passed.remove(player.uuid)
    }

    private fun lastStep(player: ServerPlayer) {
        val pos = passed.remove(player.uuid) ?: return
        val level = player.serverLevel()
        val ship = BroomstickGuard.broomstickAt(level, pos) ?: return
        // The clicked block, maybe the last one, can be gone by now.
        val state = level.loadedBlockState(pos)
        if (state.isAir || !player.isAlive || player.isSpectator) return
        // The request can come later than the click that vanilla checked.
        val at = ship.shipToWorld.transformPosition(Vector3d(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5))
        if (player.eyePosition.distanceToSqr(at.x, at.y, at.z) > ServerGamePacketListenerImpl.MAX_INTERACTION_DISTANCE) return
        val done = when (BroomstickLastStep.of(player, state)) {
            BroomstickLastStep.NONE -> false
            BroomstickLastStep.RIDE -> BroomstickShips.ride(player, level, ship)
            BroomstickLastStep.PICK_UP -> BroomstickStorage.pickUp(player, level, ship)
        }
        // The client does not know the answer, so the server swings the hand for it too.
        if (done) player.swing(InteractionHand.MAIN_HAND, true)
    }
}
