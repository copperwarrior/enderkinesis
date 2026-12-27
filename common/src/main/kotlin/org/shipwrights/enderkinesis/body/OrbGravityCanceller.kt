package org.shipwrights.enderkinesis.body

import dev.architectury.event.events.common.TickEvent
import it.unimi.dsi.fastutil.longs.LongArrayList
import net.minecraft.server.level.ServerLevel
import org.joml.Quaterniond
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.common.dimensionId
import java.util.concurrent.ConcurrentHashMap
import org.shipwrights.enderkinesis.dimension.bodyKillY
import org.shipwrights.enderkinesis.dimension.isBelowKillPlane
import org.shipwrights.enderkinesis.util.gravity
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.PhysTickOnly

/**
 * Server-side registry of orb body IDs + each body's anchor world
 * position. Backed by per-level [OrbWorldData] for save-file
 * persistence; an in-memory mirror keyed by `Level.dimensionId` is
 * kept alongside so the phys-tick read path doesn't have to touch
 * MC SavedData from outside the game thread.
 *
 *  Server-main thread calls [add] / [remove] (via the block placement
 *  hook). Phys thread calls [forEachIn] (read-only). The mirror is a
 *  [ConcurrentHashMap]; reads tolerate a one-tick stale view.
 */
object OrbBodyRegistry {

    private val byDimension: MutableMap<String, MutableMap<Long, Vector3d>> = ConcurrentHashMap()

    /** Counts each change of the table. The physics tick reads it to know that its list of
     *  simulated orbs is old. */
    @Volatile
    var version: Int = 0
        private set

    fun add(level: ServerLevel, bodyId: Long, anchor: Vector3dc) {
        if (bodyId == 0L) return
        OrbWorldData.get(level).put(bodyId, anchor)
        memMirror(level.dimensionId)[bodyId] = Vector3d(anchor)
        version++
        level.bodyUnits.join(orbUnitKey(anchor), bodyId, OrbCodec, ownStatic = false)
        OrbBodyNetwork.broadcastAdded(level, bodyId, anchor)
    }

    fun remove(level: ServerLevel, bodyId: Long) {
        if (bodyId == 0L) return
        OrbWorldData.get(level).remove(bodyId)
        byDimension[level.dimensionId]?.remove(bodyId)
        version++
        level.bodyUnits.leave(bodyId)
        OrbBodyNetwork.broadcastRemoved(level, bodyId)
    }

    fun rehydrate(level: ServerLevel) {
        val data = OrbWorldData.get(level)
        val mirror = memMirror(level.dimensionId)
        mirror.clear()
        val units = level.bodyUnits
        for ((id, anchor) in data.snapshot()) {
            mirror[id] = Vector3d(anchor)
            units.join(orbUnitKey(anchor), id, OrbCodec, ownStatic = false)
        }
        version++
    }

    fun anchorOf(level: ServerLevel, bodyId: Long): Vector3dc? = byDimension[level.dimensionId]?.get(bodyId)

    fun forEachIn(dimensionId: String, action: (Long, Vector3dc) -> Unit) {
        byDimension[dimensionId]?.forEach { (id, anchor) -> action(id, anchor) }
    }

    // Server thread only.
    private val nearCaches: MutableMap<String, OrbNear.Cache> = HashMap()

    /** Ids of the orbs of [level] near a player. Server thread only; the array is shared. */
    fun near(level: ServerLevel): LongArray {
        val dimensionId = level.dimensionId
        val orbs = byDimension[dimensionId] ?: return NO_IDS
        return nearCaches.getOrPut(dimensionId) { OrbNear.Cache() }.get(level, orbs.keys)
    }

    private val NO_IDS = LongArray(0)

    /** True when no dimension has an orb. For the per-move fast exit; any thread. */
    fun hasNone(): Boolean {
        for (orbs in byDimension.values) if (orbs.isNotEmpty()) return false
        return true
    }

    fun contains(level: ServerLevel, bodyId: Long): Boolean =
        OrbWorldData.get(level).contains(bodyId)

    // Server thread only.
    private val fallen = LongArrayList()

