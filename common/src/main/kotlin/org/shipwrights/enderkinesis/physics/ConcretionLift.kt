package org.shipwrights.enderkinesis.physics

import dev.architectury.event.events.common.TickEvent
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import java.util.concurrent.ConcurrentHashMap
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.Blocks
import org.joml.Matrix3dc
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GreatChains
import org.shipwrights.enderkinesis.teleport.putChainAndVineLinks
import org.shipwrights.enderkinesis.util.ServerTicks
import org.shipwrights.enderkinesis.util.gravity
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.PhysShip
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.api.world.PhysLevel
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.common.BlockStateInfo
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Mundane concretion lift and drag on the ships that hold them. Each concretion carries up to [HELD_STONE_BLOCKS] of stone. */
@OptIn(PhysTickOnly::class, VsBeta::class)
object ConcretionLift {

    /**
     * One game tick of concretions in one dimension: the mass that each ship's concretions can carry, the chain load
     * on it, and its push (N) away from the other held ships.
     */
    private class Snapshot(
        val shipIds: LongArray, val capMass: DoubleArray, val chainLoad: DoubleArray,
        val pushX: DoubleArray, val pushZ: DoubleArray, val tick: Int,
    )

    /** Stone blocks that one concretion holds aloft, at VS2's stone mass. */
    const val HELD_STONE_BLOCKS = 125

    /** 1/s, on the carried mass: a lone concretion's drift halves in about 1.4 s. */
    const val LINEAR_DRAG = 0.5

    /** 1/s, on the carried share of the inertia. */
    const val ANGULAR_DRAG = 0.5

    /** Lift point above the COM, in gyration radii: a 300-1000 t fragment swings back to upright in about 3 s. */
    const val RIGHTING_ARM_GYRATIONS = 1.0

    /** VS2's own stone mass when no datapack gives one. */
    private const val DEFAULT_STONE_MASS = 2500.0

    private const val STALE_TICKS = 2

    /** Ticks between rebuilds of the linked-ship map; the rebuild makes new lists, so it does not run each tick. */
    private const val LINK_REFRESH_TICKS = 20L
    private const val NO_ROOT = Long.MIN_VALUE

    // Written on the server thread, read on the physics thread. Keyed by VS dimension id.
    private val snapshots = ConcurrentHashMap<String, Snapshot>()

    // Server thread only: concretions held by each ship this tick.
    private val pending = HashMap<String, Long2IntOpenHashMap>()

    // Server thread only: the repulsion inputs, reused each tick.
    private val repulsion = ConcretionRepulsion()
    private var boxMinX = DoubleArray(0)
    private var boxMaxX = DoubleArray(0)
    private var boxMinZ = DoubleArray(0)
    private var boxMaxZ = DoubleArray(0)
    private var heldMass = DoubleArray(0)

    // Server thread only: for each VS dimension, each chain- or vine-linked ship to the root ship of its linked group.
    private val groupRoots = HashMap<String, Long2LongOpenHashMap>()
    private val groupsBuiltAt = HashMap<String, Long>()
    private val links = Long2ObjectOpenHashMap<LongArrayList>()
    private val rootIndex = Long2IntOpenHashMap().apply { defaultReturnValue(-1) }
    private var repelGroup = IntArray(0)

    @Volatile private var registered = false

    /** [capMassPerConcretion] for the physics thread, which must not ask VS2's mass providers. */
    @Volatile var capMassEach: Double = HELD_STONE_BLOCKS * DEFAULT_STONE_MASS
        private set

    fun register() {
        if (registered) return
        registered = true
        onServerLevelPostTick(TickEvent.ServerLevelTick(::publish))
        vsApi.physTickEvent.on { event, _ -> tick(event.world) }
    }

    fun clearSession() {
        snapshots.clear()
        pending.clear()
        groupRoots.clear()
        groupsBuiltAt.clear()
        links.clear()
        rootIndex.clear()
    }

    /** Call each game tick for each concretion that is part of ship [shipId]. Server thread. */
    fun hold(level: ServerLevel, shipId: Long) {
        pending.getOrPut(level.dimensionId) { Long2IntOpenHashMap() }.addTo(shipId, 1)
    }

    /** VS2 resolves the mass from its datapacks, so a pack that changes stone changes the hold too. */
    fun capMassPerConcretion(): Double =
        HELD_STONE_BLOCKS * (BlockStateInfo.get(Blocks.STONE.defaultBlockState())?.first ?: DEFAULT_STONE_MASS)

