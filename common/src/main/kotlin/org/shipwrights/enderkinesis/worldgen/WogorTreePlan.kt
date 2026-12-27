package org.shipwrights.enderkinesis.worldgen

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongSet
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.Holder
import net.minecraft.core.RegistryAccess
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.RandomSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.flag.FeatureFlagSet
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.ColorResolver
import net.minecraft.world.level.LevelReader
import net.minecraft.world.level.LevelSimulatedReader
import net.minecraft.world.level.biome.Biome
import net.minecraft.world.level.biome.BiomeManager
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.BlockEntityType
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.border.WorldBorder
import net.minecraft.world.level.chunk.ChunkAccess
import net.minecraft.world.level.chunk.ChunkStatus
import net.minecraft.world.level.dimension.DimensionType
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.level.levelgen.feature.configurations.TreeConfiguration
import net.minecraft.world.level.levelgen.feature.foliageplacers.FoliagePlacer
import net.minecraft.world.level.levelgen.feature.treedecorators.TreeDecorator
import net.minecraft.world.level.lighting.LevelLightEngine
import net.minecraft.world.level.material.FluidState
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.shapes.VoxelShape
import java.util.Optional
import java.util.function.BiConsumer
import java.util.function.Predicate

/**
 * Plans the configured feature `enderkinesis:[feature]` at [origin] without a world write, reading [clear] cells
 * as open. Keys are world positions. Null when the feature is not a Wogor tree or does not fit.
 * Read only loaded chunks: [WogorTreeBuilder] reads through the level and would load a missing chunk.
 */
fun ServerLevel.planWogorTree(
    feature: String,
    origin: BlockPos,
    clear: LongSet,
    heading: Double?,
    seed: Long,
): Long2ObjectOpenHashMap<BlockState>? {
    val configured = registryAccess().registryOrThrow(Registries.CONFIGURED_FEATURE)
        .get(ResourceLocation("enderkinesis", feature)) ?: return null
    val random = RandomSource.create(seed)
    return when (val config = configured.config()) {
        is WogorTreeConfiguration -> {
            val tree = WogorTreeBuilder(this, random, origin, clear)
            if (config.shape.plan(tree, heading)) Long2ObjectOpenHashMap(tree.plannedBlocks) else null
        }
        is TreeConfiguration -> planConfiguredTree(config, random, origin, clear)
        else -> null
    }
}

/** The vanilla TreeFeature steps, minus the free-height test and the world write. */
private fun ServerLevel.planConfiguredTree(
    config: TreeConfiguration,
    random: RandomSource,
    origin: BlockPos,
    clear: LongSet,
): Long2ObjectOpenHashMap<BlockState>? {
    val planned = Long2ObjectOpenHashMap<BlockState>()
    val reader = PlanReader(this, clear, planned)
    val logs = HashSet<BlockPos>()
    val leaves = HashSet<BlockPos>()
    val roots = HashSet<BlockPos>()
    val height = config.trunkPlacer.getTreeHeight(random)
    val foliageHeight = config.foliagePlacer.foliageHeight(random, height, config)
    val foliageRadius = config.foliagePlacer.foliageRadius(random, height - foliageHeight)
    val trunkOrigin = config.rootPlacer.map { it.getTrunkOrigin(origin, random) }.orElse(origin)
    val rootSetter = BiConsumer<BlockPos, BlockState> { pos, state ->
        roots.add(pos.immutable())
        planned.put(pos.asLong(), state)
    }
    val trunkSetter = BiConsumer<BlockPos, BlockState> { pos, state ->
        logs.add(pos.immutable())
        planned.put(pos.asLong(), state)
    }
    val foliageSetter = object : FoliagePlacer.FoliageSetter {
        override fun set(pos: BlockPos, state: BlockState) {
            leaves.add(pos.immutable())
            planned.put(pos.asLong(), state)
        }

        override fun isSet(pos: BlockPos): Boolean = planned.containsKey(pos.asLong())
    }
    val rootsPlaced = config.rootPlacer.map { it.placeRoots(reader, rootSetter, random, origin, trunkOrigin, config) }
    if (!rootsPlaced.orElse(true)) return null
    val attachments = config.trunkPlacer.placeTrunk(reader, trunkSetter, random, height, trunkOrigin, config)
    for (attachment in attachments) {
        config.foliagePlacer.createFoliage(reader, foliageSetter, random, config, height, attachment, foliageHeight, foliageRadius)
    }
    if (logs.isNotEmpty() || roots.isNotEmpty()) {
        val decorationSetter = BiConsumer<BlockPos, BlockState> { pos, state -> planned.put(pos.asLong(), state) }
        val context = TreeDecorator.Context(reader, decorationSetter, random, logs, leaves, roots)
        for (decorator in config.decorators) decorator.place(context)
    }
    return planned
}

