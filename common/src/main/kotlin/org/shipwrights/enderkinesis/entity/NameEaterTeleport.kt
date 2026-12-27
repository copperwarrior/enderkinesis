@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.world.phys.AABB
import org.joml.Vector3d
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.getShipsIntersecting
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Enderman-style escape from a chain that broke under it: the nearest safe floor (collider below, [HEADROOM] free
 * above) on its own village's ships first, then on any ship or the world near it; a wider ring when the near one has
 * none. Returns false when nothing is in reach; then it falls as normal.
 */
internal fun NameEaterEntity.teleportToSafeSurface(level: ServerLevel): Boolean {
    for (radius in RESCUE_RADII) {
        val columns = rescueColumns(radius)
        if (rescueOnVillage(level, columns) || rescueNearby(level, radius, columns)) return true
    }
    return false
}

private fun NameEaterEntity.rescueOnVillage(level: ServerLevel, columns: IntArray): Boolean {
    val village = level.nameEaterVillage(homeShipId) ?: return false
    val ships = level.shipObjectWorld.loadedShips
    var best: Ship? = null
    var bestDistance = Double.MAX_VALUE
    // Nearest village ship first; a village holds a few ships only.
    for (id in village.ships.values) {
        val ship = ships.getById(id) ?: continue
        val d = ship.transform.positionInWorld.distanceSquared(x, y, z)
        if (d < bestDistance) {
            bestDistance = d
            best = ship
        }
    }
    return best != null && rescueOnShip(level, best, columns)
}

private fun NameEaterEntity.rescueNearby(level: ServerLevel, radius: Int, columns: IntArray): Boolean {
    val reach = radius.toDouble()
    val box = AABB(x - reach, y - RESCUE_RISE, z - reach, x + reach, y + RESCUE_RISE, z + reach)
    for (ship in level.getShipsIntersecting(box)) if (rescueOnShip(level, ship, columns)) return true
    return rescueAt(level, null, x, y, z, columns)
}

private fun NameEaterEntity.rescueOnShip(level: ServerLevel, ship: Ship, columns: IntArray): Boolean {
    val local = ship.transform.worldToShip.transformPosition(Vector3d(x, y, z))
    return rescueAt(level, ship, local.x, local.y, local.z, columns)
}

/** Teleports to the first safe cell in [columns] round ([cx], [cy], [cz]) in [ship]'s frame (the world when null). */
@Suppress("LongParameterList") // A frame, its centre and the search order.
private fun NameEaterEntity.rescueAt(
    level: ServerLevel, ship: Ship?, cx: Double, cy: Double, cz: Double, columns: IntArray,
): Boolean {
    val bx = Math.floor(cx).toInt()
    val by = Math.floor(cy).toInt()
    val bz = Math.floor(cz).toInt()
    val cursor = BlockPos.MutableBlockPos()
    for (i in 0 until columns.size / 2) {
        val x = bx + columns[i * 2]
        val z = bz + columns[i * 2 + 1]
        if (ship != null && !ship.chunkClaim.contains(x shr 4, z shr 4)) continue
        val feet = level.nearestFloorFeetY(x, by, z, RESCUE_RISE, HEADROOM, cursor)
        if (feet == Int.MIN_VALUE) continue
        val to = Vector3d(x + HALF, feet.toDouble(), z + HALF)
        ship?.transform?.shipToWorld?.transformPosition(to)
        blink(level, to)
        return true
    }
    return false
}

private fun NameEaterEntity.blink(level: ServerLevel, to: Vector3d) {
    teleportFx(level)
    teleportTo(to.x, to.y, to.z)
    resetFallDistance()
    teleportFx(level)
}

/** The enderman blink: its sound and a portal-particle burst where the Name Eater stands. */
internal fun NameEaterEntity.teleportFx(level: ServerLevel) {
    level.playSound(null, x, y, z, SoundEvents.ENDERMAN_TELEPORT, SoundSource.NEUTRAL, 1f, 1f)
    level.sendParticles(
        ParticleTypes.PORTAL, x, y + bbHeight * HALF, z, PORTAL_COUNT,
        bbWidth * HALF, bbHeight * HALF, bbWidth * HALF, PORTAL_SPEED,
    )
}

private const val NEAR_RADIUS = 12
private const val FAR_RADIUS = 24
private const val RESCUE_RISE = 8
private const val HALF = 0.5
private const val PORTAL_COUNT = 32
private const val PORTAL_SPEED = 0.5

private val RESCUE_RADII = intArrayOf(NEAR_RADIUS, FAR_RADIUS)

// Built once on first use and only read after.
private val NEAR_COLUMNS: IntArray by lazy { nearestFirstColumns(NEAR_RADIUS) }
private val FAR_COLUMNS: IntArray by lazy { nearestFirstColumns(FAR_RADIUS) }

private fun rescueColumns(radius: Int): IntArray = if (radius == NEAR_RADIUS) NEAR_COLUMNS else FAR_COLUMNS
