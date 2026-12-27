package org.shipwrights.enderkinesis.worldgen.fragment

import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.sqrt
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager
import org.shipwrights.enderkinesis.mixin.StructureTemplateAccessor

/** The first palette of a structure template as a dense box. Air cells hold air; a null cell is a structure void. */
class TemplateBlocks(val sizeX: Int, val sizeY: Int, val sizeZ: Int, val states: Array<BlockState?>) {
    init {
        require(sizeX > 0 && sizeY > 0 && sizeZ > 0) { "size $sizeX $sizeY $sizeZ" }
        require(states.size == sizeX * sizeY * sizeZ) { "states ${states.size}" }
    }

    fun index(x: Int, y: Int, z: Int): Int = (y * sizeZ + z) * sizeX + x
    fun xOf(i: Int): Int = i % sizeX
    fun zOf(i: Int): Int = (i / sizeX) % sizeZ
    fun yOf(i: Int): Int = i / (sizeX * sizeZ)

    /** Columns (by x + z * sizeX) with a block or a structure void at or below [row]: where the template meets the ground. */
    fun footprintMask(row: Int): BooleanArray {
        require(row in 0 until sizeY) { "row $row" }
        val mask = BooleanArray(sizeX * sizeZ)
        for (z in 0 until sizeZ) for (x in 0 until sizeX) {
            for (y in 0..row) {
                val state = states[index(x, y, z)]
                if (state == null || !state.isAir) {
                    mask[x + z * sizeX] = true
                    break
                }
            }
        }
        return mask
    }

    /** Largest horizontal distance of a solid cell corner from the box's middle column. */
    fun horizontalReach(): Double {
        val midX = sizeX / 2.0
        val midZ = sizeZ / 2.0
        var best = 0.0
        for (i in states.indices) {
            val state = states[i] ?: continue
            if (state.isAir) continue
            val dx = maxOf(abs(xOf(i) - midX), abs(xOf(i) + 1 - midX))
            val dz = maxOf(abs(zOf(i) - midZ), abs(zOf(i) + 1 - midZ))
            best = maxOf(best, sqrt(dx * dx + dz * dz))
        }
        return best
    }

    companion object {
        private class Loaded(val template: StructureTemplate, val palette: Any?, val blocks: TemplateBlocks?)

        // Worldgen threads and the server thread read it. A reload makes a new template, and a structure block save
        // puts a new palette in the same template, so either one makes the entry stale.
        private val loaded = ConcurrentHashMap<ResourceLocation, Loaded>()

        /** Null when the template is missing or empty. Block-entity data is not read: fragments carry none. */
        fun load(templates: StructureTemplateManager, id: ResourceLocation): TemplateBlocks? {
            val template = templates.get(id).orElse(null) ?: return null
            val palette = (template as StructureTemplateAccessor).`enderkinesis$getPalettes`().firstOrNull()
            val hit = loaded[id]
            if (hit != null && hit.template === template && hit.palette === palette) return hit.blocks
            return of(template).also { loaded[id] = Loaded(template, palette, it) }
        }

        fun of(template: StructureTemplate): TemplateBlocks? {
            val size = template.size
            if (size.x <= 0 || size.y <= 0 || size.z <= 0) return null
            val palettes = (template as StructureTemplateAccessor).`enderkinesis$getPalettes`()
            if (palettes.isEmpty()) return null
            val states = arrayOfNulls<BlockState>(size.x * size.y * size.z)
            val out = TemplateBlocks(size.x, size.y, size.z, states)
            for (info in palettes[0].blocks()) {
                val pos = info.pos()
                if (pos.x !in 0 until size.x || pos.y !in 0 until size.y || pos.z !in 0 until size.z) continue
                if (info.state().`is`(Blocks.STRUCTURE_VOID)) continue
                states[out.index(pos.x, pos.y, pos.z)] = info.state()
            }
            return out
        }
    }
}
