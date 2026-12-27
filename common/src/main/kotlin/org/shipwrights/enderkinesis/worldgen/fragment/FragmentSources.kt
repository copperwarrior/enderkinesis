package org.shipwrights.enderkinesis.worldgen.fragment

import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceKey
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.tags.TagKey
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.dimension.LevelStem
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.dimension.YgannAbyss

/** Data files sit under tags/dimension/, the LEVEL_STEM registry path. */
val YGANN_FRAGMENT_SOURCES: TagKey<LevelStem> = TagKey.create(Registries.LEVEL_STEM, EnderkinesisMod.id("ygann_fragment_sources"))

val YGANN_FRAGMENT_NO_COPY: TagKey<Block> = TagKey.create(Registries.BLOCK, EnderkinesisMod.id("ygann_fragment_no_copy"))

private val DEFAULT_SOURCES = listOf(Level.OVERWORLD, Level.NETHER, Level.END)

/** The loaded source levels, in tag order. An unbound tag falls back to the vanilla three; Ygann never feeds itself. */
fun MinecraftServer.ygannFragmentSources(): List<ServerLevel> {
    val tag = registryAccess().registryOrThrow(Registries.LEVEL_STEM).getTag(YGANN_FRAGMENT_SOURCES)
    val keys: List<ResourceKey<Level>> = if (tag.isPresent) {
        tag.get().mapNotNull { holder -> holder.unwrapKey().orElse(null)?.let(Registries::levelStemToLevel) }
    } else {
        DEFAULT_SOURCES
    }
    return keys.filter { it != YgannAbyss.LEVEL_KEY }.mapNotNull { getLevel(it) }
}

/** The state a fragment keeps for a source block, or null for none. No block-entity data ever goes along. */
fun fragmentStateOf(state: BlockState): BlockState? {
    return when (copyRule(state.isAir, state.`is`(YGANN_FRAGMENT_NO_COPY))) {
        CopyRule.DROP -> null
        CopyRule.KEEP -> state
    }
}

fun fragmentCellKind(state: BlockState): Byte {
    val hasWaterlogged = state.hasProperty(BlockStateProperties.WATERLOGGED)
    return cellKind(
        isLiquidBlock = state.block is LiquidBlock,
        hasWaterloggedProperty = hasWaterlogged,
        waterlogged = hasWaterlogged && state.getValue(BlockStateProperties.WATERLOGGED),
        holdsFluid = !state.fluidState.isEmpty,
    )
}
