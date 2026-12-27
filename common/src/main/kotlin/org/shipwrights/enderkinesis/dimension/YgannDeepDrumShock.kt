package org.shipwrights.enderkinesis.dimension

import net.minecraft.server.level.ServerLevel
import org.joml.Vector3d
import org.shipwrights.enderkinesis.physics.LauncherRecoilAttachment
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import kotlin.math.sqrt

/** The Deep Drum swells push the ships in the Ygann Abyss outward from the drum source as each one crosses. */
@OptIn(GameTickOnly::class)
internal object YgannDeepDrumShock {

    // Server thread only. Ship id → bit i set when swell i already pushed it in this Drum.
    private val pushed = HashMap<Long, Int>()
    private var drumStart = Long.MIN_VALUE

    fun reset() {
        pushed.clear()
        drumStart = Long.MIN_VALUE
    }

    /** [now] and [startTick] are level game ticks, the clock the client draws the swells from. */
    fun tick(level: ServerLevel, placement: SeaEventPlacement, startTick: Long, now: Long) {
        if (startTick != drumStart) {
            pushed.clear()
            drumStart = startTick
        }
        val elapsed = (now - startTick) / TICKS_PER_SEC
        val elapsedPrev = elapsed - 1.0 / TICKS_PER_SEC
        val sourceX = placement.drumSourceX()
        val sourceZ = placement.drumSourceZ()
        val seaY = killPlaneY(level.minBuildHeight) + YGANN_SEA_ABOVE_KILL_PLANE
        val dimension = level.dimensionId
        // Loaded ships only, and the crossing test keeps each push to one tick per swell.
        for (ship in level.shipObjectWorld.loadedShips) {
            if (ship.chunkClaimDimension != dimension || ship.isStatic) continue
            val com = ship.transform.positionInWorld
            val dx = com.x() - sourceX
            val dz = com.z() - sourceZ
            val dist = sqrt(dx * dx + dz * dz)
            if (dist < 1.0) continue
            for (i in 0 until DRUM_SWELLS) {
                val dv = drumShockDv(i, elapsedPrev, elapsed, dist, com.y() - seaY)
                if (dv <= 0.0) continue
                val done = pushed.getOrDefault(ship.id, 0)
                if (done and (1 shl i) != 0) continue
                pushed[ship.id] = done or (1 shl i)
                push(ship, dx / dist, dz / dist, dv)
            }
        }
    }

    private fun push(ship: LoadedServerShip, nx: Double, nz: Double, dv: Double) {
        val mass = ship.inertiaData.mass
        if (mass <= 0.0) return
        val impulse = mass * dv
        val com = ship.transform.positionInWorld
        // At the COM, so the push moves the ship and does not turn it.
        ship.getOrPutAttachment(LauncherRecoilAttachment::class.java) { LauncherRecoilAttachment() }
            .enqueue(Vector3d(com), Vector3d(nx * impulse, impulse * DRUM_SHOCK_UP_SHARE, nz * impulse))
    }
}
