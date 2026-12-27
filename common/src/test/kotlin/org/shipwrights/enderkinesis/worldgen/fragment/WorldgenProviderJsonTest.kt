package org.shipwrights.enderkinesis.worldgen.fragment

import com.google.gson.JsonElement
import com.google.gson.JsonParser
import com.mojang.serialization.Codec
import com.mojang.serialization.JsonOps
import java.io.File
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test

/** A provider with a wrong shape unbinds the whole structure registry at world creation, so decode them here. */
class WorldgenProviderJsonTest {
    private companion object {
        @JvmStatic
        @BeforeAll
        fun boot() {
            SharedConstants.tryDetectVersion()
            Bootstrap.bootStrap()
        }

        val FIELDS: Map<String, Codec<*>> = mapOf(
            "height" to HeightProvider.CODEC,
            "start_height" to HeightProvider.CODEC,
            // The structures' own ranged codecs: a value out of range unbinds the registry as a bad shape does.
            "radius" to YgannFragmentStructure.RADIUS_CODEC,
            "cluster_size" to YgannFragmentStructure.CLUSTER_SIZE_CODEC,
            "houses" to NameEaterVillageStructure.HOUSES_CODEC,
        )
    }

    private fun structureFiles(): List<File> {
        val url = checkNotNull(javaClass.classLoader.getResource("data/enderkinesis/worldgen/structure")) { "no structure folder on the test path" }
        return File(url.toURI()).listFiles { f -> f.extension == "json" }.orEmpty().sortedBy { it.name }
    }

    @Test
    fun `every structure provider field decodes with the vanilla codec`() {
        val files = structureFiles()
        assertTrue(files.any { it.name == "name_eater_village.json" })
        val errors = ArrayList<String>()
        for (file in files) {
            val json = file.reader().use { JsonParser.parseReader(it).asJsonObject }
            for ((field, codec) in FIELDS) {
                val value: JsonElement = json.get(field) ?: continue
                codec.parse(JsonOps.INSTANCE, value).error().ifPresent { errors.add("${file.name} $field: ${it.message()}") }
            }
        }
        assertTrue(errors.isEmpty()) { errors.joinToString("\n") }
    }
}
