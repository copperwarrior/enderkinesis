package org.shipwrights.enderkinesis.command

import com.mojang.brigadier.arguments.IntegerArgumentType
import com.mojang.brigadier.context.CommandContext
import dev.architectury.event.events.common.CommandRegistrationEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.EntityArgument
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerPlayer
import org.shipwrights.enderkinesis.dimension.YgannMadnessBehavior
import org.shipwrights.enderkinesis.dimension.YgannMadnessEvent
import org.shipwrights.enderkinesis.dimension.YgannMadnessVisible
import org.shipwrights.enderkinesis.registry.EKEffects

private const val MAX_LEVEL = YgannMadnessVisible.MAX_AMP + 1

/** `/enderkinesis madness <event> [targets] [level]` starts one Ygann Madness event now on each target. */
fun registerYgannMadnessCommand() {
    CommandRegistrationEvent.EVENT.register { dispatcher, _, _ ->
        val node = Commands.literal("madness")
        for (event in YgannMadnessEvent.entries) {
            node.then(
                Commands.literal(event.id)
                    .executes { fire(it, event, listOf(it.source.playerOrException), null) }
                    .then(
                        Commands.argument("targets", EntityArgument.players())
                            .executes { fire(it, event, EntityArgument.getPlayers(it, "targets"), null) }
                            .then(
                                Commands.argument("level", IntegerArgumentType.integer(1, MAX_LEVEL))
                                    .executes {
                                        val amp = IntegerArgumentType.getInteger(it, "level") - 1
                                        fire(it, event, EntityArgument.getPlayers(it, "targets"), amp)
                                    },
                            ),
                    ),
            )
        }
        dispatcher.register(enderkinesisRoot().then(node))
    }
}

private fun fire(ctx: CommandContext<CommandSourceStack>, event: YgannMadnessEvent, targets: Collection<ServerPlayer>, amp: Int?): Int {
    var fired = 0
    for (target in targets) {
        val a = amp ?: target.getEffect(EKEffects.YGANN_MADNESS.get())?.amplifier?.coerceIn(0, YgannMadnessVisible.MAX_AMP) ?: 0
        val key = when (event.side) {
            YgannMadnessEvent.Side.SERVER -> if (YgannMadnessBehavior.fire(target, event, a)) "fired" else "skipped"
            YgannMadnessEvent.Side.CLIENT -> {
                sendTrigger(target, target, event, a)
                "sent"
            }
            YgannMadnessEvent.Side.SIGN -> {
                for (viewer in target.serverLevel().players()) sendTrigger(viewer, target, event, a)
                "sent_sign"
            }
        }
        if (key != "skipped") fired++
        ctx.source.sendSuccess({
            Component.translatable("commands.enderkinesis.madness.$key", event.id, target.displayName, a + 1)
        }, true)
    }
    return fired
}

private fun sendTrigger(to: ServerPlayer, target: ServerPlayer, event: YgannMadnessEvent, amp: Int) {
    val buf = FriendlyByteBuf(Unpooled.buffer())
    buf.writeVarInt(event.ordinal)
    buf.writeByte(amp)
    buf.writeUUID(target.uuid)
    NetworkManager.sendToPlayer(to, YgannMadnessEvent.TRIGGER, buf)
}
