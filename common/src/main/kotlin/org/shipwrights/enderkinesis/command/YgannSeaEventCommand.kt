package org.shipwrights.enderkinesis.command

import dev.architectury.event.events.common.CommandRegistrationEvent
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import org.shipwrights.enderkinesis.dimension.YgannSeaEvent
import org.shipwrights.enderkinesis.dimension.YgannSeaEventServer
import java.util.Locale

/** `/enderkinesis debug ygann_sea_event <event>` starts a Ygann sea event now for all players. */
object YgannSeaEventCommand {

    fun init() {
        CommandRegistrationEvent.EVENT.register { dispatcher, _, _ ->
            val node = Commands.literal("ygann_sea_event")
            for (event in YgannSeaEvent.entries) {
                val name = event.name.lowercase(Locale.ROOT)
                node.then(
                    Commands.literal(name).executes { ctx ->
                        val server = ctx.source.server
                        if (!YgannSeaEventServer.start(server, event, ctx.source.player)) return@executes 0
                        val players = server.playerCount
                        ctx.source.sendSuccess({
                            Component.translatable("commands.enderkinesis.debug.ygann_sea_event.started", name, players)
                        }, true)
                        players
                    },
                )
            }
            dispatcher.register(
                enderkinesisRoot()
                    .then(Commands.literal("debug").then(node)),
            )
        }
    }
}