    private fun publish(level: ServerLevel) {
        capMassEach = capMassPerConcretion()
        val dimension = level.dimensionId
        val held = pending[dimension]
        if (held == null || held.isEmpty()) {
            snapshots.remove(dimension)
            return
        }
        val n = held.size
        val ids = LongArray(n)
        val caps = DoubleArray(n)
        val loads = DoubleArray(n)
        val capEach = capMassEach
        var i = 0
        val it = held.long2IntEntrySet().fastIterator()
        while (it.hasNext()) {
            val e = it.next()
            ids[i] = e.longKey
            caps[i] = e.intValue * capEach
            loads[i] = GreatChains.hangingLoad(level, e.longKey)
            i++
        }
        held.clear()
        val pushX = DoubleArray(n)
        val pushZ = DoubleArray(n)
        solveRepulsion(level, ids, caps, loads, pushX, pushZ)
        snapshots[dimension] = Snapshot(ids, caps, loads, pushX, pushZ, ServerTicks.now)
    }

    /** World boxes come from the server ship; the field is soft (period ~50 s), so one tick of lag is harmless. */
    private fun solveRepulsion(
        level: ServerLevel, ids: LongArray, caps: DoubleArray, loads: DoubleArray, pushX: DoubleArray, pushZ: DoubleArray,
    ) {
        val n = min(ids.size, CONCRETION_REPEL_MAX_SHIPS)
        if (boxMinX.size < n) {
            boxMinX = DoubleArray(n)
            boxMaxX = DoubleArray(n)
            boxMinZ = DoubleArray(n)
            boxMaxZ = DoubleArray(n)
            heldMass = DoubleArray(n)
            repelGroup = IntArray(n)
        }
        groupsOf(level, ids, n)
        val ships = level.shipObjectWorld.loadedShips
        for (i in 0 until n) {
            val ship = ships.getById(ids[i])
            if (ship == null) {
                heldMass[i] = 0.0
                boxMinX[i] = 0.0
                boxMaxX[i] = 0.0
                boxMinZ[i] = 0.0
                boxMaxZ[i] = 0.0
                continue
            }
            val box = ship.worldAABB
            boxMinX[i] = box.minX()
            boxMaxX[i] = box.maxX()
            boxMinZ[i] = box.minZ()
            boxMaxZ[i] = box.maxZ()
            heldMass[i] = concretionHeldMass(ship.inertiaData.mass + loads[i], caps[i])
        }
        // A chained village drifts as one group, so its chains carry none of the push.
        repulsion.solve(n, boxMinX, boxMaxX, boxMinZ, boxMaxZ, heldMass, level.gravity(), pushX, pushZ, repelGroup)
    }

    /** Fills [repelGroup] for the first [n] of [ids]: the index of the first ship of the same linked group. */
    private fun groupsOf(level: ServerLevel, ids: LongArray, n: Int) {
        val roots = linkedRoots(level)
        rootIndex.clear()
        for (i in 0 until n) {
            val linked = roots.get(ids[i])
            val root = if (linked == NO_ROOT) ids[i] else linked
            val first = rootIndex.get(root)
            if (first < 0) {
                rootIndex.put(root, i)
                repelGroup[i] = i
            } else {
                repelGroup[i] = first
            }
        }
    }

