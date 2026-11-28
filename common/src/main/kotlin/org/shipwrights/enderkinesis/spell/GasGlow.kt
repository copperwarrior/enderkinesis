@file:JvmName("GasGlow")

package org.shipwrights.enderkinesis.spell

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.core.SectionPos

// Chunk-build workers read this map. A published map never changes its keys; GasGlowDriver publishes a copy for that.
// Its arrays change in place, and the driver marks each changed section dirty after the write, so a torn read rebuilds.
@Volatile
private var glowSections = Long2ObjectOpenHashMap<ByteArray>()

fun gasGlowEmpty(): Boolean = glowSections.isEmpty()

/** Client block-light glow of Drake Breath at a block, 0 when none. Ship gas glows at its shipyard positions. */
fun gasGlowAt(x: Int, y: Int, z: Int): Int {
    val cells = glowSections.get(SectionPos.asLong(x shr 4, y shr 4, z shr 4)) ?: return 0
    return cells[sectionCell(x, y, z)].toInt()
}

fun sectionCell(x: Int, y: Int, z: Int): Int = ((y and 15) shl 8) or ((z and 15) shl 4) or (x and 15)

internal fun publishedGasGlow(): Long2ObjectOpenHashMap<ByteArray> = glowSections

internal fun publishGasGlow(sections: Long2ObjectOpenHashMap<ByteArray>) {
    glowSections = sections
}
