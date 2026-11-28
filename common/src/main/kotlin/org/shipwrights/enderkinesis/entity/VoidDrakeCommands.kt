package org.shipwrights.enderkinesis.entity

import dev.architectury.event.EventResult
import dev.architectury.event.events.common.InteractionEvent
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.player.Player

/**
 * The owner's next block click while a drake waits in command mode picks its breath target. Both sides cancel the
 * click: the client so that it predicts no block use, the server so that the block and the item do nothing.
 */
object VoidDrakeCommands {
    fun init() {
        InteractionEvent.RIGHT_CLICK_BLOCK.register(::onRightClickBlock)
    }

    @Suppress("UNUSED_PARAMETER") // Shape fixed by InteractionEvent.RightClickBlock.
    private fun onRightClickBlock(player: Player, hand: InteractionHand, pos: BlockPos, face: Direction): EventResult {
        val drake = waitingDrake(player) ?: return EventResult.pass()
        if (!player.level().isClientSide) drake.commandBreath(player, pos, face)
        // Fabric sends the use packet on SUCCESS, so the server hears the click too.
        return EventResult.interruptTrue()
    }

    private fun waitingDrake(player: Player): VoidDrakeEntity? {
        val near = player.level().getEntitiesOfClass(
            VoidDrakeEntity::class.java, player.boundingBox.inflate(SEARCH),
        ) { it.commanderId == player.uuid }
        return near.firstOrNull()
    }

    private const val SEARCH = 32.0
}
