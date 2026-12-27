package org.shipwrights.enderkinesis.client

import dev.architectury.networking.NetworkManager
import net.minecraft.client.Minecraft
import org.shipwrights.enderkinesis.dimension.YgannMadnessEvent

/** Receives `/enderkinesis madness` client events and signs. */
fun registerYgannMadnessTrigger() {
    NetworkManager.registerReceiver(NetworkManager.Side.S2C, YgannMadnessEvent.TRIGGER) { buf, ctx ->
        val event = YgannMadnessEvent.entries.getOrNull(buf.readVarInt()) ?: return@registerReceiver
        val amp = buf.readByte().toInt()
        val target = buf.readUUID()
        ctx.queue {
            when (event.side) {
                YgannMadnessEvent.Side.CLIENT -> YgannMadnessMoments.fire(event)
                YgannMadnessEvent.Side.SIGN ->
                    Minecraft.getInstance().level?.getPlayerByUUID(target)?.let { YgannMadnessSigns.force(it, event, amp) }
                YgannMadnessEvent.Side.SERVER -> Unit
            }
        }
    }
}
