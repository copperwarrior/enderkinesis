package org.shipwrights.enderkinesis.dimension

import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.PlayerEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.dimension.tendril.YgannTendrilRise
import org.shipwrights.enderkinesis.util.onServerPostTick

/**
 * Sends each Ygann sea event start to all players, and the running event to each player that joins.
 * All players get it, because the Absent effect shows the Ygann sky in other dimensions too.
 */
object YgannSeaEventServer {

    /**
     * S2C: VarInt event (0 = none, else ordinal + 1), VarLong start game tick, Long seed,
     * Boolean placed, then if placed Double originX, originZ, axisX, axisZ,
     * then VarInt tendril count and for each Double x, z, Float height (Tendril Rise only, else 0),
     * then the Lantern Rise tear regions ([YgannTearServer.write]).
     */
    val STATE_PACKET: ResourceLocation = EnderkinesisMod.id("ygann_sea_event/state")

    // Server thread only. A new scheduler at each server start, so a forced event cannot leak into the next world.
    private var scheduler = YgannSeaEventScheduler()

    // The Deep Drum is placed here, not per client, so its push lands where every player sees the swells.
    private val placement = SeaEventPlacement()
    private var placed = false
    private var placer: ServerPlayer? = null

    fun init() {
        LifecycleEvent.SERVER_STARTING.register {
            scheduler = YgannSeaEventScheduler()
            YgannTearServer.stop()
            placed = false
            placer = null
            YgannDeepDrumShock.reset()
        }
        onServerPostTick(::tick)
        PlayerEvent.PLAYER_JOIN.register(::send)
    }

    private fun tick(server: MinecraftServer) {
        val level = server.getLevel(YgannAbyss.LEVEL_KEY) ?: return
        val now = level.gameTime
        if (scheduler.update(now, level.players().isNotEmpty())) {
            if (scheduler.event == YgannSeaEvent.TENDRIL_RISE) {
                YgannTendrilRise.start(level, scheduler.seed, scheduler.startTick, placer)
            }
            if (scheduler.event == YgannSeaEvent.LANTERN_RISE) {
                YgannTearServer.start(level, scheduler.seed, scheduler.startTick, placer)
            } else {
                YgannTearServer.stop()
            }
            place(level.players())
            for (player in server.playerList.players) send(player)
        } else if (scheduler.event == null) {
            YgannTearServer.stop()
        }
        if (scheduler.event == YgannSeaEvent.LANTERN_RISE && YgannTearServer.tick(level, now)) {
            for (player in server.playerList.players) send(player)
        }
        val tendrils = YgannTendrilRise.running
        if (tendrils != null && (scheduler.event != YgannSeaEvent.TENDRIL_RISE || scheduler.startTick != tendrils.startTick)) {
            YgannTendrilRise.stop(server)
        }
        if (scheduler.event == YgannSeaEvent.DEEP_DRUM && placed) {
            YgannDeepDrumShock.tick(level, placement, scheduler.startTick, now)
        }
    }

    /** The Drum goes ahead of the player who forced it, else of the first player in the Abyss, as on the client. */
    private fun place(abyssPlayers: List<ServerPlayer>) {
        val event = scheduler.event
        val who = placer?.takeIf { it in abyssPlayers } ?: abyssPlayers.firstOrNull()
        placer = null
        placed = event == YgannSeaEvent.DEEP_DRUM && who != null
        if (placed && event != null && who != null) placement.place(event, who.x, who.z, who.yRot)
    }

    /** Debug command: [event] starts now for all players, placed ahead of [player] when it is in the Abyss. */
    fun start(server: MinecraftServer, event: YgannSeaEvent, player: ServerPlayer?): Boolean {
        val now = server.getLevel(YgannAbyss.LEVEL_KEY)?.gameTime ?: return false
        scheduler.force(event, now, server.overworld().random.nextLong())
        placer = player
        return true
    }

    private fun send(player: ServerPlayer) {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        val event = scheduler.event
        buf.writeVarInt(if (event == null) 0 else event.ordinal + 1)
        buf.writeVarLong(scheduler.startTick)
        buf.writeLong(scheduler.seed)
        val sendPlacement = placed && event == YgannSeaEvent.DEEP_DRUM
        buf.writeBoolean(sendPlacement)
        if (sendPlacement) {
            buf.writeDouble(placement.originX)
            buf.writeDouble(placement.originZ)
            buf.writeDouble(placement.axisX)
            buf.writeDouble(placement.axisZ)
        }
        if (event == YgannSeaEvent.TENDRIL_RISE) YgannTendrilRise.write(buf) else buf.writeVarInt(0)
        YgannTearServer.write(buf)
        NetworkManager.sendToPlayer(player, STATE_PACKET, buf)
    }
}
