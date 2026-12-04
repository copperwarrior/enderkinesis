package org.shipwrights.enderkinesis.body

import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import org.shipwrights.enderkinesis.EnderkinesisMod

/** Body ids only: the client reads each concretion's pose from its own VS body. */
object MundaneConcretionNetwork {
    val ADDED: ResourceLocation = EnderkinesisMod.id("mundane_concretion/added")
    val REMOVED: ResourceLocation = EnderkinesisMod.id("mundane_concretion/removed")
    val FULL_LIST: ResourceLocation = EnderkinesisMod.id("mundane_concretion/full_list")

    /** C2S, once for each tick that a player mines a concretion. */
    val MINE: ResourceLocation = EnderkinesisMod.id("mundane_concretion/mine")

    /** C2S, at most once for each tick that the boxes stop the local player. */
    val PUSH: ResourceLocation = EnderkinesisMod.id("mundane_concretion/push")

    fun broadcastAdded(level: ServerLevel, bodyId: Long) = broadcastId(level, ADDED, bodyId)

    fun broadcastRemoved(level: ServerLevel, bodyId: Long) = broadcastId(level, REMOVED, bodyId)

    fun sendFullList(player: ServerPlayer, ids: Collection<Long>) {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeVarInt(ids.size)
        for (id in ids) buf.writeLong(id)
        NetworkManager.sendToPlayer(player, FULL_LIST, buf)
    }

    private fun broadcastId(level: ServerLevel, packet: ResourceLocation, bodyId: Long) {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeLong(bodyId)
        for (player in level.players()) NetworkManager.sendToPlayer(player, packet, FriendlyByteBuf(buf.copy()))
    }
}
