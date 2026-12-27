package org.shipwrights.enderkinesis.block

import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.core.BlockPos
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.ChunkPos
import org.shipwrights.enderkinesis.EnderkinesisMod

/** S2C: a lattice assembled a ship, so the clients play the sea reveal and the hull outline for it. */
object LatticeAssemblyNetwork {
    val ASSEMBLED: ResourceLocation = EnderkinesisMod.id("lattice_assembled")

    /** [usedLattice] is in shipyard coordinates. The ship is not on the clients yet, so the world [origin] picks them. */
    fun broadcast(level: ServerLevel, origin: BlockPos, shipId: Long, usedLattice: BlockPos) {
        val players = level.chunkSource.chunkMap.getPlayers(ChunkPos(origin), false)
        if (players.isEmpty()) return
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeLong(shipId)
        buf.writeBlockPos(usedLattice)
        buf.writeVarLong(level.gameTime)
        for (player in players) NetworkManager.sendToPlayer(player, ASSEMBLED, FriendlyByteBuf(buf.copy()))
    }
}
