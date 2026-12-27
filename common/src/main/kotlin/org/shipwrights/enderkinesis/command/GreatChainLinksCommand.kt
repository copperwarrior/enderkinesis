package org.shipwrights.enderkinesis.command

import com.mojang.brigadier.context.CommandContext
import dev.architectury.event.events.common.CommandRegistrationEvent
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands
import net.minecraft.network.chat.Component
import org.shipwrights.enderkinesis.body.GreatChainLinkJoints
import org.shipwrights.enderkinesis.body.GreatChainLinkMode
import org.shipwrights.enderkinesis.body.GreatChains

/** `/enderkinesis debug great_chain_links <contacts|d6|native>` switches how neighbour links hold, for this server session. */
object GreatChainLinksCommand {

    fun init() {
        CommandRegistrationEvent.EVENT.register { dispatcher, _, _ ->
            val node = Commands.literal("great_chain_links")
            for (mode in GreatChainLinkMode.entries) {
                node.then(Commands.literal(mode.name.lowercase()).executes { ctx -> set(ctx, mode) })
            }
            node.then(Commands.literal("native").executes { ctx -> setNative(ctx) })
            dispatcher.register(
                enderkinesisRoot()
                    .then(Commands.literal("debug").then(node)),
            )
        }
    }

    private fun set(ctx: CommandContext<CommandSourceStack>, mode: GreatChainLinkMode): Int {
        GreatChainLinkJoints.mode = mode
        GreatChainLinkJoints.newChainsNative = false
        val count = GreatChains.liveCount()
        ctx.source.sendSuccess({
            Component.translatable("commands.enderkinesis.debug.great_chain_links.set", mode.name.lowercase(), count)
        }, true)
        return count
    }

    /** Only chains made from now on use the native test; live chains are not converted. */
    private fun setNative(ctx: CommandContext<CommandSourceStack>): Int {
        GreatChainLinkJoints.newChainsNative = true
        val count = GreatChains.liveCount()
        ctx.source.sendSuccess({ Component.translatable("commands.enderkinesis.debug.great_chain_links.native", count) }, true)
        return count
    }
}
