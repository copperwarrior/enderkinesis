package org.shipwrights.enderkinesis.block

import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.TicketType
import net.minecraft.world.level.ChunkPos
import kotlin.math.max

/** Vanilla chunk levels: FULL loads the chunk and its entities; scheduled ticks need block ticking too. */
const val FULL_CHUNK_LEVEL = 33
const val BLOCK_TICKING_LEVEL = 32
const val ENTITY_TICKING_LEVEL = 31

/** Radius 1 makes the ticket chunk block-ticking and its ring FULL; no chunk ticks entities, so far mobs do not despawn. */
const val HOLD_TICKET_RADIUS = 1

/** Largest hold: the chunk span of a tree job (MAX_JOB_CHUNK_SPAN squared). */
const val MAX_HOLD_CHUNKS = 16

/** Level that a region ticket of [radius] gives a chunk [distance] chunk steps (Chebyshev) away. */
fun regionTicketLevel(radius: Int, distance: Int): Int = FULL_CHUNK_LEVEL - radius + distance

/** Inclusive rectangle of chunk coordinates. */
data class ChunkRect(val minX: Int, val minZ: Int, val maxX: Int, val maxZ: Int) {
    init {
        require(minX <= maxX && minZ <= maxZ) { "empty chunk rect" }
    }

    val area: Int get() = (maxX - minX + 1) * (maxZ - minZ + 1)

    /** Chunks that a hold of this rect keeps loaded, the rect and its ring. */
    val loadedArea: Int get() = (maxX - minX + 1 + 2 * HOLD_TICKET_RADIUS) * (maxZ - minZ + 1 + 2 * HOLD_TICKET_RADIUS)

    /** Level of chunk ([cx], [cz]) while each chunk of this rect holds a radius-[HOLD_TICKET_RADIUS] ticket. */
    fun heldLevel(cx: Int, cz: Int): Int = regionTicketLevel(HOLD_TICKET_RADIUS, ring(cx, cz))

    /** Chebyshev chunk steps from chunk ([cx], [cz]) to this rect; 0 inside. */
    fun ring(cx: Int, cz: Int): Int {
        val dx = max(0, max(minX - cx, cx - maxX))
        val dz = max(0, max(minZ - cz, cz - maxZ))
        return max(dx, dz)
    }

    companion object {
        fun ofBlocks(minX: Int, minZ: Int, maxX: Int, maxZ: Int): ChunkRect =
            ChunkRect(minX shr 4, minZ shr 4, maxX shr 4, maxZ shr 4)

        fun around(cx: Int, cz: Int, radius: Int): ChunkRect = ChunkRect(cx - radius, cz - radius, cx + radius, cz + radius)
    }
}

/**
 * Adds ([hold]) or removes a ticket on each chunk of [rect]. Each hold uses its own [key]: vanilla merges
 * equal tickets, so overlapping holds with one key would drop a shared chunk when the first hold ends.
 */
fun ServerLevel.holdChunks(type: TicketType<ChunkPos>, rect: ChunkRect, key: ChunkPos, hold: Boolean) {
    require(rect.area <= MAX_HOLD_CHUNKS) { "hold of ${rect.area} chunks is larger than $MAX_HOLD_CHUNKS" }
    val source = chunkSource
    for (cx in rect.minX..rect.maxX) for (cz in rect.minZ..rect.maxZ) {
        val at = ChunkPos(cx, cz)
        if (hold) source.addRegionTicket(type, at, HOLD_TICKET_RADIUS, key) else source.removeRegionTicket(type, at, HOLD_TICKET_RADIUS, key)
    }
}
