package org.shipwrights.enderkinesis.teleport

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.TickEvent
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.block.BindingRootsMerger
import org.shipwrights.enderkinesis.blockentity.OrbOfLinkingBlockEntity
import org.shipwrights.enderkinesis.body.CrepusculightChains
import org.shipwrights.enderkinesis.body.GreatChainNative
import org.shipwrights.enderkinesis.body.MundaneConcretions
import org.shipwrights.enderkinesis.body.bodyUnits // STATIC-DEBUG: strip
import org.shipwrights.enderkinesis.body.greatChainNative
import org.shipwrights.enderkinesis.body.onBodyJointsChanged
import org.shipwrights.enderkinesis.body.onBodyLeftDimension
import org.shipwrights.enderkinesis.physics.QuiescentCradleHold
import org.shipwrights.enderkinesis.util.STATIC_DEBUG // STATIC-DEBUG: strip
import org.shipwrights.enderkinesis.util.ShipBlockMove
import org.shipwrights.enderkinesis.util.ShipMoves
import org.shipwrights.enderkinesis.util.ShipyardShifts
import org.shipwrights.enderkinesis.util.hasHeightFor
import org.shipwrights.enderkinesis.util.modelY
import org.shipwrights.enderkinesis.util.onServerPostTick
import org.shipwrights.enderkinesis.util.shipyardShiftSince
import org.shipwrights.enderkinesis.util.staticDebugNote // STATIC-DEBUG: strip
import org.shipwrights.enderkinesis.vine.VineJumps
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.events.ShipTeleportEvent
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.api.world.PhysLevel
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.common.ValkyrienSkiesMod
import org.valkyrienskies.mod.common.getLevelFromDimensionId
import org.valkyrienskies.mod.common.dimensionId // STATIC-DEBUG: strip
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld

/** The world-to-world map that VS applies to each body of a jump group (ShipObjectServerWorld.fromDelta). */
class JumpMove(
    oldAnchor: Vector3dc, oldRotation: Quaterniondc, newAnchor: Vector3dc, newRotation: Quaterniondc, private val scale: Double,
) {
    private val oldAnchor = Vector3d(oldAnchor)
    private val oldRotationInv = Quaterniond(oldRotation).invert()
    private val newAnchor = Vector3d(newAnchor)
    private val newRotation = Quaterniond(newRotation)

    init {
        require(scale.isFinite() && scale > 0.0) { "jump scale $scale" }
    }

    /** Moves [p] in place and returns it. */
    fun apply(p: Vector3d): Vector3d = p.sub(oldAnchor).rotate(oldRotationInv).mul(scale).rotate(newRotation).add(newAnchor)

    /** The first [count] (x, y, z) triples of [nodes], moved, in a new array. */
    fun applyNodes(nodes: DoubleArray, count: Int): DoubleArray {
        require(count >= 0 && count * 3 <= nodes.size) { "$count nodes in an array of ${nodes.size}" }
        val out = DoubleArray(count * 3)
        val p = Vector3d()
        for (i in 0 until count) {
            val k = i * 3
            apply(p.set(nodes[k], nodes[k + 1], nodes[k + 2]))
            out[k] = p.x; out[k + 1] = p.y; out[k + 2] = p.z
        }
        return out
    }
}

internal const val NO_BODY = Long.MIN_VALUE

/** [ids] without the ids that [keep] refuses; [ids] itself when it keeps all. */
fun keptIds(ids: LongArray, keep: (Long) -> Boolean): LongArray {
    if (ids.all(keep)) return ids
    return ids.filter(keep).toLongArray()
}

/** Where one end of a chain or vine is at a jump: free, on a jumping body, or held by something that stays. */
enum class JumpSide { FREE, GOES, STAYS }

/** The link that a jump cuts to split a chain of [nodes] nodes in half: nodes 0..link stay with the start. */
fun jumpSplitLink(nodes: Int): Int {
    require(nodes >= 2) { "a chain of $nodes nodes has no link" }
    return (nodes - 1) / 2
}

/**
 * One ship jump into another dimension. [bodies] holds every body that VS moves: the root ship and each body
 * that a joint joins to it.
 */
