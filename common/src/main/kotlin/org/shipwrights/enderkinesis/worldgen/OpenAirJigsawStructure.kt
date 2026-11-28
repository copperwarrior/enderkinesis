package org.shipwrights.enderkinesis.worldgen

import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.Long2ObjectMap
import it.unimi.dsi.fastutil.longs.Long2ObjectMaps
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import java.util.Optional
import net.minecraft.core.BlockPos
import net.minecraft.core.Holder
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Mirror
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.level.levelgen.WorldGenerationContext
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider
import net.minecraft.world.level.levelgen.structure.PoolElementStructurePiece
import net.minecraft.world.level.levelgen.structure.Structure
import net.minecraft.world.level.levelgen.structure.StructurePiece
import net.minecraft.world.level.levelgen.structure.StructureType
import net.minecraft.world.level.levelgen.structure.pools.JigsawPlacement
import net.minecraft.world.level.levelgen.structure.pools.SinglePoolElement
import net.minecraft.world.level.levelgen.structure.pools.StructureTemplatePool
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager
import org.shipwrights.enderkinesis.mixin.SinglePoolElementAccessor
import org.shipwrights.enderkinesis.mixin.StructureTemplateAccessor
import org.shipwrights.enderkinesis.registry.EKStructures

/** Tests the terrain once per start, so the structure is fully present or fully absent. */
class OpenAirJigsawStructure(
    settings: StructureSettings,
    internal val pool: Holder<StructureTemplatePool>,
    internal val startJigsawName: Optional<ResourceLocation>,
    internal val maxDepth: Int,
    internal val startHeight: HeightProvider,
    internal val useExpansionHack: Boolean,
    internal val projectStartToHeightmap: Optional<Heightmap.Types>,
    internal val maxDistanceFromCenter: Int,
) : Structure(settings) {
    internal val mySettings: StructureSettings = settings

    override fun findGenerationPoint(context: GenerationContext): Optional<GenerationStub> {
        val generator = context.chunkGenerator()
        val height = context.heightAccessor()
        val chunkPos = context.chunkPos()
        val y = startHeight.sample(context.random(), WorldGenerationContext(generator, height))
        val stub = JigsawPlacement.addPieces(
            context, pool, startJigsawName, maxDepth, BlockPos(chunkPos.minBlockX, y, chunkPos.minBlockZ),
            useExpansionHack, projectStartToHeightmap, maxDistanceFromCenter,
        ).orElse(null) ?: return Optional.empty()

        val pieces = stub.piecesBuilder.build().pieces()
        val hull = hullColumns(pieces, context.structureTemplateManager())
        // Only noise terrain is visible here; features (chorus, end_island) place later and are not tested.
        val fits = hullFitsInAir(hull) { x, z ->
            val column = generator.getBaseColumn(x, z, height, context.randomState())
            TerrainColumn { cellY -> !height.isOutsideBuildHeight(cellY) && column.getBlock(cellY).isAir }
        }
        if (!fits) return Optional.empty()
        return Optional.of(GenerationStub(stub.position()) { builder -> pieces.forEach(builder::addPiece) })
    }

    override fun type(): StructureType<*> = EKStructures.OPEN_AIR_JIGSAW.get()

    companion object {
        val CODEC: Codec<OpenAirJigsawStructure> =
            RecordCodecBuilder.create<OpenAirJigsawStructure> { builder ->
                builder.group(
                    StructureSettings.CODEC.forGetter { it.mySettings },
                    StructureTemplatePool.CODEC.fieldOf("start_pool").forGetter { it.pool },
                    ResourceLocation.CODEC.optionalFieldOf("start_jigsaw_name").forGetter { it.startJigsawName },
                    Codec.intRange(0, 7).fieldOf("size").forGetter { it.maxDepth },
                    HeightProvider.CODEC.fieldOf("start_height").forGetter { it.startHeight },
                    Codec.BOOL.fieldOf("use_expansion_hack").forGetter { it.useExpansionHack },
                    Heightmap.Types.CODEC.optionalFieldOf("project_start_to_heightmap")
                        .forGetter { it.projectStartToHeightmap },
                    Codec.intRange(1, 128).fieldOf("max_distance_from_center").forGetter { it.maxDistanceFromCenter },
                ).apply(builder, ::OpenAirJigsawStructure)
            }
    }
}

fun interface TerrainColumn {
    fun isAir(y: Int): Boolean
}

/** Each column runs one full noise column, so the cap bounds the cost of one start. */
internal const val MAX_HULL_COLUMNS = 1024

/** [hull] holds the world y of every hull cell, keyed by [ChunkPos.asLong] of its block x and z. */
internal fun hullFitsInAir(
    hull: Long2ObjectMap<IntArrayList>,
    columnAt: (x: Int, z: Int) -> TerrainColumn,
): Boolean {
    if (hull.size > MAX_HULL_COLUMNS) return false
    for (entry in Long2ObjectMaps.fastIterable(hull)) {
        val column = columnAt(ChunkPos.getX(entry.longKey), ChunkPos.getZ(entry.longKey))
        val ys = entry.value
        for (i in 0 until ys.size) {
            if (!column.isAir(ys.getInt(i))) return false
        }
    }
    return true
}

// Every palette counts: the placement picks one at random, so the test must hold for each.
internal fun hullColumns(
    pieces: List<StructurePiece>,
    templates: StructureTemplateManager,
): Long2ObjectMap<IntArrayList> {
    val hull = Long2ObjectOpenHashMap<IntArrayList>()
    for (piece in pieces) {
        val pooled = piece as? PoolElementStructurePiece ?: continue
        val element = pooled.element as? SinglePoolElement ?: continue
        val template = (element as SinglePoolElementAccessor).`enderkinesis$getTemplate`(templates)
        for (palette in (template as StructureTemplateAccessor).`enderkinesis$getPalettes`()) {
            for (info in palette.blocks()) {
                if (info.state().isAir) continue
                val world = pooled.templateToWorld(info.pos())
                val key = ChunkPos.asLong(world.x, world.z)
                val ys = hull.get(key) ?: IntArrayList().also { hull.put(key, it) }
                ys.add(world.y)
                // Past the cap hullFitsInAir rejects the start, so the rest of the walk is waste.
                if (hull.size > MAX_HULL_COLUMNS) return hull
            }
        }
    }
    return hull
}

// SinglePoolElement rotates about the template origin (pivot ZERO).
internal fun PoolElementStructurePiece.templateToWorld(local: BlockPos): BlockPos =
    position.offset(StructureTemplate.transform(local, Mirror.NONE, rotation, BlockPos.ZERO))
