package org.shipwrights.enderkinesis.command

import com.mojang.brigadier.builder.LiteralArgumentBuilder
import net.minecraft.commands.CommandSourceStack
import net.minecraft.commands.Commands

/** Brigadier merges roots of one name and keeps the first node's requires: every /enderkinesis root must come from here. */
internal fun enderkinesisRoot(): LiteralArgumentBuilder<CommandSourceStack> =
    Commands.literal("enderkinesis").requires { it.hasPermission(2) }
