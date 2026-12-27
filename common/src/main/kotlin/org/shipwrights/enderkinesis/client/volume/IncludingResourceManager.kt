package org.shipwrights.enderkinesis.client.volume

import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.util.Optional
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.packs.resources.IoSupplier
import net.minecraft.server.packs.resources.Resource
import net.minecraft.server.packs.resources.ResourceManager

/**
 * Expands `#moj_import <ns:name>` in program shaders: vanilla EffectProgram's preprocessor turns every import into
 * `#error Import statement not supported`. The file is `ns:shaders/include/name`, ns defaults to enderkinesis.
 * One level only: an include cannot import.
 */
internal class IncludingResourceManager(private val delegate: ResourceManager) : ResourceManager by delegate {
    override fun getResource(location: ResourceLocation): Optional<Resource> {
        val found = delegate.getResource(location)
        if (!isProgramSource(location)) return found
        return found.map { resource -> Resource(resource.source(), IoSupplier { expand(resource) }) }
    }

    // Java default methods: route them through getResource, so they also expand.
    override fun getResourceOrThrow(location: ResourceLocation): Resource =
        getResource(location).orElseThrow { FileNotFoundException(location.toString()) }

    override fun open(location: ResourceLocation): InputStream = getResourceOrThrow(location).open()

    override fun openAsReader(location: ResourceLocation): BufferedReader = getResourceOrThrow(location).openAsReader()

    private fun expand(resource: Resource): InputStream {
        val source = resource.open().use { String(it.readBytes(), Charsets.UTF_8) }
        if (!source.contains(IMPORT_WORD)) return ByteArrayInputStream(source.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(source.length * 2)
        source.lineSequence().forEachIndexed { index, line ->
            val name = IMPORT.matchEntire(line)?.groupValues?.get(1)
            if (name == null) {
                out.append(line).append('\n')
            } else {
                out.append(readInclude(name)).append('\n')
                // GLSL 150: the next line compiles as this number, so errors after the import keep their file line.
                out.append("#line ").append(index + 2).append('\n')
            }
        }
        return ByteArrayInputStream(out.toString().toByteArray(Charsets.UTF_8))
    }

    private fun readInclude(name: String): String {
        val split = name.indexOf(':')
        val location = if (split < 0) {
            ResourceLocation(DEFAULT_NAMESPACE, INCLUDE_DIR + name)
        } else {
            ResourceLocation(name.substring(0, split), INCLUDE_DIR + name.substring(split + 1))
        }
        val text = delegate.getResourceOrThrow(location).open().use { String(it.readBytes(), Charsets.UTF_8) }
        if (text.lineSequence().any { IMPORT.matches(it) }) throw IOException("Nested #moj_import in $location")
        return text
    }

    private companion object {
        const val DEFAULT_NAMESPACE = "enderkinesis"
        const val INCLUDE_DIR = "shaders/include/"
        const val IMPORT_WORD = "moj_import"
        val IMPORT = Regex("""^\s*#\s*moj_import\s*<([^>]+)>\s*$""")

        fun isProgramSource(location: ResourceLocation): Boolean {
            val path = location.path
            return path.startsWith("shaders/program/") && (path.endsWith(".fsh") || path.endsWith(".vsh"))
        }
    }
}