class DimensionJump internal constructor(
    val source: ServerLevel,
    val destination: ServerLevel,
    internal val destinationDimension: String,
    val bodies: LongOpenHashSet,
    val move: JumpMove,
    shipIds: LongArray,
    standaloneIds: LongArray,
) {
    internal val arrivals = ArrayList<(ServerLevel) -> Boolean>()
    internal val settled = ArrayList<(ServerLevel) -> Unit>()

    // Server thread only. The ServerShip.modelY of each jumping ship before the move.
    internal val modelYBefore = Long2IntOpenHashMap()

    /** Set after the move. An [onArrival] work maps each shipyard position it saved in beforeJump with this. */
    var shifts: ShipyardShifts = ShipyardShifts.NONE
        internal set

    // Written on the server thread, read on the physics thread.
    @Volatile internal var shipIds: LongArray = shipIds
    @Volatile internal var standaloneIds: LongArray = standaloneIds

    @Volatile internal var ready = false

    // Written on the physics thread: a body that is not in the destination physics world yet.
    @Volatile internal var missing = NO_BODY

    // Server thread only.
    internal var notified = false
    internal var loggedMissing = NO_BODY

    /** A teleport inside one dimension; only [DimensionJumps.sameDimensionListeners] see it. */
    val sameDimension: Boolean get() = source === destination

    fun moves(shipId: Long?): Boolean = shipId != null && bodies.contains(shipId)

    /** Before the move only: true when a jumping ship holds [pos] of the source level. */
    fun movesPos(pos: BlockPos): Boolean = moves(source.getShipManagingPos(pos)?.id)

    /**
     * Runs [work] on the server thread once every moved body is in the destination physics world. [work] returns
     * false to run again on the next tick, and true when it is done or can never be done.
     */
    fun onArrival(work: (ServerLevel) -> Boolean) {
        arrivals.add(work)
    }

    /** Runs [work] once on the server thread after every [onArrival] work is done or dropped. */
    fun onSettled(work: (ServerLevel) -> Unit) {
        settled.add(work)
    }
}

/** Called before VS moves the bodies: the source level still holds them, their links and their blocks. */
fun interface DimensionJumpListener {
    fun beforeJump(jump: DimensionJump)
}

/**
 * Carries, splits or drops the links of ships that change dimension. VS carries a joint between two bodies that jump
 * together, but drops every other joint, frees every chain pin on those bodies, and keeps level data in the source level.
 */
@OptIn(VsBeta::class, GameTickOnly::class)
object DimensionJumps {
    private val LOG = LogUtils.getLogger()

    // JUMP-DEBUG: strip
    private const val DEBUG = true

    private val listeners: List<DimensionJumpListener> by lazy {
        // CrepusculightChains comes before GreatChainNative, so a lamp is in the destination before its chain remaps it.
        listOf(
            OrbOfLinkingBlockEntity.JumpLinks, CrepusculightChains, GreatChainNative, VineJumps, BindingRootsMerger,
            MundaneConcretions.JumpCarry,
        )
    }

    /** VS keeps joints and pins on a same-dimension teleport but does not move chain nodes, so only chains follow. */
    internal val sameDimensionListeners: List<DimensionJumpListener> by lazy { listOf(GreatChainNative) }

    // Server thread only. Set while jumpTogether runs: the bodies of all its VS jumps, and the one jump they share.
    private var batchBodies: LongOpenHashSet? = null
    private var batch: DimensionJump? = null

    // Server thread only. A jump stays staged from its Pre to its Post event; the same tick.
    private val staged = Long2ObjectOpenHashMap<DimensionJump>()
    private val waiting = ArrayList<DimensionJump>()

    // Written on the server thread, read on the physics thread; a new array on each change.
    @Volatile private var watched: Array<DimensionJump> = emptyArray()

    fun init() {
        vsApi.beforeShipTeleportEvent.on { event, _ -> stage(event) }
        vsApi.afterShipTeleportEvent.on { event, _ -> start(event) }
        vsApi.physTickEvent.on { event, _ -> markReady(event.world) }
        onServerPostTick(TickEvent.Server(::arrive))
    }

