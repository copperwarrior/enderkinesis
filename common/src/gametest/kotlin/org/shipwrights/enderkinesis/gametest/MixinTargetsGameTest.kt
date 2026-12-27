package org.shipwrights.enderkinesis.gametest

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import net.minecraft.gametest.framework.GameTest
import net.minecraft.gametest.framework.GameTestHelper
import org.objectweb.asm.ClassReader
import org.objectweb.asm.Type
import org.objectweb.asm.tree.ClassNode

/** A mixin fault shows only when its target class loads, so this loads every target of the server-side mixins. */
class MixinTargetsGameTest {
    private val loader = javaClass.classLoader

    @GameTest(template = "enderkinesis_gametest:kelvin_bay")
    fun serverMixinsApply(helper: GameTestHelper) {
        val targets = CONFIGS.flatMapTo(sortedSetOf(), ::targetsOf)
        if (MUST_COVER !in targets) gameTestFail("no mixin of $CONFIGS targets $MUST_COVER")
        val faults = targets.mapNotNull(::loadFault)
        if (faults.isNotEmpty()) gameTestFail("${faults.size} mixin targets do not load: ${faults.joinToString("; ")}")
        helper.succeed()
    }

    /** The targets of the "mixins" list. The "client" list needs client classes, which a server does not have. */
    private fun targetsOf(config: String): List<String> {
        val json = JsonParser.parseString(resource(config).decodeToString()) as JsonObject
        val mixinPackage = json["package"].asString
        return json["mixins"].asJsonArray.flatMap { mixinTargets("$mixinPackage.${it.asString}") }
    }

    private fun mixinTargets(mixin: String): List<String> {
        val node = ClassNode()
        // Mixin refuses to load a mixin class, so its annotation comes from the class file.
        ClassReader(resource(mixin.replace('.', '/') + ".class")).accept(node, ClassReader.SKIP_CODE)
        val values = node.invisibleAnnotations?.find { it.desc == MIXIN_DESC }?.values ?: gameTestFail("$mixin has no @Mixin")
        return values.chunked(2).filter { (key) -> key == "value" || key == "targets" }.flatMap { (_, list) ->
            (list as List<*>).map { if (it is Type) it.className else it.toString().replace('/', '.') }
        }
    }

    private fun resource(path: String): ByteArray =
        loader.getResourceAsStream(path)?.use { it.readBytes() } ?: gameTestFail("$path is not on the classpath")

    private fun loadFault(target: String): String? = try {
        Class.forName(target, false, loader)
        null
    } catch (e: ClassNotFoundException) {
        // The GameTest run leaves Create out.
        if (target.startsWith(CREATE_PACKAGE)) null else "$target: $e"
    } catch (e: Throwable) {
        "$target: ${generateSequence(e) { it.cause }.last()}"
    }

    private companion object {
        val CONFIGS = listOf("enderkinesis-common.mixins.json", "enderkinesis.mixins.json")
        const val MUST_COVER = "org.valkyrienskies.mod.common.assembly.ShipAssembler"
        const val MIXIN_DESC = "Lorg/spongepowered/asm/mixin/Mixin;"
        const val CREATE_PACKAGE = "com.simibubi.create."
    }
}
