package org.shipwrights.enderkinesis.client

import dev.architectury.networking.NetworkManager
import java.util.UUID
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.player.Player
import org.shipwrights.enderkinesis.entity.EATEN_NAMES_PACKET
import org.shipwrights.enderkinesis.entity.readEatenNames

/** Players whose name a Name Eater holds; the client draws name tags itself, so it must know. */
object EatenNamesClient {

    // Client thread only.
    private val eaten = HashSet<UUID>()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, EATEN_NAMES_PACKET) { buf, ctx ->
            val update = readEatenNames(buf)
            ctx.queue {
                if (update.replaceAll) eaten.clear()
                if (update.eaten) eaten.addAll(update.players) else eaten.removeAll(update.players.toSet())
            }
        }
    }

    fun onDisconnect() = eaten.clear()

    internal fun has(player: UUID): Boolean = player in eaten
}

/** Client: true when a Name Eater holds this player's name. */
fun Entity.isNameEatenOnClient(): Boolean = this is Player && EatenNamesClient.has(uuid)
