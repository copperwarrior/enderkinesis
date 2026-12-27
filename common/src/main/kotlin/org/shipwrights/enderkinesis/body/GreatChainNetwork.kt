package org.shipwrights.enderkinesis.body

import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import org.shipwrights.enderkinesis.EnderkinesisMod

/** Link body ids only: the client reads each link's pose from its own VS body. */
object GreatChainNetwork {
    val ADDED: ResourceLocation = EnderkinesisMod.id("great_chain/added")
    val REMOVED: ResourceLocation = EnderkinesisMod.id("great_chain/removed")
    val FULL_LIST: ResourceLocation = EnderkinesisMod.id("great_chain/full_list")

    /** S2C: the links whose redstone power changed, as link body id and power. */
    val POWER: ResourceLocation = EnderkinesisMod.id("great_chain/power")

    /** C2S: link key (body id or native link key) and a [GreatChainMining] action, once for each tick of mining. */
    val MINE: ResourceLocation = EnderkinesisMod.id("great_chain/mine")

    /** S2C: link key and crack stage 0..9, or -1 to clear, sent only when the stage changes. */
    val CRACK: ResourceLocation = EnderkinesisMod.id("great_chain/crack")

    /** S2C: the native test chains in the player's view: count, then chain id, end A, end B for each. */
    val NATIVE_LIST: ResourceLocation = EnderkinesisMod.id("great_chain/native_list")

    fun broadcastAdded(level: ServerLevel, ids: LongArray) = broadcast(level, ADDED, ids)

    fun broadcastRemoved(level: ServerLevel, ids: LongArray) = broadcast(level, REMOVED, ids)

    fun sendFullList(player: ServerPlayer, ids: LongArray) {
        NetworkManager.sendToPlayer(player, FULL_LIST, write(ids))
    }

    /** One packet to each of [players]; [GreatChainWatch] picks the players who see the chain. */
    fun sendPower(players: List<ServerPlayer>, ids: LongArray, powers: ByteArray, count: Int) {
        val buf = writePower(ids, powers, count)
        for (player in players) NetworkManager.sendToPlayer(player, POWER, FriendlyByteBuf(buf.copy()))
    }

    fun sendPower(player: ServerPlayer, ids: LongArray, powers: ByteArray, count: Int) {
        NetworkManager.sendToPlayer(player, POWER, writePower(ids, powers, count))
    }

    /** Link ids and powers, the first [count] of each. */
    private fun writePower(ids: LongArray, powers: ByteArray, count: Int): FriendlyByteBuf {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeVarInt(count)
        for (i in 0 until count) {
            buf.writeLong(ids[i])
            buf.writeByte(powers[i].toInt())
        }
        return buf
    }

    fun read(buf: FriendlyByteBuf): LongArray = LongArray(buf.readVarInt()) { buf.readLong() }

    private fun broadcast(level: ServerLevel, packet: ResourceLocation, ids: LongArray) {
        val buf = write(ids)
        for (player in level.players()) NetworkManager.sendToPlayer(player, packet, FriendlyByteBuf(buf.copy()))
    }

    private fun write(ids: LongArray): FriendlyByteBuf {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeVarInt(ids.size)
        for (id in ids) buf.writeLong(id)
        return buf
    }
}