    fun clearSession() {
        staged.clear()
        batchBodies = null
        batch = null
        waiting.clear()
        watched = emptyArray()
    }

    /** The bodies that VS moves with ship [shipId], as ShipObjectServerWorld.teleportShip finds them. */
    fun jumpGroup(level: ServerLevel, shipId: Long): LongArray {
        val world = level.shipObjectWorld
        val out = LongArrayList()
        for (id in world.persistedJointStore.getConnectedShipIds(shipId)) {
            if (world.allBodies.getById(id) != null) out.add(id)
        }
        return out.toLongArray()
    }

    /**
     * True when something that does not jump holds a body of [group]: a joint to the world or a Quiescent Cradle spring.
     * Such a group may not jump.
     */
    fun worldHeld(level: ServerLevel, group: LongArray): Boolean {
        val world = level.shipObjectWorld
        val store = world.persistedJointStore
        val members = LongOpenHashSet(group)
        for (id in group) {
            for (jointId in store.getJointIdsForShip(id)) {
                val joint = store.getJoint(jointId) ?: continue
                if (joint.shipId0 == null || joint.shipId1 == null) return true
            }
            val hold = world.loadedShips.getById(id)?.getAttachment(QuiescentCradleHold::class.java) ?: continue
            val target = hold.target
            if (target != null && hold.isFresh() && !members.contains(target.carrierId)) return true
        }
        return false
    }

    /** True when VS2 can move the blocks of every ship of [group] into [destination]. */
    fun fits(destination: ServerLevel, group: LongArray): Boolean {
        val ships = destination.shipObjectWorld.allShips
        return group.all { id -> ships.getById(id)?.let(destination::hasHeightFor) ?: true }
    }

    /**
     * Runs [teleport], which calls VS teleportShip on one root of each joint group in [bodies], with one rigid move.
     * The listeners see all [bodies] as one jump, before the first body moves, so links among them are carried.
     * Check [fits] first: VS2 refuses each root alone, so a group that does not fit could split.
     */
    fun jumpTogether(bodies: LongArray, teleport: () -> Unit) {
        check(batchBodies == null) { "a jumpTogether is already running" }
        batchBodies = LongOpenHashSet(bodies)
        try {
            teleport()
        } finally {
            val jump = batch
            batchBodies = null
            batch = null
            if (jump != null) begin(jump)
        }
    }

    // STATIC-DEBUG: strip
    private fun dumpStatic(phase: String, jump: DimensionJump, at: ServerLevel) {
        if (!STATIC_DEBUG) return
        val world = at.shipObjectWorld
        val groupShips = HashSet<Long>()
        staticDebugNote("jump $phase source=${jump.source.dimension().location()} dest=${jump.destination.dimension().location()} group=${jump.bodies.size}")
        for (id in jump.bodies) {
            val ship = world.allShips.getById(id)
            val body = if (ship == null) world.allBodies.getById(id) else null
            if (ship != null) groupShips.add(id)
            val unit = if (ship != null) {
                "src=${jump.source.bodyUnits.unitOfShip(id)} dst=${jump.destination.bodyUnits.unitOfShip(id)}"
            } else {
                "src=${jump.source.bodyUnits.unitOf(id)} dst=${jump.destination.bodyUnits.unitOf(id)}"
            }
            val static = ship?.isStatic ?: body?.isStatic
            val claim = ship?.chunkClaimDimension ?: body?.dimension
            staticDebugNote("jump $phase ${if (ship != null) "ship" else "body"} id=$id static=$static claim=$claim unit[$unit]")
        }
        for (level in listOf(jump.source, jump.destination)) {
            val records = MundaneConcretions.inVsDim(level.dimensionId) ?: continue
            for (data in records.values) {
                if (!groupShips.contains(data.hostShipId)) continue
                val body = world.allBodies.getById(data.bodyId)
                staticDebugNote("jump $phase concretion body=${data.bodyId} host=${data.hostShipId} joint=${data.jointId} bodyStatic=${body?.isStatic} listedIn=${level.dimension().location()}")
            }
        }
    }

