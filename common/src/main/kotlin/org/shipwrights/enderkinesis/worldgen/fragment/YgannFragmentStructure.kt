package org.shipwrights.enderkinesis.worldgen.fragment

import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import java.util.Optional
import kotlin.math.ceil
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.util.RandomSource
import net.minecraft.util.valueproviders.IntProvider
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.StructureManager
import net.minecraft.world.level.WorldGenLevel
import net.minecraft.world.level.chunk.ChunkGenerator
import net.minecraft.world.level.levelgen.WorldGenerationContext
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider
import net.minecraft.world.level.levelgen.structure.BoundingBox
import net.minecraft.world.level.levelgen.structure.Structure
import net.minecraft.world.level.levelgen.structure.StructurePiece
import net.minecraft.world.level.levelgen.structure.StructureType
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext
import org.shipwrights.enderkinesis.compat.distanthorizons.DistantHorizonsCompat
import org.shipwrights.enderkinesis.dimension.YgannAbyss
import org.shipwrights.enderkinesis.registry.EKStructures

/** What a site builds: a plain quarry fragment, or one with a seated house, temple, or decoration (obelisk, pagoda). */
enum class SiteKind { PLAIN, HOUSE, TEMPLE, OBELISK, PAGODA }

/**
 * One fragment to build: its centre in Ygann, its outline radius and its seed. [village] is 0 outside a village;
 * [variant] picks the house template.
 */
class FragmentSite(
    val x: Int, val y: Int, val z: Int, val radius: Int, val seed: Long,
    val kind: SiteKind = SiteKind.PLAIN, val village: Long = 0L, val variant: Int = 0,
) {
    fun save(): CompoundTag = CompoundTag().apply {
        putInt("X", x)
        putInt("Y", y)
        putInt("Z", z)
        putInt("R", radius)
        putLong("Seed", seed)
        putString("Kind", kind.name)
        putLong("Village", village)
        putInt("Variant", variant)
    }

    companion object {
        fun load(tag: CompoundTag) = FragmentSite(
            tag.getInt("X"), tag.getInt("Y"), tag.getInt("Z"), tag.getInt("R"), tag.getLong("Seed"),
            SiteKind.entries.firstOrNull { it.name == tag.getString("Kind") } ?: SiteKind.PLAIN, tag.getLong("Village"),
            tag.getInt("Variant"),
        )
    }
}

/** Blocks between two cluster members' outlines. */
private const val CLUSTER_GAP = 6

/** Blocks between the fragment and the build limits of Ygann. */
internal const val HEIGHT_MARGIN = 48

/**
 * A real structure, so `/locate structure enderkinesis:ygann_fragment` finds fragments. It places no blocks:
 * its one piece hands the sites to [YgannFragments], and the server thread builds the ships later.
 */
