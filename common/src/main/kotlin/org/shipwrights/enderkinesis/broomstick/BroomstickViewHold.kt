package org.shipwrights.enderkinesis.broomstick

import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraft.util.Mth
import org.shipwrights.enderkinesis.EnderkinesisMod

/** The free look of a pilot: the broomstick steers to the held view while the pilot looks around. [BroomstickSeat] keeps it. */
object BroomstickViewHold {

    private val C2S_VIEW_HOLD: ResourceLocation = EnderkinesisMod.id("broomstick/view_hold")

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, C2S_VIEW_HOLD) { buf, ctx ->
            val holds = buf.readBoolean()
            val yaw = if (holds) buf.readFloat() else 0f
            val pitch = if (holds) buf.readFloat() else 0f
            val player = ctx.player as? ServerPlayer ?: return@registerReceiver
            ctx.queue { if (holds) hold(player, yaw, pitch) else release(player) }
        }
    }

    /** Client: the broomstick keeps this view from now on. */
    fun sendHold(yaw: Float, pitch: Float) {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeBoolean(true)
        buf.writeFloat(yaw)
        buf.writeFloat(pitch)
        NetworkManager.sendToServer(C2S_VIEW_HOLD, buf)
    }

    /** Client: the view is back at the held one, and steers again. */
    fun sendRelease() {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeBoolean(false)
        NetworkManager.sendToServer(C2S_VIEW_HOLD, buf)
    }

    internal fun isValid(yaw: Float, pitch: Float): Boolean = yaw.isFinite() && pitch in -MAX_PITCH..MAX_PITCH

    private fun hold(player: ServerPlayer, yaw: Float, pitch: Float) {
        if (isValid(yaw, pitch)) pilotSeat(player)?.holdView(Mth.wrapDegrees(yaw), pitch)
    }

    private fun release(player: ServerPlayer) {
        val seat = pilotSeat(player)?.takeIf { it.holdsView } ?: return
        // The last rotation packet is from the middle of the return, and the head follows it a tick later still.
        player.yRot = seat.heldYaw
        player.xRot = seat.heldPitch
        player.yHeadRot = seat.heldYaw
        seat.releaseView()
    }

    private fun pilotSeat(player: ServerPlayer): BroomstickSeat? =
        (player.vehicle as? BroomstickSeat)?.takeIf { player.isAlive && it.isPilot(player) }

    private const val MAX_PITCH = 90f
}
