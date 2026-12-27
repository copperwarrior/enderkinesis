package org.shipwrights.enderkinesis.client

import dev.architectury.networking.NetworkManager
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.client.multiplayer.ClientLevel
import org.shipwrights.enderkinesis.block.LatticeAssemblyNetwork
import org.shipwrights.enderkinesis.physics.LatticeCatchZone
import org.valkyrienskies.core.api.ships.ClientShip

/**
 * The sea reveal after a lattice assembly. It waits for the lattice zone of the new ship, hides that sea
 * until the zone is ready, then plays the patches. Visual only. Render thread only: the packet goes
 * through the client queue, and particles tick on the render thread.
 */
object LatticeAssemblyReveal {
    /** [frameSeconds] result: the ship has no reveal, so its sea shows at full. */
    const val NONE = -1f
    /** [frameSeconds] result: the reveal waits for the zone, so its sea does not show. */
    const val HIDDEN = -2f

    /** Ticks after the assembly that the client waits for the zone. Past it the reveal is dropped. */
    private const val WAIT_TICKS = 60L
    private const val TICKS_PER_SECOND = 20.0
    private const val MAX_REVEALS = 16
    private const val SEED_RANGE = 64

    private class Reveal(val usedX: Int, val usedY: Int, val usedZ: Int, val assemblyTick: Long) {
        var startTime = Double.NaN
        var seconds = NONE
        val seedX = Math.floorMod(usedX * 31 + usedZ * 17, SEED_RANGE).toFloat()
        val seedZ = Math.floorMod(usedZ * 29 + usedY * 13, SEED_RANGE).toFloat()
        var zone: LatticeCatchZone? = null
        val started: Boolean get() = !startTime.isNaN()
    }

    private val reveals = Long2ObjectOpenHashMap<Reveal>()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, LatticeAssemblyNetwork.ASSEMBLED) { buf, ctx ->
            val shipId = buf.readLong()
            val used = buf.readBlockPos()
            val assemblyTick = buf.readVarLong()
            ctx.queue {
                if (reveals.size < MAX_REVEALS) reveals.put(shipId, Reveal(used.x, used.y, used.z, assemblyTick))
            }
        }
    }

    fun clear() {
        reveals.clear()
        LatticeAssemblyHullFx.clear()
    }

    /** Drops reveals that ended, and waits that ran out. Call one time each frame. */
    fun sweep(level: ClientLevel, time: Double) {
        LatticeAssemblyHullFx.sweep(time)
        if (reveals.isEmpty()) return
        val it = reveals.values.iterator()
        while (it.hasNext()) {
            val r = it.next()
            val done = if (r.started) {
                (time - r.startTime) / TICKS_PER_SECOND >= REVEAL_END_SECONDS
            } else {
                level.gameTime - r.assemblyTick > WAIT_TICKS
            }
            if (done) it.remove()
        }
    }

    /**
     * The reveal time of the sea of [ship] this frame, in seconds, or [NONE] or [HIDDEN]. The reveal
     * starts on the first frame that the zone is [ready]: the hull mask and the shore map are there.
     */
    fun frameSeconds(ship: ClientShip, zone: LatticeCatchZone, time: Double, ready: Boolean): Float {
        if (reveals.isEmpty()) return NONE
        val r = reveals.get(ship.id) ?: return NONE
        r.zone = zone
        if (!r.started) {
            if (!ready) return HIDDEN
            r.startTime = time
            LatticeAssemblyHullFx.start(ship, r.usedX, r.usedY, r.usedZ, time)
        }
        r.seconds = ((time - r.startTime) / TICKS_PER_SECOND).toFloat()
        return r.seconds
    }

    fun seedX(shipId: Long): Float = reveals.get(shipId)?.seedX ?: 0f
    fun seedZ(shipId: Long): Float = reveals.get(shipId)?.seedZ ?: 0f

    /** The alpha factor of the sea of [shipId] at a world point, for draws that are not the shaders. */
    fun coverageAt(shipId: Long, x: Double, z: Double): Float {
        if (reveals.isEmpty()) return 1f
        val r = reveals.get(shipId) ?: return 1f
        if (!r.started) return 0f
        val zone = r.zone ?: return 1f
        val localX = (zone.localNx(x, z) * zone.ax).toFloat()
        val localZ = (zone.localNz(x, z) * zone.az).toFloat()
        return revealCoverage(localX, localZ, r.seconds, r.seedX, r.seedZ)
    }
}