    /** An orb pushed past its anchor pull range drifts without gravity, so it can cross the kill plane. Server thread. */
    fun cullFallen(level: ServerLevel) {
        val killY = level.bodyKillY()
        if (killY == Double.NEGATIVE_INFINITY || level.gameTime % CULL_TICKS != 0L) return
        val orbs = byDimension[level.dimensionId] ?: return
        val bodies = level.shipObjectWorld.loadedBodies
        fallen.clear()
        for (id in orbs.keys) {
            val y = bodies.getById(id)?.kinematics?.position?.y() ?: continue
            if (isBelowKillPlane(y, killY)) fallen.add(id)
        }
        for (i in 0 until fallen.size) {
            val id = fallen.getLong(i)
            remove(level, id)
            level.deleteBodyWhenLanded(id)
        }
        fallen.clear()
    }

    private const val CULL_TICKS = 20L

    private fun memMirror(dimensionId: String): MutableMap<Long, Vector3d> =
        byDimension.computeIfAbsent(dimensionId) { ConcurrentHashMap() }
}

/** Hooks the global phys-tick event for each orb body:
 *    1. Cancels gravity (+mass·g straight up).
 *    2. Gently springs the body back to its anchor pos if within
 *       [ANCHOR_PULL_RANGE] blocks. Critically-damped spring so the
 *       body returns smoothly without oscillation.
 *
 *  Tuning: spring is intentionally soft so the orb doesn't snap back
 *  the instant a player nudges it — they should be able to push it
 *  around for a couple seconds before it drifts home. Outside the
 *  range the orb is "free", no pull at all. */
object OrbGravityCanceller {

    /** Outside this radius (blocks = m) we don't pull at all. */
    private const val ANCHOR_PULL_RANGE: Double = 32.0
    /** Anchor spring stiffness `k` (N / m / kg). Acceleration toward
     *  anchor is `k · distance`, so at the 32-block edge the pull is
     *  `0.5 · 32 = 16 m/s²` — about 1.6× gravity, enough to recover
     *  without slamming. */
    private const val SPRING_K: Double = 0.5
    /** Anchor damping `c` (1 / s). Critically damped against
     *  `SPRING_K`: `c ≈ 2·sqrt(k) ≈ 1.4`. Tuned a hair under so the
     *  return has a faint coast at the end. */
    private const val DAMPING: Double = 1.2

    /** Wylland Tome grab spring stiffness (per kg). Matches the
     *  existing [WyllandTomeForceInducer.POSITION_STIFFNESS] so the
     *  tome's pull feels the same on orbs as it does on ships. */
    private const val TOME_SPRING_K: Double = 20.0
    /** Wylland Tome grab damping. Matches
     *  [WyllandTomeForceInducer.POSITION_DAMPING]. */
    private const val TOME_DAMPING: Double = 10.0
    /** Wylland Tome rotation stiffness. Matches
     *  [WyllandTomeForceInducer.ROTATION_STIFFNESS]. */
    private const val TOME_ROT_K: Double = 40.0
    /** Wylland Tome rotation damping. Matches
     *  [WyllandTomeForceInducer.ROTATION_DAMPING]. */
    private const val TOME_ROT_DAMPING: Double = 12.0

    @Volatile private var registered: Boolean = false

    /** The orbs that VS2 simulates now. The orb table has no upper limit (orbs are
     *  permanent), and most of its bodies are not loaded; a full pass at 60 Hz is the cost. */
    private class ActiveOrbs {
        val ids = LongArrayList()
        val anchors = ArrayList<Vector3dc>()
        var framesToScan = 0
        var seenVersion = -1
    }

    private val activeByDimension = ConcurrentHashMap<String, ActiveOrbs>()

    /** Physics frames between full passes. A body that loads in between falls for this
     *  time at most (10 frames: about 0.14 m), then the anchor spring returns it. */
    private const val RESCAN_FRAMES = 10

