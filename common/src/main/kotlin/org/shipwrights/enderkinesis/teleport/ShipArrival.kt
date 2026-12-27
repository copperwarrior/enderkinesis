package org.shipwrights.enderkinesis.teleport

import java.util.UUID
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.phys.AABB
import org.joml.primitives.AABBic
import org.shipwrights.enderkinesis.util.shipyardShiftSince
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

private const val MAX_SHIPYARD_ENTITIES = 512

/** Non-player entities VS2 keeps in shipyard coords (shulkers). teleportShip leaves them behind; the claim stays the same. */
fun shipyardEntityIds(level: ServerLevel, yard: AABBic, skip: Set<Entity>): List<UUID> {
    val box = AABB(
        yard.minX().toDouble(), yard.minY().toDouble(), yard.minZ().toDouble(),
        yard.maxX().toDouble(), yard.maxY().toDouble(), yard.maxZ().toDouble(),
    )
    return level.getEntities(null as Entity?, box) { e ->
        e !is Player && e !in skip && e.indirectPassengers.none { it is Player }
    }.asSequence().take(MAX_SHIPYARD_ENTITIES).map { it.uuid }.toList()
}

/**
 * Brings the [entities] of [shipyardEntityIds], each with its ship id, after their ships in the same tick: hanging
 * entities find their blocks, and the source chunks still hold the entities. Gives how many moved.
 */
@OptIn(GameTickOnly::class) // Called on the server thread.
fun carryShipyardEntities(
    source: ServerLevel, target: ServerLevel, entities: List<Pair<UUID, Long>>, modelYBefore: Map<Long, Int>,
): Int {
    val ships = source.shipObjectWorld.allShips
    return entities.count { (id, shipId) ->
        // An entity VS2 already moved is not in the source level, so it is not moved twice.
        val e = source.getEntity(id)?.takeIf { !it.isRemoved && it.level() == source } ?: return@count false
        target.getChunk(e.blockX shr 4, e.blockZ shr 4)
        val shiftY = ships.getById(shipId)?.shipyardShiftSince(modelYBefore.getValue(shipId)) ?: 0
        SafeTeleporter.moveAcrossDimensions(e, target, e.x, e.y + shiftY, e.z) != null
    }
}

/**
 * Recomputes the light of [ship]'s shipyard chunks in [level], bounded by its active chunks. The light engine
 * reports each changed section to the chunk holders, which send the updates to the players that track them.
 */
@OptIn(GameTickOnly::class) // Called on the server thread.
fun relightShip(level: ServerLevel, ship: LoadedServerShip) {
    val engine = level.chunkSource.lightEngine
    ship.activeChunksSet.forEach { x, z ->
        // The ship's new chunks may not be FULL in the holder map yet: load them, as the rider placement does.
        val chunk = level.getChunk(x, z)
        // The sky sources still describe the blocks as the old level stored them.
        chunk.initializeLightSources()
        for ((i, section) in chunk.sections.withIndex()) {
            if (!section.hasOnlyAir()) engine.updateSectionStatus(SectionPos.of(chunk.pos, chunk.getSectionYFromSectionIndex(i)), false)
        }
        // The light thread finishes it; nothing here waits on the future.
        engine.lightChunk(chunk, false)
    }
}
