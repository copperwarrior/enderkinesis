package org.shipwrights.enderkinesis.dimension

import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.PlayerEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.player.Player
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.registry.EKEffects
import java.util.UUID
import org.shipwrights.enderkinesis.util.onPlayerPostTick

/**
 * Tells every client which players have Ygann Madness, and at which amplifier, for the signs on the player model.
 * Vanilla does not keep the effect list of a remote player current. Server thread only.
 */
object YgannMadnessVisible {

    /** S2C: replace-all flag, count, then per entry the UUID and the amplifier (-1 = none). */
    val LEVELS: ResourceLocation = EnderkinesisMod.id("ygann_madness/levels")

    const val NONE = -1
    // Madness tops out at level 5; /effect can give up to 255, which a byte would wrap.
    const val MAX_AMP = 4
    const val MAX_ENTRIES = 10_000

    private val announced = Object2IntOpenHashMap<UUID>().apply { defaultReturnValue(NONE) }

    fun init() {
        onPlayerPostTick(::tickPlayer)
        LifecycleEvent.SERVER_STOPPED.register { announced.clear() }
        PlayerEvent.PLAYER_JOIN.register(::sendTable)
        PlayerEvent.PLAYER_QUIT.register { player ->
            if (announced.removeInt(player.uuid) != NONE) broadcast(player, NONE)
        }
    }

    private fun tickPlayer(player: Player) {
        if (player !is ServerPlayer) return
        val amp = player.getEffect(EKEffects.YGANN_MADNESS.get())?.amplifier?.coerceIn(0, MAX_AMP) ?: NONE
        if (announced.getInt(player.uuid) == amp) return
        if (amp == NONE) announced.removeInt(player.uuid) else announced.put(player.uuid, amp)
        broadcast(player, amp)
    }

    private fun broadcast(player: ServerPlayer, amp: Int) {
        for (recipient in player.server.playerList.players) {
            val buf = FriendlyByteBuf(Unpooled.buffer())
            buf.writeBoolean(false)
            buf.writeVarInt(1)
            buf.writeUUID(player.uuid)
            buf.writeByte(amp)
            NetworkManager.sendToPlayer(recipient, LEVELS, buf)
        }
    }

    private fun sendTable(player: ServerPlayer) {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeBoolean(true)
        buf.writeVarInt(announced.size)
        for (entry in announced.object2IntEntrySet()) {
            buf.writeUUID(entry.key)
            buf.writeByte(entry.intValue)
        }
        NetworkManager.sendToPlayer(player, LEVELS, buf)
    }
}
