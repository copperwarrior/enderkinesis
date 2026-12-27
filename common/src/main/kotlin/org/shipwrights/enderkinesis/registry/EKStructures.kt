package org.shipwrights.enderkinesis.registry

import dev.architectury.registry.registries.DeferredRegister
import dev.architectury.registry.registries.RegistrySupplier
import net.minecraft.core.registries.Registries
import net.minecraft.world.level.levelgen.structure.StructureType
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceType
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.worldgen.EndCultTempleStructure
import org.shipwrights.enderkinesis.worldgen.OpenAirJigsawStructure
import org.shipwrights.enderkinesis.worldgen.SselithRuinStructure
import org.shipwrights.enderkinesis.worldgen.WohlonFlatGroundStructure
import org.shipwrights.enderkinesis.worldgen.fragment.NameEaterVillageStructure
import org.shipwrights.enderkinesis.worldgen.fragment.YgannFragmentPiece
import org.shipwrights.enderkinesis.worldgen.fragment.YgannFragmentStructure

/**
 * Custom structure types. Data-pack `worldgen/structure/...` files reference
 * these via their `type` field — e.g. `"type": "enderkinesis:sselith_ruin"`.
 */
object EKStructures {
    val STRUCTURES: DeferredRegister<StructureType<*>> =
        DeferredRegister.create(EnderkinesisMod.MOD_ID, Registries.STRUCTURE_TYPE)

    /** [SselithRuinStructure] — JigsawStructure with two extra gates in
     *  `findGenerationPoint`: an ancient-city proximity check and a cave-
     *  floor placement check. */
    val SSELITH_RUIN: RegistrySupplier<StructureType<SselithRuinStructure>> =
        STRUCTURES.register("sselith_ruin") {
            StructureType<SselithRuinStructure> { SselithRuinStructure.CODEC }
        }

    val END_CULT_TEMPLE: RegistrySupplier<StructureType<EndCultTempleStructure>> =
        STRUCTURES.register("end_cult_temple") {
            StructureType<EndCultTempleStructure> { EndCultTempleStructure.CODEC }
        }

    val WOHLON_FLAT_GROUND: RegistrySupplier<StructureType<WohlonFlatGroundStructure>> =
        STRUCTURES.register("wohlon_flat_ground") {
            StructureType<WohlonFlatGroundStructure> { WohlonFlatGroundStructure.CODEC }
        }

    val OPEN_AIR_JIGSAW: RegistrySupplier<StructureType<OpenAirJigsawStructure>> =
        STRUCTURES.register("open_air_jigsaw") {
            StructureType<OpenAirJigsawStructure> { OpenAirJigsawStructure.CODEC }
        }

    val PIECES: DeferredRegister<StructurePieceType> =
        DeferredRegister.create(EnderkinesisMod.MOD_ID, Registries.STRUCTURE_PIECE)

    val YGANN_FRAGMENT: RegistrySupplier<StructureType<YgannFragmentStructure>> =
        STRUCTURES.register("ygann_fragment") {
            StructureType<YgannFragmentStructure> { YgannFragmentStructure.CODEC }
        }

    val NAME_EATER_VILLAGE: RegistrySupplier<StructureType<NameEaterVillageStructure>> =
        STRUCTURES.register("name_eater_village") {
            StructureType<NameEaterVillageStructure> { NameEaterVillageStructure.CODEC }
        }

    val YGANN_FRAGMENT_PIECE: RegistrySupplier<StructurePieceType> =
        PIECES.register("ygann_fragment") { StructurePieceType { _, tag -> YgannFragmentPiece(tag) } }

    fun register() {
        STRUCTURES.register()
        PIECES.register()
    }
}