    private fun stage(event: ShipTeleportEvent.Pre) {
        val sameDimension = event.originDimension == event.destinationDimension
        val together = batchBodies
        if (together != null && batch != null) {
            for (id in event.ships) if (!together.contains(id)) LOG.warn("Body {} jumped outside its jump group", id)
            return
        }
        val server = ValkyrienSkiesMod.currentServer ?: return
        val source = server.getLevelFromDimensionId(event.originDimension) ?: return
        val destination = server.getLevelFromDimensionId(event.destinationDimension) ?: return
        if (sameDimension && source.greatChainNative.chains.isEmpty()) return
        val world = source.shipObjectWorld
        val root = world.allShips.getById(event.rootId) ?: return
        val after = event.data.createNewShipTransform(root.transform)
        val oldScale = root.transform.shipToWorldScaling.x()
        val scale = if (event.data.newScale != null) after.transform.scaling.x() / oldScale else 1.0
        val move = JumpMove(root.transform.positionInWorld, root.transform.shipToWorldRotation, after.position, after.rotation, scale)
        val bodies = LongOpenHashSet(event.ships)
        if (together != null) bodies.addAll(together)
        val ships = LongArrayList()
        val standalone = LongArrayList()
        for (id in bodies) {
            if (world.allShips.getById(id) != null) ships.add(id) else standalone.add(id)
        }
        // VS2 refuses such a move right after this event, so the listeners must not cut anything.
        if (!sameDimension && !fits(destination, bodies.toLongArray())) {
            LOG.info("Ship {} does not fit in the height of {}; VS2 refuses the move", event.rootId, event.destinationDimension)
            return
        }
        val jump = DimensionJump(
            source, destination, event.destinationDimension, bodies, move, ships.toLongArray(), standalone.toLongArray(),
        )
        if (!sameDimension) for (id in jump.shipIds) world.allShips.getById(id)?.let { jump.modelYBefore.put(id, it.modelY) }
        for (listener in if (sameDimension) sameDimensionListeners else listeners) {
            try {
                listener.beforeJump(jump)
            } catch (e: Exception) {
                LOG.error("{} failed before the jump of ship {}", listener, event.rootId, e)
            }
        }
        dumpStatic("Pre", jump, jump.source) // STATIC-DEBUG: strip
        if (together != null) batch = jump else staged.put(event.rootId, jump)
    }

    private fun start(event: ShipTeleportEvent.Post) {
        val jump = staged.remove(event.rootId) ?: return
        begin(jump)
    }

    private fun begin(jump: DimensionJump) {
        if (!jump.sameDimension) {
            // A body that VS2 did not move is still in the source level.
            if (!stillWaits(jump)) return drop(jump)
            for (id in jump.shipIds + jump.standaloneIds) {
                jump.source.onBodyJointsChanged(id)
                // Else the source unit reads the new pose as its own unloaded chunks, stores the body and deletes it.
                jump.source.onBodyLeftDimension(id)
            }
            followShifts(jump)
        }
        waiting.add(jump)
        watched = waiting.toTypedArray()
    }

    /** Finds the y shift that VS2 gave each ship, and tells the block entities and entities that keep shipyard positions. */
    private fun followShifts(jump: DimensionJump) {
        val ships = jump.source.shipObjectWorld.allShips
        val moves = jump.shipIds.toList().mapNotNull { id ->
            val ship = ships.getById(id) ?: return@mapNotNull null
            val dy = ship.shipyardShiftSince(jump.modelYBefore.get(id))
            if (dy == 0) return@mapNotNull null
            LOG.info("VS2 shifted the blocks of ship {} by {} in y for {}", id, dy, jump.destinationDimension)
            val claim = ship.chunkClaim
            ShipBlockMove.shift(id, dy) { x, _, z -> claim.contains(x shr 4, z shr 4) }
        }
        if (moves.isEmpty()) return
        jump.shifts = ShipyardShifts(moves)
        ShipMoves.deliverShifts(jump.source, jump.destination, jump.shipIds, moves)
    }