class YgannFragmentStructure(
    settings: StructureSettings,
    internal val height: HeightProvider,
    internal val radius: IntProvider,
    internal val clusterChance: Float,
    internal val clusterSize: IntProvider,
    internal val clusterSpread: Int,
) : Structure(settings) {
    internal val mySettings: StructureSettings = settings

    override fun findGenerationPoint(context: GenerationContext): Optional<GenerationStub> {
        val chunk = context.chunkPos()
        val random = context.random()
        val heights = context.heightAccessor()
        val y = height.sample(random, WorldGenerationContext(context.chunkGenerator(), heights))
            .coerceIn(heights.minBuildHeight + HEIGHT_MARGIN, heights.maxBuildHeight - HEIGHT_MARGIN)
        val count = if (random.nextFloat() < clusterChance) clusterSize.sample(random) else 1
        val radii = IntArray(count) { radius.sample(random) }
        val widest = ceil(radii.max() * OUTLINE_GROWTH).toInt()
        val offsets = clusterOffsets(random.nextLong(), count, clusterSpread, clusterSpread / 3, 2 * widest + CLUSTER_GAP)
        val sites = offsets.mapIndexed { i, o ->
            val siteY = (y + o[1]).coerceIn(heights.minBuildHeight + HEIGHT_MARGIN, heights.maxBuildHeight - HEIGHT_MARGIN)
            FragmentSite(chunk.middleBlockX + o[0], siteY, chunk.middleBlockZ + o[2], radii[i], random.nextLong())
        }
        val origin = BlockPos(chunk.middleBlockX, y, chunk.middleBlockZ)
        return Optional.of(GenerationStub(origin) { builder -> builder.addPiece(YgannFragmentPiece(sites)) })
    }

    override fun type(): StructureType<*> = EKStructures.YGANN_FRAGMENT.get()

    companion object {
        val RADIUS_CODEC: Codec<IntProvider> = IntProvider.codec(2, 12)
        val CLUSTER_SIZE_CODEC: Codec<IntProvider> = IntProvider.codec(1, 12)

        val CODEC: Codec<YgannFragmentStructure> = RecordCodecBuilder.create<YgannFragmentStructure> { builder ->
            builder.group(
                StructureSettings.CODEC.forGetter { it.mySettings },
                HeightProvider.CODEC.fieldOf("height").forGetter { it.height },
                RADIUS_CODEC.fieldOf("radius").forGetter { it.radius },
                Codec.floatRange(0f, 1f).fieldOf("cluster_chance").forGetter { it.clusterChance },
                CLUSTER_SIZE_CODEC.fieldOf("cluster_size").forGetter { it.clusterSize },
                Codec.intRange(16, 256).fieldOf("cluster_spread").forGetter { it.clusterSpread },
            ).apply(builder, ::YgannFragmentStructure)
        }
    }
}

class YgannFragmentPiece : StructurePiece {
    private val sites: List<FragmentSite>

    constructor(sites: List<FragmentSite>) : super(EKStructures.YGANN_FRAGMENT_PIECE.get(), 0, boundsOf(sites)) {
        require(sites.isNotEmpty())
        this.sites = sites
    }

    constructor(tag: CompoundTag) : super(EKStructures.YGANN_FRAGMENT_PIECE.get(), tag) {
        sites = tag.getList(SITES, Tag.TAG_COMPOUND.toInt()).map { FragmentSite.load(it as CompoundTag) }
    }

    override fun addAdditionalSaveData(context: StructurePieceSerializationContext, tag: CompoundTag) {
        tag.put(SITES, ListTag().apply { for (site in sites) add(site.save()) })
    }

    // Worldgen thread; C2ME may run many at once, so only the thread-safe queue is touched.
    override fun postProcess(
        level: WorldGenLevel, structureManager: StructureManager, generator: ChunkGenerator, random: RandomSource,
        box: BoundingBox, chunkPos: ChunkPos, pivot: BlockPos,
    ) {
        val anchor = sites.firstOrNull() ?: return
        if (anchor.x shr 4 != chunkPos.x || anchor.z shr 4 != chunkPos.z) return
        if (DistantHorizonsCompat.isLodGeneration()) return
        if (level.level.dimension() != YgannAbyss.LEVEL_KEY) return
        YgannFragments.queueSites(ChunkPos.asLong(chunkPos.x, chunkPos.z), sites)
    }

    companion object {
        private const val SITES = "Sites"

        private fun boundsOf(sites: List<FragmentSite>): BoundingBox {
            var minX = Int.MAX_VALUE
            var minY = Int.MAX_VALUE
            var minZ = Int.MAX_VALUE
            var maxX = Int.MIN_VALUE
            var maxY = Int.MIN_VALUE
            var maxZ = Int.MIN_VALUE
            for (s in sites) {
                // The ship turns about the site by fragmentYaw, so a block corner can pass the square by up to 0.71.
                val reach = ceil(s.radius * OUTLINE_GROWTH).toInt() + 1
                minX = minOf(minX, s.x - reach)
                minY = minOf(minY, s.y - (reach - 1) * 2)
                minZ = minOf(minZ, s.z - reach)
                maxX = maxOf(maxX, s.x + reach)
                maxY = maxOf(maxY, s.y + reach - 1)
                maxZ = maxOf(maxZ, s.z + reach)
            }
            return BoundingBox(minX, minY, minZ, maxX, maxY, maxZ)
        }
    }
}
