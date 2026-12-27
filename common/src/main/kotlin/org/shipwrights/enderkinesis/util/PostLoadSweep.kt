package org.shipwrights.enderkinesis.util

import java.util.concurrent.ConcurrentHashMap
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * For checks that need to know that no body is missing, or that have no body; [RestoredBodies] gives the bodies.
 * One check for each level after SERVER_LEVEL_LOAD, when VS2 has loaded every saved standalone body of the level.
 * VS2 puts restored bodies in loadedBodies only in postTickGame (tickServer TAIL), after the first level tick.
 */
class PostLoadSweep {
    private val due = ConcurrentHashMap.newKeySet<ResourceKey<Level>>()

    /** Call from SERVER_LEVEL_LOAD. */
    fun schedule(level: ServerLevel) {
        due.add(level.dimension())
    }

    /** True one time for each [schedule], on the first level tick where every saved body of the level is loaded. */
    fun isDue(level: ServerLevel): Boolean {
        if (!due.contains(level.dimension()) || !level.standaloneBodiesLoaded()) return false
        return due.remove(level.dimension())
    }

    fun clear() = due.clear()
}

/** Bounded by the body count; runs only while a sweep waits. */
@OptIn(GameTickOnly::class, VsBeta::class)
fun ServerLevel.standaloneBodiesLoaded(): Boolean {
    val world = shipObjectWorld
    for (body in world.allBodies.getByDimension(dimensionId)) {
        if (world.allShips.getById(body.id) != null) continue
        if (world.loadedBodies.getById(body.id) == null) return false
    }
    return true
}
