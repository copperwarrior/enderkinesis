package org.shipwrights.enderkinesis.worldgen.fragment

import com.mojang.serialization.Codec
import com.mojang.serialization.codecs.RecordCodecBuilder
import java.util.Optional
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import net.minecraft.util.valueproviders.IntProvider
import net.minecraft.world.level.levelgen.WorldGenerationContext
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider
import net.minecraft.world.level.levelgen.structure.Structure
import net.minecraft.world.level.levelgen.structure.StructureType
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.registry.EKStructures

/**
 * A Name Eater Village: the temple at the centre, an obelisk and up to ten houses, each seated on a quarry fragment,
 * all held by one tree of Great Chains plus one closing loop. Like [YgannFragmentStructure] it places no blocks:
 * [YgannFragments] builds the ships, so `/locate structure enderkinesis:name_eater_village` finds it.
 */
class NameEaterVillageStructure(
    settings: StructureSettings,
    internal val height: HeightProvider,
    internal val houses: IntProvider,
) : Structure(settings) {
    internal val mySettings: StructureSettings = settings

    // Worldgen thread; the template manager is safe to read there, as jigsaw placement does.
    override fun findGenerationPoint(context: GenerationContext): Optional<GenerationStub> {
        val templates = context.structureTemplateManager()
        val temple = TemplateBlocks.load(templates, TempleSource.TEMPLE_ID) ?: return Optional.empty()
        val houseTemplates = HOUSE_VARIANTS.map { TemplateBlocks.load(templates, it.id) ?: return Optional.empty() }
        val obelisk = TemplateBlocks.load(templates, OBELISK_ID) ?: return Optional.empty()
        val pagoda = TemplateBlocks.load(templates, PAGODA_ID) ?: return Optional.empty()
        val chunk = context.chunkPos()
        val random = context.random()
        val heights = context.heightAccessor()
        val low = heights.minBuildHeight + HEIGHT_MARGIN
        val high = heights.maxBuildHeight - HEIGHT_MARGIN
        val y = height.sample(random, WorldGenerationContext(context.chunkGenerator(), heights)).coerceIn(low, high)
        val village = random.nextLong().let { if (it == 0L) 1L else it }
        val (templeSeed, templeRadius) = fitTemple(random.nextLong(), temple, TempleSource.floorRow(temple))
        val templeSite = FragmentSite(chunk.middleBlockX, y, chunk.middleBlockZ, templeRadius, templeSeed, SiteKind.TEMPLE, village)
        // Members 0 and 1 are the obelisk and the pagoda, so they land on the inner ring by the temple; then the houses.
        val variants = IntArray(houses.sample(random)) { pickHouseVariant(random.nextInt(HOUSE_WEIGHT_TOTAL)) }
        val decorations = listOf(intArrayOf(obelisk.sizeX, obelisk.sizeZ), intArrayOf(pagoda.sizeX, pagoda.sizeZ))
        val footprints = decorations + variants.map { intArrayOf(houseTemplates[it].sizeX, houseTemplates[it].sizeZ) }
        // The temple is a quarry fragment now, so its island reaches as far as any fragment of its radius.
        val layout = villageLayout(random.nextLong(), footprints, houseClearRadius(templeRadius))
        val houseSites = layout.map { h ->
            val kind = when (h.index) {
                0 -> SiteKind.OBELISK
                1 -> SiteKind.PAGODA
                else -> SiteKind.HOUSE
            }
            val variant = if (h.index < decorations.size) 0 else variants[h.index - decorations.size]
            FragmentSite(templeSite.x + h.dx, (y + h.dy).coerceIn(low, high), templeSite.z + h.dz, h.radius, h.seed, kind, village, variant)
        }
        val sites = villageReach(listOf(templeSite) + houseSites)
        val origin = BlockPos(templeSite.x, y, templeSite.z)
        return Optional.of(GenerationStub(origin) { builder -> builder.addPiece(YgannFragmentPiece(sites)) })
    }

    override fun type(): StructureType<*> = EKStructures.NAME_EATER_VILLAGE.get()

    companion object {
        /** House templates, each with the template cell of its inside floor where its Name Eater spawns, and its pick weight. */
        val HOUSE_VARIANTS = listOf(
            HouseVariant(EnderkinesisMod.id("ygann_house"), BlockPos(3, 1, 5), 1),
            HouseVariant(EnderkinesisMod.id("ygann_house_2"), BlockPos(7, 1, 9), 1),
            HouseVariant(EnderkinesisMod.id("ygann_house_3"), BlockPos(10, 1, 4), 1),
        )
        private val HOUSE_WEIGHT_TOTAL = HOUSE_VARIANTS.sumOf { it.weight }

        val OBELISK_ID: ResourceLocation = EnderkinesisMod.id("ygann_obelisk")
        val PAGODA_ID: ResourceLocation = EnderkinesisMod.id("ygann_pagoda")

        /** The variant whose weight band holds [roll], in 0 until the weight total. */
        fun pickHouseVariant(roll: Int): Int {
            require(roll in 0 until HOUSE_WEIGHT_TOTAL) { "roll $roll" }
            var left = roll
            for ((i, v) in HOUSE_VARIANTS.withIndex()) {
                if (left < v.weight) return i
                left -= v.weight
            }
            return HOUSE_VARIANTS.size - 1
        }

        /** The house variant of [variant], the first for one that is out of range. */
        fun houseVariant(variant: Int): HouseVariant = HOUSE_VARIANTS.getOrElse(variant) { HOUSE_VARIANTS[0] }

        val HOUSES_CODEC: Codec<IntProvider> = IntProvider.codec(0, 10)

        val CODEC: Codec<NameEaterVillageStructure> = RecordCodecBuilder.create<NameEaterVillageStructure> { builder ->
            builder.group(
                StructureSettings.CODEC.forGetter { it.mySettings },
                HeightProvider.CODEC.fieldOf("height").forGetter { it.height },
                HOUSES_CODEC.fieldOf("houses").forGetter { it.houses },
            ).apply(builder, ::NameEaterVillageStructure)
        }
    }
}

class HouseVariant(val id: ResourceLocation, val home: BlockPos, val weight: Int)
