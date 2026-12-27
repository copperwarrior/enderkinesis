package org.shipwrights.enderkinesis.blockentity

import net.minecraft.core.BlockPos
import net.minecraft.util.Mth
import org.joml.Vector3d
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.physics.ContactPoint
import org.valkyrienskies.core.api.ships.PhysShip
import org.valkyrienskies.core.api.ships.properties.ShipId
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.api.util.UnavailableInKrunch
import org.valkyrienskies.core.api.world.properties.DimensionId
import org.valkyrienskies.mod.api.vsApi
import org.shipwrights.enderkinesis.util.movableMass
import org.shipwrights.enderkinesis.util.reducedMass
import java.util.concurrent.ConcurrentHashMap

/**
 * Fires only the explosive whose own block is at a contact, so a hit on the bow does not set off the stern.
 * Runs on the physics thread: only map reads and a volatile flag write here; Level.explode runs on the game thread.
 */
@OptIn(VsBeta::class)
object CrystalExplosiveCollisionRouter {

    /** Ship id → (shipyard block pos → BE). */
    private val byShip: ConcurrentHashMap<ShipId, ConcurrentHashMap<BlockPos, CrystalExplosiveBlockEntity>> =
        ConcurrentHashMap()

    /** Dimension id → (world block pos → BE). For world-placed explosives. */
    private val byWorld: ConcurrentHashMap<DimensionId, ConcurrentHashMap<BlockPos, CrystalExplosiveBlockEntity>> =
        ConcurrentHashMap()

    @Volatile private var registered: Boolean = false

    private val LOG = org.slf4j.LoggerFactory.getLogger("CrystalExplosiveRouter") // CE-DEBUG: strip
    private var dbgWindowEnd = 0L // CE-DEBUG: strip
    private var dbgCount = 0 // CE-DEBUG: strip

    private class ProbeScratch {
        val probe = Vector3d()
        val pos = BlockPos.MutableBlockPos()
    }

    // Per thread: two dimensions can step physics at the same time. Never passed to VS2.
    private val physScratch: ThreadLocal<ProbeScratch> = ThreadLocal.withInitial(::ProbeScratch)

    // Subscribes on the game thread; the callback runs on the physics thread. Konstant is the only target backend.
    @OptIn(UnavailableInKrunch::class)
    fun register() {
        if (registered) return
        registered = true
        vsApi.collisionStartEvent.on { event, _ ->
            handle(event)
        }
        // Terrain is one body: a ship that already touches the ground hits a world explosive as a PERSIST contact.
        vsApi.collisionPersistEvent.on { event, _ ->
            handle(event)
        }
    }

    fun addShip(be: CrystalExplosiveBlockEntity, shipId: ShipId) {
        byShip.computeIfAbsent(shipId) { ConcurrentHashMap() }[be.blockPos] = be
    }

    fun removeShip(be: CrystalExplosiveBlockEntity, shipId: ShipId) {
        val map = byShip[shipId] ?: return
        map.remove(be.blockPos, be)
        if (map.isEmpty()) byShip.remove(shipId, map)
    }

    fun addWorld(be: CrystalExplosiveBlockEntity, dim: DimensionId) {
        byWorld.computeIfAbsent(dim) { ConcurrentHashMap() }[be.blockPos] = be
    }

    fun removeWorld(be: CrystalExplosiveBlockEntity, dim: DimensionId) {
        val map = byWorld[dim] ?: return
        map.remove(be.blockPos, be)
        if (map.isEmpty()) byWorld.remove(dim, map)
    }

    // Collision callback: runs on the physics thread.
    @OptIn(PhysTickOnly::class)
    private fun handle(event: org.valkyrienskies.core.api.events.CollisionEvent) {
        val dim = event.dimensionId
        val shipBesA = byShip[event.shipIdA]
        val shipBesB = byShip[event.shipIdB]
        val worldBes = byWorld[dim]
        if (shipBesA == null && shipBesB == null && worldBes == null) return

        val physA = event.physLevel.getShipById(event.shipIdA)
        val physB = event.physLevel.getShipById(event.shipIdB)
        var effectiveMass = Double.NaN

        val scratch = physScratch.get()
        val probe = scratch.probe
        val probePos = scratch.pos
        for (contact in event.contactPoints) {
            // CE-DEBUG: strip
            if (worldBes != null && Math.abs(contact.velocity.dot(contact.normal)) > 1.0 && dbgAllow()) { // CE-DEBUG: strip
                LOG.info( // CE-DEBUG: strip
                    "[CE-dbg] ev={} dim={} A={} B={} physA={} physB={} sepn={} appr={} v={} n={} pos={} wb={}",
                    event.javaClass.simpleName, dim, event.shipIdA, event.shipIdB, physA != null, physB != null,
                    contact.separation, -contact.velocity.dot(contact.normal), contact.velocity, contact.normal,
                    contact.position, worldBes.keys,
                )
            }
            // Stale manifold restart: the bodies were already apart when the start event arrived.
            if (contact.separation > SEPARATION_EPSILON) continue
            // Normal component only: sliding and pulling apart (a tome yank) are not hits.
            // Normal points B to A and velocity is vA - vB, so a positive value is approach; bounces are negative.
            val approach = -contact.velocity.dot(contact.normal)
            // Resting PERSIST contacts arrive every step; skip the map probes when no fire can follow.
            if (approach < DETONATION_SPEED) continue
            val hitA = if (shipBesA != null && physA != null) {
                findShipSide(shipBesA, physA, contact, 1.0, probe, probePos)
            } else {
                null
            }
            val hitB = if (shipBesB != null && physB != null) {
                findShipSide(shipBesB, physB, contact, -1.0, probe, probePos)
            } else {
                null
            }
            val hitWorld = when {
                worldBes == null -> null
                physA == null -> findWorldSide(worldBes, contact, 1.0, probePos)
                physB == null -> findWorldSide(worldBes, contact, -1.0, probePos)
                else -> null
            }
            LOG.info("[CE-dbg] hits appr={} A={} B={} world={}", approach, hitA, hitB, hitWorld) // CE-DEBUG: strip
            if (hitA == null && hitB == null && hitWorld == null) continue
            if (effectiveMass.isNaN()) {
                // The share of kinetic energy a two-body hit can spend.
                effectiveMass = reducedMass(
                    event.physLevel.movableMass(event.shipIdA),
                    event.physLevel.movableMass(event.shipIdB),
                )
            }
            val energy = 0.5 * effectiveMass * approach * approach
            if (energy <= 0.0) continue
            hitA?.queueHit(energy)
            hitB?.queueHit(energy)
            hitWorld?.queueHit(energy)
        }
    }

