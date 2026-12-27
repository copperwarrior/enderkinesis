package org.shipwrights.enderkinesis.broomstick

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.util.onServerPostTick
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Holds on broomstick ships that just jumped (picked up, or put down elsewhere). A client may have sent movement
 * relative to the ship before it knew of the jump, and may stand on it again until the new place reaches it.
 *
 * - Client hold: from the release packet until the client sees the ship leave the place it jumped from. While it holds,
 *   no entity stands on the ship as VS2 counts it. Then the client sends an ack.
 * - Server hold, per player: from the release packet until that player's ack. The connection keeps order, so every
 *   ship-relative packet sent before the ack has come in by then; VS2 drops those packets while the hold lasts.
 *
 * A tick cap ends a hold whose signal never came, with a log line.
 */
object BroomstickRelease {

    private val LOG = LogUtils.getLogger()

    val S2C_RELEASE: ResourceLocation = EnderkinesisMod.id("broomstick/release_ship")
    val C2S_ACK: ResourceLocation = EnderkinesisMod.id("broomstick/release_ack")

    /** Safety net only: the ack normally comes within a few ticks. */
    private const val CAP_TICKS = 200
    /** Blocks the ship must be from its old place before the client counts the jump as seen. */
    private const val MOVED = 1.0

    private class ClientHold(val fromX: Double, val fromY: Double, val fromZ: Double) {
        var ticks = 0
    }

    // Server thread only: ship id to the players whose ack it waits for, with the ticks waited.
    private val serverHolds = HashMap<Long, HashMap<UUID, Int>>()

    // Written by the client network and render threads, read by the server thread in single player.
    private val clientHolds = ConcurrentHashMap<Long, ClientHold>()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, C2S_ACK) { buf, ctx ->
            val shipId = buf.readLong()
            val player = ctx.player as? ServerPlayer ?: return@registerReceiver
            ctx.queue { serverHolds[shipId]?.let { it.remove(player.uuid); if (it.isEmpty()) serverHolds.remove(shipId) } }
        }
        onServerPostTick { _ -> tickServerCaps() }
        LifecycleEvent.SERVER_STOPPED.register { _ -> serverHolds.clear() }
    }

    /** Server: holds the ship for [player] and tells its client; [from] is the ship's place before the jump. */
    fun hold(player: ServerPlayer, shipId: Long, from: Vector3dc) {
        serverHolds.getOrPut(shipId) { HashMap() }[player.uuid] = 0
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeLong(shipId)
        buf.writeDouble(from.x()).writeDouble(from.y()).writeDouble(from.z())
        NetworkManager.sendToPlayer(player, S2C_RELEASE, buf)
    }

    /** ServerShipMovementBroomstickMixin: true drops a ship-relative movement packet of [player]. */
    @JvmStatic
    fun isHeldFor(player: ServerPlayer, shipId: Long): Boolean = serverHolds[shipId]?.containsKey(player.uuid) == true

    private fun tickServerCaps() {
        if (serverHolds.isEmpty()) return
        val ships = serverHolds.entries.iterator()
        while (ships.hasNext()) {
            val (shipId, players) = ships.next()
            val waits = players.entries.iterator()
            while (waits.hasNext()) {
                val wait = waits.next()
                wait.setValue(wait.value + 1)
                if (wait.value < CAP_TICKS) continue
                LOG.warn("[Broomstick] ship={} hold for player {} ended by the cap, with no ack", shipId, wait.key)
                waits.remove()
            }
            if (players.isEmpty()) ships.remove()
        }
    }

    /** Client network thread: starts the client hold at once, before a queued VS2 ship update can run. */
    fun holdOnClient(shipId: Long, fromX: Double, fromY: Double, fromZ: Double) {
        clientHolds[shipId] = ClientHold(fromX, fromY, fromZ)
    }

    /**
     * Client tick: ends each hold whose ship has left its old place, or is no longer known here, and acks it.
     * [positionOf] gives the ship's world place on this client, or null.
     */
    fun tickClient(positionOf: (Long) -> Vector3dc?) {
        if (clientHolds.isEmpty()) return
        for ((shipId, hold) in clientHolds) {
            val at = positionOf(shipId)
            val moved = at == null ||
                at.distanceSquared(hold.fromX, hold.fromY, hold.fromZ) > MOVED * MOVED
            if (!moved && ++hold.ticks < CAP_TICKS) continue
            if (!moved) LOG.warn("[Broomstick] ship={} client hold ended by the cap; the jump was not seen", shipId)
            clientHolds.remove(shipId, hold)
            val buf = FriendlyByteBuf(Unpooled.buffer())
            buf.writeLong(shipId)
            NetworkManager.sendToServer(C2S_ACK, buf)
        }
    }

    fun clearClient() = clientHolds.clear()

    /** EntityDraggingInformationBroomstickMixin: a held ship is never the one an entity stands on. */
    @JvmStatic
    fun filterStoodOn(shipId: Long?): Long? = if (shipId != null && clientHolds.containsKey(shipId)) null else shipId
}
