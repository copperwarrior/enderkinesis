@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import org.joml.Vector3d
import org.shipwrights.enderkinesis.registry.EKEntities
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Spawns the Name Eater of one house or chapel on loaded ship [shipId], on the floor nearest [homeInShip] (shipyard).
 * Null when the ship is not loaded or no floor is near; then the caller may try again on a later tick.
 */
fun ServerLevel.spawnNameEater(shipId: Long, homeInShip: BlockPos): NameEaterEntity? {
    val ship = shipObjectWorld.loadedShips.getById(shipId) ?: return null
    val cursor = BlockPos.MutableBlockPos()
    val feet = BlockPos.MutableBlockPos()
    if (!nearestFloorCell(homeInShip, cursor, feet)) return null
    val eater = EKEntities.NAME_EATER.get().create(this) ?: return null
    val world = ship.transform.shipToWorld.transformPosition(Vector3d(feet.x + HALF, feet.y.toDouble(), feet.z + HALF))
    eater.moveTo(world.x, world.y, world.z, random.nextFloat() * FULL_TURN, 0f)
    eater.setHome(shipId, feet)
    eater.setPersistenceRequired()
    return eater.takeIf { addFreshEntity(it) }
}

/** Sets [out] to the floor cell nearest [centre], searching [SPAWN_RADIUS] columns round it. */
private fun ServerLevel.nearestFloorCell(centre: BlockPos, cursor: BlockPos.MutableBlockPos, out: BlockPos.MutableBlockPos): Boolean {
    var best = Int.MAX_VALUE
    for (dx in -SPAWN_RADIUS..SPAWN_RADIUS) for (dz in -SPAWN_RADIUS..SPAWN_RADIUS) {
        val feet = nearestFloorFeetY(centre.x + dx, centre.y, centre.z + dz, SPAWN_RISE, HEADROOM, cursor)
        if (feet == Int.MIN_VALUE) continue
        val dy = feet - centre.y
        val d = dx * dx + dy * dy + dz * dz
        if (d < best) {
            best = d
            out.set(centre.x + dx, feet, centre.z + dz)
        }
    }
    return best < Int.MAX_VALUE
}

private const val SPAWN_RADIUS = 6
private const val SPAWN_RISE = 4
private const val HALF = 0.5
private const val FULL_TURN = 360f