    // CE-DEBUG: strip. At most 40 lines per real second; racy across dimensions, fine for debug.
    private fun dbgAllow(): Boolean {
        val now = System.nanoTime()
        if (now - dbgWindowEnd >= 0L) {
            dbgWindowEnd = now + 1_000_000_000L
            dbgCount = 0
        }
        return dbgCount++ < 40
    }

    // Called only from [handle], on the physics thread.
    @OptIn(PhysTickOnly::class)
    private fun findShipSide(
        map: ConcurrentHashMap<BlockPos, CrystalExplosiveBlockEntity>,
        ship: PhysShip,
        contact: ContactPoint,
        side: Double,
        probe: Vector3d,
        probePos: BlockPos.MutableBlockPos,
    ): CrystalExplosiveBlockEntity? {
        val pos = contact.position
        val n = contact.normal
        probe.set(
            pos.x() + side * n.x() * PROBE_DEPTH,
            pos.y() + side * n.y() * PROBE_DEPTH,
            pos.z() + side * n.z() * PROBE_DEPTH,
        )
        ship.transform.worldToShip.transformPosition(probe)
        return explosiveNear(map, probe.x, probe.y, probe.z, probePos)
    }

    // Called only from [handle], on the physics thread.
    @OptIn(PhysTickOnly::class)
    private fun findWorldSide(
        map: ConcurrentHashMap<BlockPos, CrystalExplosiveBlockEntity>,
        contact: ContactPoint,
        side: Double,
        probePos: BlockPos.MutableBlockPos,
    ): CrystalExplosiveBlockEntity? {
        val pos = contact.position
        val n = contact.normal
        return explosiveNear(
            map,
            pos.x() + side * n.x() * PROBE_DEPTH,
            pos.y() + side * n.y() * PROBE_DEPTH,
            pos.z() + side * n.z() * PROBE_DEPTH,
            probePos,
        )
    }

    /** The explosive whose block, grown by [EDGE_SLACK], holds the point. Contacts on a lone block sit on its
     *  edges and corners, where floor() alone can pick the empty neighbour. */
    private fun explosiveNear(
        map: ConcurrentHashMap<BlockPos, CrystalExplosiveBlockEntity>,
        x: Double, y: Double, z: Double,
        probePos: BlockPos.MutableBlockPos,
    ): CrystalExplosiveBlockEntity? {
        val x0 = Mth.floor(x - EDGE_SLACK)
        val y0 = Mth.floor(y - EDGE_SLACK)
        val z0 = Mth.floor(z - EDGE_SLACK)
        val x1 = Mth.floor(x + EDGE_SLACK)
        val y1 = Mth.floor(y + EDGE_SLACK)
        val z1 = Mth.floor(z + EDGE_SLACK)
        for (bx in x0..x1) for (by in y0..y1) for (bz in z0..z1) {
            map[probePos.set(bx, by, bz)]?.let { return it }
        }
        return null
    }

    /** How far to probe inside each contact body along the contact normal when
     *  resolving "which block sits at the contact". Smaller than 0.5 (half a block)
     *  so a probe always lands in the touching block, never in its neighbour. */
    private const val PROBE_DEPTH: Double = 0.1

    /** Below [PROBE_DEPTH], so the grown box never reaches past the contact into the other body. */
    private const val EDGE_SLACK: Double = 0.02

    /** Tolerated positive [ContactPoint.separation] before a contact is treated as
     *  "not actually in contact". A few cm of slack absorbs floating-point noise + the
     *  tail of a contact-manifold restart without rejecting real glancing impacts. */
    private const val SEPARATION_EPSILON: Float = 0.05f

    /** Normal approach speed (m/s) at the contact. Mass-independent, like a Kerbal crash tolerance: about a
     *  5-block fall; landings and dock bumps stay under it, rams at cruise speed go over it. */
    private const val DETONATION_SPEED: Double = 10.0

    /** In singleplayer the JVM lives across worlds, and VS2 ids start again in each save. */
    fun clearSession() {
        byShip.clear()
        byWorld.clear()
        CrystalExplosiveBlockEntity.clearSession()
    }
}