    @OptIn(PhysTickOnly::class)
    private fun markReady(level: PhysLevel) {
        for (jump in watched) {
            if (jump.ready || jump.destinationDimension != level.dimension) continue
            val ship = jump.shipIds.firstOrNull { level.getShipById(it) == null }
            val body = ship ?: jump.standaloneIds.firstOrNull { level.getBodyById(it) == null }
            jump.missing = body ?: NO_BODY
            jump.ready = body == null
        }
    }

    private fun arrive(server: MinecraftServer) {
        if (!staged.isEmpty()) dropUnfinished()
        if (waiting.isEmpty()) return
        var changed = false
        val iter = waiting.iterator()
        while (iter.hasNext()) {
            val jump = iter.next()
            if (!jump.ready) {
                if (server.getLevel(jump.destination.dimension()) !== jump.destination) {
                    LOG.warn("The destination of a dimension jump unloaded; {} link rebuilds are dropped", jump.arrivals.size)
                    drop(jump)
                    iter.remove()
                    changed = true
                } else if (!stillWaits(jump)) {
                    drop(jump)
                    iter.remove()
                    changed = true
                }
                continue
            }
            if (!jump.notified) {
                jump.notified = true
                // VS dropped the joints to bodies that stay, so each body unit checks its hold again.
                if (!jump.sameDimension) for (id in jump.bodies) jump.destination.onBodyJointsChanged(id)
            }
            jump.arrivals.removeIf { work -> runArrival(jump, work) }
            if (jump.arrivals.isEmpty()) {
                settle(jump)
                iter.remove()
                changed = true
            }
        }
        if (changed) watched = waiting.toTypedArray()
    }

    /**
     * Drops the bodies that can never reach the destination physics world: deleted, or moved on to another dimension.
     * False when no body is left to wait for.
     */
    private fun stillWaits(jump: DimensionJump): Boolean {
        val world = jump.source.shipObjectWorld
        val dest = jump.destinationDimension
        val ships = keptIds(jump.shipIds) { world.allShips.getById(it)?.chunkClaimDimension == dest }
        val bodies = keptIds(jump.standaloneIds) { world.allBodies.getById(it)?.dimension == dest }
        if (ships !== jump.shipIds || bodies !== jump.standaloneIds) {
            val lost = (jump.shipIds.filterNot { it in ships } + jump.standaloneIds.filterNot { it in bodies })
            LOG.warn("Bodies {} of a dimension jump are deleted or not in {}; the jump no longer waits for them", lost, dest)
            jump.shipIds = ships
            jump.standaloneIds = bodies
        }
        if (ships.isEmpty() && bodies.isEmpty()) {
            LOG.warn("No body of a dimension jump is left; {} link rebuilds are dropped", jump.arrivals.size)
            return false
        }
        val missing = jump.missing
        if (DEBUG && missing != NO_BODY && missing != jump.loggedMissing) {
            jump.loggedMissing = missing
            LOG.info("[jump] waiting for body {} in the {} physics world", missing, dest)
        }
        return true
    }

    /**
     * VS emits Pre and Post inside one teleportShip call, so a jump still staged at the end of the tick lost its Post
     * to a throw. Its bodies may not have moved, so its rebuilds are dropped, not run.
     */
    private fun dropUnfinished() {
        val it = staged.values.iterator()
        while (it.hasNext()) {
            val jump = it.next()
            LOG.warn("A ship teleport stopped between its events; {} link rebuilds are dropped", jump.arrivals.size)
            drop(jump)
            it.remove()
        }
    }

    private fun drop(jump: DimensionJump) {
        jump.arrivals.clear()
        settle(jump)
    }

    private fun settle(jump: DimensionJump) {
        dumpStatic("Settled", jump, jump.destination) // STATIC-DEBUG: strip
        for (work in jump.settled) {
            try {
                work(jump.destination)
            } catch (e: Exception) {
                LOG.error("A settle step after a dimension jump failed", e)
            }
        }
        jump.settled.clear()
    }

    private fun runArrival(jump: DimensionJump, work: (ServerLevel) -> Boolean): Boolean = try {
        work(jump.destination)
    } catch (e: Exception) {
        LOG.error("A link rebuild after a dimension jump failed", e)
        true
    }
}