/**
 * Planned blocks first, then [clear] cells as their fluid, then loaded world blocks. Unloaded cells read as bedrock.
 * A LevelReader because Forge and Porting Lib cast the reader in TrunkPlacer.setDirtAt. It never writes to [level].
 */
private class PlanReader(
    private val level: ServerLevel,
    private val clear: LongSet,
    private val planned: Long2ObjectOpenHashMap<BlockState>,
) : LevelReader, LevelSimulatedReader {
    override fun getBlockState(pos: BlockPos): BlockState {
        val key = pos.asLong()
        planned.get(key)?.let { return it }
        val chunk = level.chunkSource.getChunkNow(pos.x shr 4, pos.z shr 4) ?: return Blocks.BEDROCK.defaultBlockState()
        val state = chunk.getBlockState(pos)
        return if (clear.contains(key)) state.fluidState.createLegacyBlock() else state
    }

    override fun getFluidState(pos: BlockPos): FluidState = getBlockState(pos).fluidState

    override fun isStateAtPosition(pos: BlockPos, predicate: Predicate<BlockState>): Boolean =
        predicate.test(getBlockState(pos))

    override fun isFluidAtPosition(pos: BlockPos, predicate: Predicate<FluidState>): Boolean =
        predicate.test(getFluidState(pos))

    override fun getBlockEntity(pos: BlockPos): BlockEntity? = null

    override fun <T : BlockEntity> getBlockEntity(pos: BlockPos, type: BlockEntityType<T>): Optional<T> = Optional.empty()

    override fun getHeightmapPos(type: Heightmap.Types, pos: BlockPos): BlockPos = level.getHeightmapPos(type, pos)

    override fun getHeight(type: Heightmap.Types, x: Int, z: Int): Int = level.getHeight(type, x, z)

    override fun getHeight(): Int = level.height

    override fun getMinBuildHeight(): Int = level.minBuildHeight

    /** Never loads: the planner reads only loaded chunks. */
    override fun getChunk(x: Int, z: Int, status: ChunkStatus, require: Boolean): ChunkAccess? =
        level.getChunk(x, z, status, false)

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // LevelReader still declares these abstract.
    override fun hasChunk(x: Int, z: Int): Boolean = level.hasChunk(x, z)

    @Suppress("OVERRIDE_DEPRECATION", "DEPRECATION") // LevelReader still declares these abstract.
    override fun getSeaLevel(): Int = level.seaLevel

    override fun getChunkForCollisions(x: Int, z: Int): BlockGetter = this

    override fun getEntityCollisions(entity: Entity?, box: AABB): List<VoxelShape> = emptyList()

    override fun getWorldBorder(): WorldBorder = level.worldBorder

    override fun getSkyDarken(): Int = level.skyDarken

    override fun getBiomeManager(): BiomeManager = level.biomeManager

    override fun getUncachedNoiseBiome(x: Int, y: Int, z: Int): Holder<Biome> = level.getUncachedNoiseBiome(x, y, z)

    override fun isClientSide(): Boolean = false

    override fun dimensionType(): DimensionType = level.dimensionType()

    override fun registryAccess(): RegistryAccess = level.registryAccess()

    override fun enabledFeatures(): FeatureFlagSet = level.enabledFeatures()

    override fun getShade(direction: Direction, shade: Boolean): Float = level.getShade(direction, shade)

    override fun getLightEngine(): LevelLightEngine = level.lightEngine

    override fun getBlockTint(pos: BlockPos, resolver: ColorResolver): Int = level.getBlockTint(pos, resolver)
}