    // Subscribes on the game thread; the callback runs on the physics thread.
    @OptIn(PhysTickOnly::class, VsBeta::class)
    fun register() {
        if (registered) return
        registered = true
        onServerLevelPostTick(TickEvent.ServerLevelTick(OrbBodyRegistry::cullFallen))
        vsApi.physTickEvent.on { event, _ ->
            val physLevel = event.world
            val dim = physLevel.dimension
            val gravity = physLevel.gravity()
            val forceScratch = Vector3d()
            val toAnchor = Vector3d()
            val torqueScratch = Vector3d()
            val active = activeByDimension.computeIfAbsent(dim) { ActiveOrbs() }
            val version = OrbBodyRegistry.version
            if (--active.framesToScan <= 0 || active.seenVersion != version) {
                active.framesToScan = RESCAN_FRAMES
                active.seenVersion = version
                active.ids.clear()
                active.anchors.clear()
                OrbBodyRegistry.forEachIn(dim) { bodyId, anchor ->
                    if (physLevel.getBodyById(bodyId) != null) {
                        active.ids.add(bodyId)
                        active.anchors.add(anchor)
                    }
                }
            }
            for (i in 0 until active.ids.size) {
                val bodyId = active.ids.getLong(i)
                val anchor = active.anchors[i]
                val body = physLevel.getBodyById(bodyId) ?: continue
                val mass = body.inertiaData.mass
                if (mass <= 0.0) continue

                // Counter-gravity.
                forceScratch.set(0.0, mass * gravity, 0.0)

                val pos = body.kinematics.position
                val vel = body.kinematics.velocity

                // Wylland Tome grab takes priority over the home spring
                // — the player is actively positioning the orb, so the
                // home-spring shouldn't fight them. When no tome grab
                // is active, fall back to the anchor pull-back.
                val tomeTarget = OrbGrabState.targetFor(bodyId)
                if (tomeTarget != null) {
                    toAnchor.set(tomeTarget).sub(pos)
                    forceScratch.x += mass * (TOME_SPRING_K * toAnchor.x - TOME_DAMPING * vel.x())
                    forceScratch.y += mass * (TOME_SPRING_K * toAnchor.y - TOME_DAMPING * vel.y())
                    forceScratch.z += mass * (TOME_SPRING_K * toAnchor.z - TOME_DAMPING * vel.z())
                } else {
                    // Spring pull-back when within range. `toAnchor` is
                    // anchor - current position. Acceleration = `k·delta -
                    // c·velocity`, scaled to force by mass. Skip the pull
                    // entirely once `|delta| > ANCHOR_PULL_RANGE`.
                    toAnchor.set(anchor).sub(pos)
                    val dist = toAnchor.length()
                    if (dist > 0.0 && dist <= ANCHOR_PULL_RANGE) {
                        forceScratch.x += mass * (SPRING_K * toAnchor.x - DAMPING * vel.x())
                        forceScratch.y += mass * (SPRING_K * toAnchor.y - DAMPING * vel.y())
                        forceScratch.z += mass * (SPRING_K * toAnchor.z - DAMPING * vel.z())
                    }
                }

                // The mass is world mass; Body variants would add s³ (force) and s⁵ (torque) on a scaled orb.
                // VS2 queues the vector by reference, so pass a copy of the scratch.
                body.applyWorldForceToBodyPos(Vector3d(forceScratch), Vector3d())

                // Rotational PD control while the Tome holds the orb.
                // Same algorithm as [WyllandTomeForceInducer]'s
                // rotation branch but adapted to body API: compute the
                // shortest-arc small-angle vector between the body's
                // current rotation and the grab's ideal rotation, add
                // PD damping against angular velocity, and apply the
                // result as a world torque.
                val idealRot = OrbGrabState.idealRotationFor(bodyId)
                if (idealRot != null) {
                    val curRot = body.kinematics.rotation
                    val curRotInv = Quaterniond(curRot).invert()
                    val rotDiff = Quaterniond(idealRot).mul(curRotInv).normalize().invert()
                    torqueScratch.set(rotDiff.x * 2.0, rotDiff.y * 2.0, rotDiff.z * 2.0)
                        .mul(TOME_ROT_K)
                    if (rotDiff.w > 0.0) torqueScratch.mul(-1.0)
                    val angVel = body.kinematics.angularVelocity
                    torqueScratch.x -= TOME_ROT_DAMPING * angVel.x()
                    torqueScratch.y -= TOME_ROT_DAMPING * angVel.y()
                    torqueScratch.z -= TOME_ROT_DAMPING * angVel.z()
                    // Multiply by mass (the inertia tensor is diag(mass)
                    // by construction in `OrbOfPotentialManager`, so
                    // the `R · I · R⁻¹` sandwich the ship inducer uses
                    // collapses to a scalar multiply).
                    torqueScratch.mul(mass)
                    body.applyWorldTorque(Vector3d(torqueScratch))
                }
            }
        }
    }
}
