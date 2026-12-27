package org.shipwrights.enderkinesis.command

import com.mojang.brigadier.context.CommandContext
import dev.architectury.event.events.common.CommandRegistrationEvent
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.commands.arguments.GameProfileArgument
import net.minecraft.network.chat.Component
import org.shipwrights.enderkinesis.entity.releaseEatenName

/** `/enderkinesis nameeater release <player>` gives an eaten player name back; its holder drops it when it next loads. */
fun registerNameEaterCommand() {
    CommandRegistrationEvent.EVENT.register { dispatcher, _, _ ->
        dispatcher.register(
            enderkinesisRoot()
                .then(
                    Commands.literal("nameeater").then(
                        Commands.literal("release").then(
                            Commands.argument("player", GameProfileArgument.gameProfile()).executes(::release),
                        ),
                    ),
                ),
        )
    }
}

// Profiles from the cache, so an offline player can be freed too.
private fun release(ctx: CommandContext<CommandSourceStack>): Int {
    var freed = 0
    for (profile in GameProfileArgument.getGameProfiles(ctx, "player")) {
        if (ctx.source.server.releaseEatenName(profile.id)) {
            freed++
            ctx.source.sendSuccess({ Component.literal("Gave ${profile.name} back its name.") }, true)
        } else {
            ctx.source.sendFailure(Component.literal("No Name Eater holds the name of ${profile.name}."))
        }
    }
    return freed
}