    /**
     * Each chain- or vine-linked ship of [level] to its group's root, from the same links as BodyUnits, through ships
     * that take no part too. Rebuilt every [LINK_REFRESH_TICKS], as the rebuild makes new lists.
     */
    private fun linkedRoots(level: ServerLevel): Long2LongOpenHashMap {
        val dimension = level.dimensionId
        val roots = groupRoots.getOrPut(dimension) { Long2LongOpenHashMap().apply { defaultReturnValue(NO_ROOT) } }
        val now = ServerTicks.now.toLong()
        val built = groupsBuiltAt[dimension]
        if (built != null && now - built < LINK_REFRESH_TICKS) return roots
        groupsBuiltAt[dimension] = now
        links.clear()
        putChainAndVineLinks(level, links)
        roots.clear()
        val it = links.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val e = it.next()
            val ends = e.value
            for (k in 0 until ends.size) union(roots, e.longKey, ends.getLong(k))
        }
        val keys = roots.keys.toLongArray()
        for (id in keys) roots.put(id, find(roots, id))
        return roots
    }

    private fun union(parent: Long2LongOpenHashMap, a: Long, b: Long) {
        val ra = find(parent, a)
        val rb = find(parent, b)
        if (ra != rb) parent.put(ra, rb)
        if (!parent.containsKey(rb)) parent.put(rb, rb)
    }

    /** Iterative, with path halving; at most one step for each ship in [parent]. */
    private fun find(parent: Long2LongOpenHashMap, id: Long): Long {
        var x = id
        repeat(parent.size + 1) {
            val p = parent.get(x)
            if (p == NO_ROOT || p == x) return x
            val grand = parent.get(p)
            if (grand != NO_ROOT) parent.put(x, grand)
            x = p
        }
        return x
    }

    private fun tick(physLevel: PhysLevel) {
        if (snapshots.isEmpty()) return
        val snapshot = snapshots[physLevel.dimension] ?: return
        if (ServerTicks.now - snapshot.tick > STALE_TICKS) return
        val gravity = physLevel.gravity()
        for (i in snapshot.shipIds.indices) {
            val ship = physLevel.getShipById(snapshot.shipIds[i]) ?: continue
            if (ship.isStatic || ship.mass <= 0.0) continue
            apply(ship, snapshot.capMass[i], snapshot.chainLoad[i], gravity, snapshot.pushX[i], snapshot.pushZ[i])
        }
    }

    private fun apply(ship: PhysShip, capMass: Double, chainLoad: Double, gravity: Double, pushX: Double, pushZ: Double) {
        val mass = ship.mass
        val held = concretionHeldMass(mass, capMass)
        // ship.mass leaves out the Great Chain that hangs on its welded staples; the lift carries that weight too.
        val lift = concretionHeldMass(mass + chainLoad, capMass)
        // The push acts at the COM, so it never fights the righting couple.
        val force = Vector3d(ship.velocity).mul(-LINEAR_DRAG * held).add(pushX, lift * gravity, pushZ)
        // momentOfInertia is in ship axes; ω and applyWorldTorque are world-frame. VS2 queues both vectors by reference.
        val torque = ship.momentOfInertia.transformInWorld(ship.transform.shipToWorldRotation, ship.angularVelocity, Vector3d())
            .mul(-ANGULAR_DRAG * held / mass)
        concretionRightingTorque(
            ship.transform.shipToWorldRotation, concretionRightingArm(ship.momentOfInertia, mass), lift * gravity, torque,
        )
        // VS2 throws on a non-finite wrench, and that ends the server.
        if (!force.isFinite || !torque.isFinite) return
        ship.applyWorldForceToBodyPos(force)
        ship.applyWorldTorque(torque)
    }
}

/** Height of the lift point above the COM: [ConcretionLift.RIGHTING_ARM_GYRATIONS] times the gyration radius about the ship's level axes. */
fun concretionRightingArm(inertia: Matrix3dc, mass: Double): Double =
    ConcretionLift.RIGHTING_ARM_GYRATIONS * sqrt((inertia.m00() + inertia.m22()) / (2.0 * mass))

/**
 * Adds to [dest] the world torque of a vertical [liftForce] that acts [arm] up the ship's own Y axis from the COM.
 * The point must turn with the ship: on the world vertical through the COM the lift has no moment.
 */
fun concretionRightingTorque(rotation: Quaterniondc, arm: Double, liftForce: Double, dest: Vector3d): Vector3d {
    // World X and Z of the ship's +Y axis (second column of the rotation matrix).
    val upX = 2.0 * (rotation.x() * rotation.y() - rotation.w() * rotation.z())
    val upZ = 2.0 * (rotation.y() * rotation.z() + rotation.w() * rotation.x())
    val k = arm * liftForce
    return dest.add(-upZ * k, 0.0, upX * k)
}

/** The ship mass that its concretions carry: all of it up to their cap, never more. */
fun concretionHeldMass(shipMass: Double, capMass: Double): Double = max(0.0, min(shipMass, capMass))

/** Steady sink speed (m/s) of a ship under the capped lift and the capped linear drag. */
fun concretionSinkSpeed(shipMass: Double, capMass: Double, gravity: Double, linearDrag: Double): Double {
    val held = concretionHeldMass(shipMass, capMass)
    if (held <= 0.0) return Double.POSITIVE_INFINITY
    return (shipMass - held) * gravity / (linearDrag * held)
}
