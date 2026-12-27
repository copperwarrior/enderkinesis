package org.shipwrights.enderkinesis.body

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.LifecycleEvent
import it.unimi.dsi.fastutil.longs.Long2BooleanOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.TicketType
import net.minecraft.util.Mth
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.GameRules
import org.joml.Quaterniond
import kotlin.math.abs
import org.joml.Vector3d
import org.shipwrights.enderkinesis.util.ShipDeleteListener
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.ServerVsBody
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.internal.joints.IPersistedJointStore
import org.valkyrienskies.core.internal.joints.VSJoint
import org.valkyrienskies.mod.common.ValkyrienSkiesMod
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.util.GameToPhysicsAdapter
import org.valkyrienskies.mod.common.shipObjectWorld
import org.shipwrights.enderkinesis.item.WyllandTomeManager
import org.shipwrights.enderkinesis.physics.QuiescentCradleHold
import org.shipwrights.enderkinesis.teleport.putChainAndVineLinks
import org.shipwrights.enderkinesis.util.deleteStandaloneBody
import org.shipwrights.enderkinesis.util.staticDebug // STATIC-DEBUG: strip
import org.shipwrights.enderkinesis.util.standaloneBodiesLoaded

private val LOG = LogUtils.getLogger()

/** WAKING: restored members stay static until physics has them and their codecs are ready. */
enum class UnitState { ACTIVE, WAKING, STORED }

/** A live unit stays near this many chunks past the simulation distance, so a player at the edge does not flap it. */
const val UNIT_NEAR_MARGIN = 2

/** Chessboard distance in chunks between packed chunk positions [a] and [b]. */
fun chunkDistance(a: Long, b: Long): Int =
    maxOf(abs(ChunkPos.getX(a) - ChunkPos.getX(b)), abs(ChunkPos.getZ(a) - ChunkPos.getZ(b)))

/** Chunks from the nearest of [players] (packed chunk positions) to [chunk]; [Int.MAX_VALUE] with no player. */
fun nearestPlayerDistance(chunk: Long, players: LongArrayList): Int {
    var best = Int.MAX_VALUE
    for (i in 0 until players.size) best = minOf(best, chunkDistance(chunk, players.getLong(i)))
    return best
}

/**
 * True when a unit whose nearest player is [playerDistance] chunks away must simulate. Only players decide this,
 * never our own tickets, so a unit cannot keep itself loaded.
 */
fun unitNear(playerDistance: Int, simulationDistance: Int, live: Boolean): Boolean =
    playerDistance <= simulationDistance + if (live) UNIT_NEAR_MARGIN else 0

/**
 * The state of a unit with [members] member chunks; null when it has no known chunk yet. A store deletes the
 * members' bodies, so [storeBlocked] (a link to a body near a player) keeps a far unit live. A waking member
 * [joinedOutside] its unit would fight that joint while static, so the unit goes ACTIVE at once. A live unit whose
 * key still has a stored record ([recordStored]) stays pinned: its ships would fall without the stored concretions.
 */
@Suppress("LongParameterList") // One input for each rule of the decision.
fun unitState(
    members: Int, near: Boolean, storeBlocked: Boolean, waking: Boolean, joinedOutside: Boolean, recordStored: Boolean = false,
): UnitState? = when {
    members <= 0 -> null
    !near && !storeBlocked -> UnitState.STORED
    recordStored -> UnitState.WAKING
    waking && !joinedOutside -> UnitState.WAKING
    else -> UnitState.ACTIVE
}

/** The static flag a member gets when it leaves its unit; null keeps the body's flag. */
fun staticOnLeave(fixedStatic: Boolean?, held: Boolean, ownStatic: Boolean): Boolean? =
    fixedStatic ?: ownStatic.takeIf { held }

/**
 * True when joint end [other] can move against a static waking member. The world (null), a body of this unit, and a
 * static body in no unit (a world staple) cannot; a body in another unit can. [otherStatic] is null when not loaded.
 */
fun jointBlocksHold(other: Long?, inThisUnit: Boolean, inAnyUnit: Boolean, otherStatic: Boolean?): Boolean =
    other != null && !inThisUnit && otherStatic != null && (inAnyUnit || !otherStatic)

/** True when a store must wait: it would delete a member that a moving body near a player pulls on. */
fun jointBlocksStore(other: Long?, inThisUnit: Boolean, inAnyUnit: Boolean, otherStatic: Boolean?, otherNear: Boolean): Boolean =
    otherNear && jointBlocksHold(other, inThisUnit, inAnyUnit, otherStatic)

val ServerLevel.bodyUnits: BodyUnits get() = server.storedBodies.unitsOf(this)

/** Call one time from mod init. */
fun registerBodyUnits() {
    onServerLevelPostTick { level -> level.bodyUnits.tick() }
    LifecycleEvent.SERVER_STARTED.register { server ->
        for (level in server.allLevels) level.bodyUnits.wakeLoadedStored()
    }
    LifecycleEvent.SERVER_STOPPING.register { server ->
        // Before the save: VS2 then saves our members static, so none falls before its unit is ready again.
        for (level in server.allLevels) level.bodyUnits.pinForStop()
        server.storedBodies.close()
    }
}

/** Call after createBody for a body that is not joined to a unit; join() marks unit members itself. */
fun ServerLevel.markBodyCreated(bodyId: Long) = server.storedBodies.markCreated(dimensionId, bodyId)

/** Call when a joint on body or ship [id] is made or removed, so its unit checks its state on the next tick. */
fun ServerLevel.onBodyJointsChanged(id: Long) = bodyUnits.jointsChanged(id)

/** Call when a native Great Chain or Woggak Vine is made, cut or carried; such a link gates a store as a joint does. */
fun ServerLevel.onBodyLinksChanged() = bodyUnits.linksChanged()

/** Body or ship [id] moved to another dimension; it leaves its unit here with its own static flag. */
fun ServerLevel.onBodyLeftDimension(id: Long) = bodyUnits.depart(id)

fun ServerLevel.isBodyLanded(bodyId: Long): Boolean = server.storedBodies.isLanded(dimensionId, bodyId)

/**
 * Deletes [bodyId] at once if it has landed, else when it lands. A delete before VS has the body in physics and
 * has sent it to clients breaks joints queued to it and crashes the client on the remove.
 */
fun ServerLevel.deleteBodyWhenLanded(bodyId: Long) = bodyUnits.deleteWhenLanded(bodyId)

internal object BodyUnitShipDeletes : ShipDeleteListener {
    override fun onShipDeleted(server: MinecraftServer, ship: ServerShip) {
        val stored = server.storedBodies
        if (stored.closed) return
        for (level in server.allLevels) stored.unitsOf(level).shipDeleted(ship.id)
    }
}

/** Platform entry: a full world chunk loaded. */
fun ServerLevel.onBodyChunkLoaded(pos: ChunkPos) {
    if (!server.isSameThread) {
        server.execute { onBodyChunkLoaded(pos) }
        return
    }
    val stored = server.storedBodies
    if (!stored.closed) stored.unitsOf(this).chunkLoaded(pos.toLong())
}

/** Platform entry: a world chunk unloaded. */
fun ServerLevel.onBodyChunkUnloaded(pos: ChunkPos) {
    if (!server.isSameThread) {
        server.execute { onBodyChunkUnloaded(pos) }
        return
    }
    val stored = server.storedBodies
    if (!stored.closed) stored.unitsOf(this).chunkUnloaded(pos.toLong())
}

/**
 * The body units of one level. A unit is a group of bodies that loads as one: near a player, region tickets load all
 * its WORLD member chunks so it simulates whole; far from every player, it is stored. Units keep a stable key, because
 * body ids change on each restore.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
class BodyUnits internal constructor(private val level: ServerLevel, private val stored: StoredBodies) {

    /**
     * A fixed own flag wins over the body's flag: VS saves a pinned body as static, so a rejoin cannot read it.
     * With a fixed flag, BodyUnits is the only writer, and each ACTIVE check sets it.
     */
    private class Member(val bodyId: Long, val codec: BodyCodec, val hostShipId: Long, val fixedStatic: Boolean?) {
        var held = false
        var ownStatic = fixedStatic ?: false
        var chunk = NO_CHUNK
    }

    private class ShipMember(val shipId: Long, val fixedStatic: Boolean?) {
        var held = false
        var ownStatic = fixedStatic ?: false
    }

    private class LiveUnit(val key: String) {
        val members = ArrayList<Member>(1)
        val ships = ArrayList<ShipMember>(0)
        val anchors = LongOpenHashSet(0)
        val tickets = LongOpenHashSet(0)
        // WAKING until the first evaluation, so gameplay code that reads stateOf() does not free a member too early.
        var state = UnitState.WAKING
        var wake: Wake? = null
        var index = -1
    }

    private val dimension: String = level.dimension().location().toString()
    private val vsDimension: String = level.dimensionId

    private val units = HashMap<String, LiveUnit>()
    private val order = ArrayList<LiveUnit>()
    private val unitByBody = Long2ObjectOpenHashMap<LiveUnit>()
    private val unitByShip = Long2ObjectOpenHashMap<LiveUnit>()
    private val liveIndex = ChunkUnitIndex()

    private val dirty = ObjectLinkedOpenHashSet<String>()
    private val wakeQueue = ObjectLinkedOpenHashSet<String>()
    // Stored units with a loaded chunk; each check wakes the ones a player came near.
    private val watched = ObjectLinkedOpenHashSet<String>()
    // Units that want a ticket on each chunk; one ticket of ours per chunk.
    private val ticketUsers = Long2IntOpenHashMap()
    private val waking = ArrayList<LiveUnit>()
    private var cursor = 0
    private var bodiesLoaded = false
    private var started = false
    private val pendingDeletes = LongArrayList()

    /** Ship to the ships it has a chain or vine to; rebuilt on the tick after [linksChanged]. */
    private val links = Long2ObjectOpenHashMap<LongArrayList>()
    private var linksStale = true

    private val chunkScratch = LongOpenHashSet()
    private val playerChunkScratch = LongArrayList()
    private var playerChunksTick = Long.MIN_VALUE
    private val foreignScratch = LongArrayList()
    private val posScratch = BlockPos.MutableBlockPos()
    private val keyScratch = ArrayList<String>()
    private val warned = HashSet<String>()
    private val logGates = HashMap<String, LogGate>()

    private class LogGate {
        var state: UnitState? = null
        var debugState: UnitState? = null // UNITS-DEBUG: strip
        var windowStart = 0L
        var lines = 0
    }

    /**
     * Adds body [bodyId] to unit [unitKey], or moves it there. [hostShipId] is the ship that carries it, or 0.
     * [ownStatic] null reads the body's flag at each hold.
     */
    fun join(unitKey: String, bodyId: Long, codec: BodyCodec, hostShipId: Long = 0L, ownStatic: Boolean? = null) {
        if (bodyId == 0L) return
        val body = level.shipObjectWorld.allBodies.getById(bodyId)
        if (body != null && body.dimension != vsDimension) return warnOnce(unitKey, "body $bodyId is in ${body.dimension}, not joined")
        val current = unitByBody.get(bodyId)
        if (current != null) {
            if (current.key == unitKey) return
            leave(bodyId)
        }
        wakeBeforeJoin(unitKey)
        val unit = unitOrNew(unitKey)
        stored.markCreated(vsDimension, bodyId)
        val member = Member(bodyId, codec, hostShipId, ownStatic)
        unit.members.add(member)
        unitByBody.put(bodyId, unit)
        (stored.takeShutdownHeldBody(dimension, bodyId) ?: body?.isStatic?.takeIf { !started })?.let { own ->
            member.held = true
            member.ownStatic = ownStatic ?: own
            // A save that no stop pinned (autosave, crash) restores the body dynamic; the post-load join pins it.
            if (body != null && !body.isStatic) {
                staticDebug("BodyUnits.join load hold unit=$unitKey", bodyId, true, level, body.dimension) // STATIC-DEBUG: strip
                body.isStatic = true
            }
            stored.setDirty()
            unit.state = UnitState.WAKING
            addToWake(unit, bodyId)
        }
        dirty.add(unitKey)
    }

    fun leave(bodyId: Long) {
        val unit = unitByBody.remove(bodyId) ?: return
        unit.members.removeIf { it.bodyId == bodyId }
        dropIfEmpty(unit)
    }

    /** Adds ship [shipId] to unit [unitKey]. VS keeps the ship, so it gets the static hold but no record. */
    fun joinShip(unitKey: String, shipId: Long, ownStatic: Boolean? = null) {
        val ship = level.shipObjectWorld.allShips.getById(shipId)
        if (ship != null && ship.chunkClaimDimension != vsDimension) {
            return warnOnce(unitKey, "ship $shipId is in ${ship.chunkClaimDimension}, not joined")
        }
        val current = unitByShip.get(shipId)
        if (current != null) {
            if (current.key == unitKey) return
            leaveShip(shipId)
        }
        wakeBeforeJoin(unitKey)
        val unit = unitOrNew(unitKey)
        val member = ShipMember(shipId, ownStatic)
        unit.ships.add(member)
        unitByShip.put(shipId, unit)
        (stored.takeShutdownHeldShip(dimension, shipId) ?: ship?.isStatic?.takeIf { !started })?.let { own ->
            member.held = true
            member.ownStatic = ownStatic ?: own
            if (ship != null && !ship.isStatic) {
                staticDebug("BodyUnits.joinShip load hold unit=$unitKey", shipId, true, level, ship.chunkClaimDimension) // STATIC-DEBUG: strip
                ship.isStatic = true
            }
            stored.setDirty()
            unit.state = UnitState.WAKING
        }
        dirty.add(unitKey)
    }

    fun depart(id: Long) {
        unitByBody.get(id)?.let { unit ->
            val member = unit.members.first { it.bodyId == id }
            val own = staticOnLeave(member.fixedStatic, member.held, member.ownStatic)
            val body = level.shipObjectWorld.allBodies.getById(id)
            if (own != null && body != null && body.isStatic != own) {
                staticDebug("BodyUnits.depart body", id, own, level, body.dimension) // STATIC-DEBUG: strip
                body.isStatic = own
            }
            dirty.add(unit.key)
            leave(id)
        }
        unitByShip.get(id)?.let { unit ->
            val member = unit.ships.first { it.shipId == id }
            val own = staticOnLeave(member.fixedStatic, member.held, member.ownStatic)
            val ship = level.shipObjectWorld.allShips.getById(id)
            if (own != null && ship != null && ship.isStatic != own) {
                staticDebug("BodyUnits.depart ship", id, own, level, ship.chunkClaimDimension) // STATIC-DEBUG: strip
                ship.isStatic = own
            }
            dirty.add(unit.key)
            leaveShip(id)
        }
    }

    /**
     * Every member that is now in another dimension departs, so this unit never pins or stores it. True when the
     * unit is gone after that.
     */
    private fun departForeign(unit: LiveUnit): Boolean {
        val world = level.shipObjectWorld
        val foreign = foreignScratch
        foreign.clear()
        for (member in unit.members) {
            val dim = world.allBodies.getById(member.bodyId)?.dimension
            if (dim != null && dim != vsDimension) foreign.add(member.bodyId)
        }
        for (member in unit.ships) {
            val dim = world.allShips.getById(member.shipId)?.chunkClaimDimension
            if (dim != null && dim != vsDimension) foreign.add(member.shipId)
        }
        if (foreign.isEmpty) return false
        logGated(unit.key, "{} members are in another dimension; they leave the unit", foreign.size)
        for (i in 0 until foreign.size) depart(foreign.getLong(i))
        return units[unit.key] !== unit
    }

    /** With no ship box, a unit of ships only has no chunks, so no check would ever release its tickets. */
    internal fun shipDeleted(shipId: Long) {
        val unit = unitByShip.get(shipId) ?: return
        dirty.add(unit.key)
        leaveShip(shipId)
    }

    fun leaveShip(shipId: Long) {
        val unit = unitByShip.remove(shipId) ?: return
        unit.ships.removeIf { it.shipId == shipId }
        dropIfEmpty(unit)
    }

    /** A fixed WORLD position whose chunk is a member chunk of [unitKey], such as a chain staple. */
    fun anchor(unitKey: String, worldPos: BlockPos) {
        wakeBeforeJoin(unitKey)
        if (unitOrNew(unitKey).anchors.add(worldPos.asLong())) dirty.add(unitKey)
    }

    fun unanchor(unitKey: String, worldPos: BlockPos) {
        val unit = units[unitKey] ?: return
        if (unit.anchors.remove(worldPos.asLong())) {
            dirty.add(unitKey)
            dropIfEmpty(unit)
        }
    }

    fun stateOf(unitKey: String): UnitState? =
        units[unitKey]?.state ?: if (stored.get(dimension, unitKey) != null) UnitState.STORED else null

    fun unitOf(bodyId: Long): String? = unitByBody.get(bodyId)?.key

    fun unitOfShip(shipId: Long): String? = unitByShip.get(shipId)?.key

    fun linksChanged() {
        linksStale = true
    }

    /** The units at both ends of each old and new link check their state again. */
    private fun refreshLinks() {
        if (!linksStale) return
        linksStale = false
        markLinkedDirty()
        links.clear()
        putChainAndVineLinks(level, links)
        markLinkedDirty()
    }

    private fun markLinkedDirty() {
        val it = links.keys.iterator()
        while (it.hasNext()) {
            val id = it.nextLong()
            (unitByShip.get(id) ?: unitByBody.get(id))?.let { unit -> dirty.add(unit.key) }
        }
    }

    fun jointsChanged(id: Long) {
        val unit = unitByBody.get(id) ?: unitByShip.get(id) ?: return
        dirty.add(unit.key)
    }

    internal fun chunkLoaded(chunk: Long) {
        for (key in stored.unitsAt(dimension, chunk)) wakeQueue.add(key)
        dirty.addAll(liveIndex.unitsAt(chunk))
    }

    internal fun chunkUnloaded(chunk: Long) {
        dirty.addAll(liveIndex.unitsAt(chunk))
    }

    internal fun wakeLoadedStored() {
        val trimmed = ArrayList<StoredUnit>()
        stored.forEachStored(dimension) { unit ->
            withoutForeignShips(unit)?.let(trimmed::add)
            if (unit.chunks.any { level.hasChunk(ChunkPos.getX(it), ChunkPos.getZ(it)) }) wakeQueue.add(unit.key)
        }
        for (unit in trimmed) stored.put(dimension, unit)
    }

    /**
     * A stored ship that is now in another dimension gets its own static flag back and leaves the record, as a
     * live member does. Null when no ship of [unit] left.
     */
    private fun withoutForeignShips(unit: StoredUnit): StoredUnit? {
        val ships = level.shipObjectWorld.allShips
        val keep = BooleanArray(unit.ships.size) { i ->
            val ship = ships.getById(unit.ships[i])
            if (ship == null || ship.chunkClaimDimension == vsDimension) return@BooleanArray true
            val own = unit.shipStatic.getOrElse(i) { false }
            if (ship.isStatic != own) {
                staticDebug("BodyUnits.withoutForeignShips ship", ship.id, own, level, ship.chunkClaimDimension) // STATIC-DEBUG: strip
                ship.isStatic = own
            }
            false
        }
        if (keep.all { it }) return null
        logGated(unit.key, "{} stored ships are in another dimension; they leave the record", keep.count { !it })
        val kept = unit.ships.indices.filter { keep[it] }
        return StoredUnit(
            unit.key, unit.chunks, unit.records, LongArray(kept.size) { unit.ships[kept[it]] },
            BooleanArray(kept.size) { unit.shipStatic.getOrElse(kept[it]) { false } },
        )
    }

    internal fun tick() {
        if (stored.closed) return
        stored.stepLanded(vsDimension, level.gameTime)
        stepPendingDeletes()
        // Before VS2 loads the saved bodies, the indexers have not joined them, so a unit looks emptier than it is.
        // The post-load sweeps join their members on the tick the bodies load; start one tick after that.
        if (!started) {
            if (bodiesLoaded) {
                started = true
                stored.clearShutdownHeld(dimension)
            } else {
                bodiesLoaded = level.standaloneBodiesLoaded()
            }
            return
        }
        drain(wakeQueue, ::wakeIfNear)
        if (level.gameTime % CHECK_TICKS == 0L) drain(watched, ::wakeIfNear)
        refreshLinks()
        drain(dirty) { key -> units[key]?.let(::evaluate) }
        stepWaking()
        sweep()
    }

    private inline fun drain(set: ObjectLinkedOpenHashSet<String>, action: (String) -> Unit) {
        if (set.isEmpty()) return
        keyScratch.clear()
        keyScratch.addAll(set)
        set.clear()
        for (i in keyScratch.indices) action(keyScratch[i])
        keyScratch.clear()
    }

    /** One second covers every live unit, in equal parts each tick. */
    private fun sweep() {
        val size = order.size
        if (size == 0) return
        val budget = (size + CHECK_TICKS.toInt() - 1) / CHECK_TICKS.toInt()
        for (step in 0 until budget) {
            if (order.isEmpty()) return
            if (cursor >= order.size) cursor = 0
            val unit = order[cursor++]
            evaluate(unit)
        }
    }

    private fun stepWaking() {
        var i = waking.size - 1
        while (i >= 0) {
            val unit = waking[i--]
            if (units[unit.key] !== unit) continue
            evaluate(unit)
        }
    }

    private fun evaluate(unit: LiveUnit) {
        if (departForeign(unit)) return
        collectChunks(unit)
        val chunks = chunkScratch
        if (chunks.isEmpty()) return
        // A ship can join while its unit's record stays stored (far at the join); the record's chunks get tickets too.
        stored.get(dimension, unit.key)?.let { record -> for (chunk in record.chunks) chunks.add(chunk) }
        liveIndex.put(unit.key, chunks.toLongArray().also { it.sort() })
        val near = unitNear(playerDistance(chunks), simulationDistance(), live = true)
        if (unit.wake != null && near) wakeDone(unit)
        val waking = unit.wake != null
        val joined = waking && joinedOutside(unit, forStore = false)
        val storeBlocked = !near && joinedOutside(unit, forStore = true)
        if (storeBlocked) logGated(unit.key, "not stored: a member is joined to a body near a player")
        if ((near || storeBlocked) && wakeRecordOfLive(unit)) return
        val next = unitState(chunks.size, near, storeBlocked, waking, joined, stored.get(dimension, unit.key) != null) ?: return
        debugUnitState(unit.key, next, chunks.size, near, storeBlocked) // UNITS-DEBUG: strip
        when (next) {
            UnitState.STORED -> {
                // Far from every player, nothing of ours keeps the chunks: a store that waits cannot load itself.
                clearTickets(unit)
                store(unit)
            }
            UnitState.WAKING -> {
                setTickets(unit, chunks)
                pin(unit)
            }
            UnitState.ACTIVE -> {
                setTickets(unit, chunks)
                release(unit)
            }
        }
    }

    /** Chunks from the nearest player that generates chunks to the nearest of [chunks]; [Int.MAX_VALUE] with none. */
    private fun playerDistance(chunks: LongOpenHashSet): Int {
        val players = playerChunks()
        var best = Int.MAX_VALUE
        val it = chunks.iterator()
        while (it.hasNext() && best > 0) best = minOf(best, nearestPlayerDistance(it.nextLong(), players))
        return best
    }

    private fun playerDistance(chunks: LongArray): Int {
        val players = playerChunks()
        var best = Int.MAX_VALUE
        for (chunk in chunks) {
            if (best == 0) break
            best = minOf(best, nearestPlayerDistance(chunk, players))
        }
        return best
    }

    /** The chunks of the players that vanilla gives chunk tickets, read one time per tick. */
    private fun playerChunks(): LongArrayList {
        val now = level.gameTime
        if (playerChunksTick == now) return playerChunkScratch
        playerChunksTick = now
        playerChunkScratch.clear()
        val players = level.players()
        val spectatorsLoad = level.gameRules.getBoolean(GameRules.RULE_SPECTATORSGENERATECHUNKS)
        for (i in players.indices) {
            val player = players[i]
            // As vanilla's ChunkMap.skipPlayer: such a spectator gets no chunk tickets.
            if (player.isSpectator && !spectatorsLoad) continue
            playerChunkScratch.add(player.chunkPosition().toLong())
        }
        return playerChunkScratch
    }

    private fun simulationDistance(): Int = level.server.playerList.simulationDistance

    private fun nearPlayers(x: Double, z: Double): Boolean =
        unitNear(nearestPlayerDistance(chunkOf(x, z), playerChunks()), simulationDistance(), live = false)

    /** Region tickets on [chunks] and on no other chunk; a change of the set is the only ticket work. */
    private fun setTickets(unit: LiveUnit, chunks: LongOpenHashSet) {
        val old = unit.tickets.iterator()
        while (old.hasNext()) {
            val chunk = old.nextLong()
            if (chunks.contains(chunk)) continue
            old.remove()
            dropTicket(chunk)
        }
        val wanted = chunks.iterator()
        while (wanted.hasNext()) {
            val chunk = wanted.nextLong()
            if (unit.tickets.add(chunk)) takeTicket(chunk)
        }
    }

    private fun clearTickets(unit: LiveUnit) {
        val it = unit.tickets.iterator()
        while (it.hasNext()) dropTicket(it.nextLong())
        unit.tickets.clear()
    }

    /** Units can share a chunk, and vanilla keeps one ticket for equal ones, so ours count their users. */
    private fun takeTicket(chunk: Long) {
        if (ticketUsers.addTo(chunk, 1) != 0) return
        val pos = ChunkPos(chunk)
        level.chunkSource.addRegionTicket(UNIT_TICKET, pos, TICKET_DISTANCE, pos)
    }

    private fun dropTicket(chunk: Long) {
        if (ticketUsers.addTo(chunk, -1) > 1) return
        ticketUsers.remove(chunk)
        val pos = ChunkPos(chunk)
        level.chunkSource.removeRegionTicket(UNIT_TICKET, pos, TICKET_DISTANCE, pos)
    }

    /**
     * True when a member has a joint, chain or vine that blocks a waking pin, or with [forStore] a store. Live joints
     * are in the GTPA; serialized ones also in the persisted store, which can hold them before physics does.
     */
    private fun joinedOutside(unit: LiveUnit, forStore: Boolean): Boolean {
        val gtpa = ValkyrienSkiesMod.getOrCreateGTPA(vsDimension)
        val store = level.shipObjectWorld.persistedJointStore
        for (member in unit.members) if (joinedOutside(unit, member.bodyId, gtpa, store, forStore)) return true
        for (member in unit.ships) {
            if (heldFromOutside(member.shipId) || joinedOutside(unit, member.shipId, gtpa, store, forStore)) return true
        }
        return false
    }

    /** A cradle spring or a tome grip moves the ship with no joint, so a pin or a store would fight it. */
    private fun heldFromOutside(shipId: Long): Boolean {
        if (WyllandTomeManager.gripsShip(shipId)) return true
        val ship = level.shipObjectWorld.loadedShips.getById(shipId) ?: return false
        return ship.getAttachment(QuiescentCradleHold::class.java)?.isFresh() == true
    }

    @Suppress("LongParameterList") // One joint scan shared by the pin and the store checks.
    private fun joinedOutside(
        unit: LiveUnit, id: Long, gtpa: GameToPhysicsAdapter, store: IPersistedJointStore, forStore: Boolean,
    ): Boolean {
        for (jointId in gtpa.getJointsFromShip(id)) if (jointBlocks(unit, id, gtpa.getJointById(jointId), forStore)) return true
        links.get(id)?.let { ends -> for (i in 0 until ends.size) if (endBlocks(unit, ends.getLong(i), forStore)) return true }
        if (!store.hasJointsForShip(id)) return false
        for (jointId in store.getJointIdsForShip(id)) if (jointBlocks(unit, id, store.getJoint(jointId), forStore)) return true
        return false
    }

    private fun jointBlocks(unit: LiveUnit, self: Long, joint: VSJoint?, forStore: Boolean): Boolean {
        joint ?: return false
        val other = (if (joint.shipId0 == self) joint.shipId1 else joint.shipId0) ?: return false
        return endBlocks(unit, other, forStore)
    }

    private fun endBlocks(unit: LiveUnit, other: Long, forStore: Boolean): Boolean {
        val bodyUnit = unitByBody.get(other)
        val shipUnit = unitByShip.get(other)
        val inThisUnit = bodyUnit === unit || shipUnit === unit
        val inAnyUnit = bodyUnit != null || shipUnit != null
        val world = level.shipObjectWorld
        val ship = world.allShips.getById(other)
        val body = if (ship == null) world.allBodies.getById(other) else null
        val otherStatic = ship?.isStatic ?: body?.isStatic
        if (!forStore) return jointBlocksHold(other, inThisUnit, inAnyUnit, otherStatic)
        if (!jointBlocksHold(other, inThisUnit, inAnyUnit, otherStatic)) return false
        val pos = ship?.transform?.positionInWorld ?: body?.kinematics?.position ?: return false
        return jointBlocksStore(other, inThisUnit, inAnyUnit, otherStatic, nearPlayers(pos.x(), pos.z()))
    }

    private fun collectChunks(unit: LiveUnit) {
        val out = chunkScratch
        out.clear()
        val bodies = level.shipObjectWorld.allBodies
        for (member in unit.members) {
            val pos = bodies.getById(member.bodyId)?.kinematics?.position
            if (pos != null) member.chunk = chunkOf(pos.x(), pos.z())
            if (member.chunk != NO_CHUNK) out.add(member.chunk)
        }
        val ships = level.shipObjectWorld.allShips
        for (member in unit.ships) {
            val box = ships.getById(member.shipId)?.worldAABB ?: continue
            val minX = SectionPos.blockToSectionCoord(Mth.floor(box.minX()))
            val minZ = SectionPos.blockToSectionCoord(Mth.floor(box.minZ()))
            val maxX = minOf(SectionPos.blockToSectionCoord(Mth.floor(box.maxX())), minX + MAX_SHIP_CHUNK_SPAN)
            val maxZ = minOf(SectionPos.blockToSectionCoord(Mth.floor(box.maxZ())), minZ + MAX_SHIP_CHUNK_SPAN)
            for (x in minX..maxX) for (z in minZ..maxZ) out.add(ChunkPos.asLong(x, z))
        }
        val anchors = unit.anchors.iterator()
        while (anchors.hasNext()) {
            val pos = anchors.nextLong()
            out.add(ChunkPos.asLong(SectionPos.blockToSectionCoord(BlockPos.getX(pos)), SectionPos.blockToSectionCoord(BlockPos.getZ(pos))))
        }
    }

    /**
     * Sets every member static and keeps its own flag. Only for a wake (until the restored bodies are ready), a store
     * (stored ships stay in VS without their bodies) and the stop save; never for a live, loaded unit.
     */
    private fun pin(unit: LiveUnit) {
        unit.state = UnitState.WAKING
        logState(unit.key, UnitState.WAKING, unit)
        val bodies = level.shipObjectWorld.allBodies
        for (member in unit.members) {
            if (member.held) continue
            val body = bodies.getById(member.bodyId) ?: continue
            member.ownStatic = member.fixedStatic ?: body.isStatic
            member.held = true
            stored.setDirty()
            staticDebug("BodyUnits.pin body unit=${unit.key}", member.bodyId, true, level, body.dimension) // STATIC-DEBUG: strip
            body.isStatic = true
        }
        val ships = level.shipObjectWorld.allShips
        for (member in unit.ships) {
            if (member.held) continue
            val ship = ships.getById(member.shipId) ?: continue
            member.ownStatic = member.fixedStatic ?: ship.isStatic
            member.held = true
            stored.setDirty()
            staticDebug("BodyUnits.pin ship unit=${unit.key} ownWas=${member.ownStatic}", member.shipId, true, level, ship.chunkClaimDimension) // STATIC-DEBUG: strip
            ship.isStatic = true
        }
    }

    private fun release(unit: LiveUnit) {
        unit.state = UnitState.ACTIVE
        logState(unit.key, UnitState.ACTIVE, unit)
        val bodies = level.shipObjectWorld.allBodies
        for (member in unit.members) {
            if (!member.held && member.fixedStatic == null) continue
            val body = bodies.getById(member.bodyId) ?: continue
            if (member.held) stored.setDirty()
            member.held = false
            if (body.isStatic != member.ownStatic) {
                staticDebug("BodyUnits.release body unit=${unit.key}", member.bodyId, member.ownStatic, level, body.dimension) // STATIC-DEBUG: strip
                body.isStatic = member.ownStatic
            }
        }
        val ships = level.shipObjectWorld.allShips
        for (member in unit.ships) {
            if (!member.held && member.fixedStatic == null) continue
            val ship = ships.getById(member.shipId) ?: continue
            if (member.held) stored.setDirty()
            member.held = false
            if (ship.isStatic != member.ownStatic) {
                staticDebug("BodyUnits.release ship unit=${unit.key}", member.shipId, member.ownStatic, level, ship.chunkClaimDimension) // STATIC-DEBUG: strip
                ship.isStatic = member.ownStatic
            }
        }
    }

    private fun wakeDone(unit: LiveUnit) {
        val wake = unit.wake ?: return
        if (!wake.inPhysics) return
        for (member in unit.members) if (!member.codec.isReady(level, member.bodyId)) return
        endWake(unit)
        logGated(unit.key, "wake ready: {} bodies", unit.members.size)
    }

    private fun endWake(unit: LiveUnit) {
        val wake = unit.wake ?: return
        unit.wake = null
        stored.removeWake(vsDimension, wake)
        waking.remove(unit)
    }

    /**
     * Checks first, then the pin, the records and the deletes, all in this tick: storage is exclusive. A store that
     * must wait leaves the members live and dynamic; it tries again on the next check.
     */
    private fun store(unit: LiveUnit) {
        if (unit.members.size > MAX_RECORDS_PER_UNIT) {
            warnOnce(unit.key, "over $MAX_RECORDS_PER_UNIT bodies, kept live with no tickets")
            release(unit)
            return
        }
        if (!readyToStore(unit)) {
            release(unit)
            return
        }
        val world = level.shipObjectWorld
        pin(unit)
        val records = ArrayList<BodyRecord>(unit.members.size)
        val stale = LongArrayList()
        for (member in unit.members) {
            val body = world.allBodies.getById(member.bodyId)
            if (body == null) {
                stale.add(member.bodyId)
                continue
            }
            records.add(recordOf(member, body))
        }
        var chunks = liveIndex.chunksOf(unit.key) ?: LongArray(0)
        var ships = LongArray(unit.ships.size) { unit.ships[it].shipId }
        var shipStatic = BooleanArray(unit.ships.size) { unit.ships[it].ownStatic }
        // A record that failed to wake still holds the rest of this unit.
        val previous = stored.get(dimension, unit.key)
        if (previous != null) {
            records.addAll(previous.records)
            chunks = (chunks + previous.chunks).distinct().sorted().toLongArray()
            val merged = LinkedHashMap<Long, Boolean>()
            for (i in ships.indices) merged[ships[i]] = shipStatic[i]
            for (i in previous.ships.indices) merged.putIfAbsent(previous.ships[i], previous.shipStatic.getOrElse(i) { false })
            ships = merged.keys.toLongArray()
            shipStatic = merged.values.toBooleanArray()
        }
        detach(unit)
        for (member in unit.members) {
            member.codec.forgetDeleted(level, member.bodyId)
            if (!stale.contains(member.bodyId)) level.deleteStandaloneBody(member.bodyId)
        }
        stored.put(dimension, StoredUnit(unit.key, chunks, records, ships, shipStatic))
        logGated(unit.key, "stored: {} records, {} ships, {} chunks", records.size, ships.size, chunks.size)
        logState(unit.key, UnitState.STORED, unit)
    }

    private fun readyToStore(unit: LiveUnit): Boolean {
        val world = level.shipObjectWorld
        for (member in unit.members) {
            if (!stored.isLanded(vsDimension, member.bodyId)) {
                dirty.add(unit.key)
                return false
            }
            // An unloaded body has no attachments yet, so its record could miss its hold.
            if (world.allBodies.getById(member.bodyId) != null && world.loadedBodies.getById(member.bodyId) == null) return false
        }
        return true
    }

    private fun recordOf(member: Member, body: ServerVsBody): BodyRecord {
        val kin = body.kinematics
        val position = Vector3d(kin.position)
        val rotation = Quaterniond(kin.rotation)
        val velocity = Vector3d(kin.velocity)
        val angular = Vector3d(kin.angularVelocity)
        var host = member.hostShipId
        val ship = if (host != 0L) level.shipObjectWorld.allShips.getById(host) else null
        if (ship != null) {
            val shipRotation = ship.transform.shipToWorldRotation
            ship.transform.worldToShip.transformPosition(position)
            rotation.premul(Quaterniond(shipRotation).conjugate())
            shipRotation.transformInverse(velocity)
            shipRotation.transformInverse(angular)
        } else {
            host = 0L
        }
        return BodyRecord(
            kind = member.codec.kind,
            hostShipId = host,
            position = position,
            rotation = rotation,
            velocity = velocity,
            angularVelocity = angular,
            scale = Vector3d(kin.scaling),
            isStatic = member.fixedStatic ?: if (member.held) member.ownStatic else body.isStatic,
            hold = member.codec.save(level, body),
            fixed = member.fixedStatic != null,
        )
    }

    /** A stored unit wakes when a player comes near; it stays watched while one of its chunks is loaded. */
    private fun wakeIfNear(unitKey: String) {
        val record = stored.get(dimension, unitKey) ?: return
        if (record.chunks.none { level.hasChunk(ChunkPos.getX(it), ChunkPos.getZ(it)) }) return
        if (!unitNear(playerDistance(record.chunks), simulationDistance(), live = false)) {
            watched.add(unitKey)
            return
        }
        wakeStored(unitKey)
    }

    /**
     * Wakes the stored record of live [unit] when one of its chunks is loaded. True when the record is gone after the
     * try: the unit then waits for its next check, so this check does not release a ship before the wake.
     */
    private fun wakeRecordOfLive(unit: LiveUnit): Boolean {
        val record = stored.get(dimension, unit.key) ?: return false
        if (record.chunks.none { level.hasChunk(ChunkPos.getX(it), ChunkPos.getZ(it)) }) return false
        wakeStored(unit.key)
        if (stored.get(dimension, unit.key) != null) return false
        dirty.add(unit.key)
        return true
    }

    /** Each record stays stored until every restore of the unit gives an id; then all records go in this tick. */
    private fun wakeStored(unitKey: String) {
        val record = stored.get(dimension, unitKey) ?: return
        val ships = level.shipObjectWorld.allShips
        for (r in record.records) {
            if (r.hostShipId != 0L && ships.getById(r.hostShipId) == null) return failWake(unitKey, "host ship")
            if (codecOf(r.kind) == null) return failWake(unitKey, "unknown kind " + r.kind)
        }
        val unit = unitOrNew(unitKey)
        unit.state = UnitState.WAKING
        val ids = LongArrayList(record.records.size)
        val codecs = ArrayList<BodyCodec>(record.records.size)
        for (r in record.records) {
            val codec = codecOf(r.kind) ?: continue
            val id = codec.restore(level, worldRecordOf(r))
            if (id == null) {
                rollBack(unit, ids, codecs)
                return failWake(unitKey, "restore " + r.kind)
            }
            join(unitKey, id, codec, r.hostShipId, if (r.fixed) r.isStatic else null)
            unitByBody.get(id)?.members?.firstOrNull { it.bodyId == id }?.let {
                it.held = true
                it.ownStatic = it.fixedStatic ?: r.isStatic
            }
            ids.add(id)
            codecs.add(codec)
        }
        stored.take(dimension, unitKey)
        watched.remove(unitKey)
        clearWarnings(unitKey)
        for (i in record.ships.indices) {
            val shipId = record.ships[i]
            val own = record.shipStatic.getOrElse(i) { false }
            // Null: deleted while the unit was stored.
            val ship = ships.getById(shipId) ?: continue
            if (ship.chunkClaimDimension != vsDimension) {
                if (ship.isStatic != own) {
                    staticDebug("BodyUnits.wake foreign ship unit=$unitKey", shipId, own, level, ship.chunkClaimDimension) // STATIC-DEBUG: strip
                    ship.isStatic = own
                }
                continue
            }
            // A live ship that is not held can be dynamic, so the pin below reads its flag, not the stored one.
            val live = unitByShip.get(shipId) === unit
            if (!live) joinShip(unitKey, shipId, own)
            unitByShip.get(shipId)?.ships?.firstOrNull { it.shipId == shipId }?.let {
                if (live && !it.held) return@let
                it.held = true
                it.ownStatic = it.fixedStatic ?: own
            }
        }
        if (ids.isEmpty) {
            dropIfEmpty(unit)
            return
        }
        setWake(unit, ids)
        logGated(unit.key, "wake start: {} records restored, {} ships", record.records.size, record.ships.size)
        pin(unit)
    }

    /** Merges [ids] into the unit's wake, so the unit is released only when all of them are in physics and ready. */
    private fun setWake(unit: LiveUnit, ids: LongArrayList) {
        unit.wake?.let { ids.addElements(0, it.ids) }
        endWake(unit)
        val wake = Wake(ids.toLongArray())
        unit.wake = wake
        waking.add(unit)
        stored.addWake(vsDimension, wake)
    }

    internal fun deleteWhenLanded(bodyId: Long) {
        if (stored.isLanded(vsDimension, bodyId)) level.deleteStandaloneBody(bodyId) else pendingDeletes.add(bodyId)
    }

    private fun stepPendingDeletes() {
        if (pendingDeletes.isEmpty) return
        val bodies = level.shipObjectWorld.allBodies
        var i = pendingDeletes.size - 1
        while (i >= 0) {
            val id = pendingDeletes.getLong(i)
            if (bodies.getById(id) == null) {
                stored.forgetLanding(vsDimension, id)
                pendingDeletes.removeLong(i)
            } else if (stored.isLanded(vsDimension, id)) {
                level.deleteStandaloneBody(id)
                pendingDeletes.removeLong(i)
            }
            i--
        }
    }

    private fun addToWake(unit: LiveUnit, bodyId: Long) {
        val ids = LongArrayList(1)
        ids.add(bodyId)
        setWake(unit, ids)
    }

    /**
     * Pins every live member static and keeps its own flag, so the stop save has no dynamic member. No tick runs after
     * it, so this is a saved state: the next start rejoins each member WAKING and frees it when its unit is ready.
     */
    internal fun pinForStop() {
        val bodies = Long2BooleanOpenHashMap()
        val ships = Long2BooleanOpenHashMap()
        for (unit in order) {
            clearTickets(unit)
            pin(unit)
            for (member in unit.members) if (member.held) bodies.put(member.bodyId, member.ownStatic)
            for (member in unit.ships) if (member.held) ships.put(member.shipId, member.ownStatic)
        }
        stored.putShutdownHeld(dimension, bodies, ships)
    }

    /** Adds the own flag of each held live member to [bodies] and [ships], for a save. */
    internal fun putHeld(bodies: HashMap<String, Long2BooleanOpenHashMap>, ships: HashMap<String, Long2BooleanOpenHashMap>) {
        for (unit in order) {
            for (member in unit.members) if (member.held) bodies.putHeldFlag(dimension, member.bodyId, member.ownStatic)
            for (member in unit.ships) if (member.held) ships.putHeldFlag(dimension, member.shipId, member.ownStatic)
        }
    }

    /** Deletes the bodies a failed wake made, so the stored records stay the only copy. */
    private fun rollBack(unit: LiveUnit, ids: LongArrayList, codecs: ArrayList<BodyCodec>) {
        for (i in 0 until ids.size) {
            val id = ids.getLong(i)
            leave(id)
            codecs[i].forget(level, id)
            deleteWhenLanded(id)
        }
        dropIfEmpty(unit)
    }

    /** A live unit and a stored record never share a key without a wake attempt; a failed one retries later. */
    private fun wakeBeforeJoin(unitKey: String) {
        if (units.containsKey(unitKey)) return
        val record = stored.get(dimension, unitKey) ?: return
        // A far unit stays stored; the member then joins a live unit that the next evaluation stores again.
        if (!unitNear(playerDistance(record.chunks), simulationDistance(), live = false)) {
            watched.add(unitKey)
            return
        }
        wakeStored(unitKey)
    }

    /** The retry runs on the next chunk load or the one-second check, never on its own timer. */
    private fun failWake(unitKey: String, reason: String) {
        watched.add(unitKey)
        warnOnce(unitKey, reason)
    }

    // UNITS-DEBUG: strip
    private fun debugUnitState(key: String, state: UnitState, chunkCount: Int, near: Boolean, storeBlocked: Boolean) {
        val gate = logGates.getOrPut(key) { LogGate() }
        if (gate.debugState == state) return
        gate.debugState = state
        val players = playerChunks()
        val distance = playerDistance(liveIndex.chunksOf(key) ?: return)
        LOG.info(
            "[UNITS-DEBUG] {} in {}: {} nearest player chunks {}, players {}, simulation {}, unit chunks {}, near {}, storeBlocked {}",
            key, dimension, state, distance, players.size, simulationDistance(), chunkCount, near, storeBlocked,
        )
    }

    private fun logState(unitKey: String, state: UnitState, unit: LiveUnit) {
        val gate = logGates.getOrPut(unitKey) { LogGate() }
        if (gate.state == state) return
        gate.state = state
        val chunks = liveIndex.chunksOf(unitKey)?.size ?: 0
        logGated(unitKey, "state {}: {} bodies, {} ships, {} chunks", state, unit.members.size, unit.ships.size, chunks)
    }

    /** At most [LOG_LINES] lines per unit in each minute, so a flapping unit cannot flood the log. */
    private fun logGated(unitKey: String, message: String, vararg args: Any) {
        val gate = logGates.getOrPut(unitKey) { LogGate() }
        val now = level.gameTime
        if (now - gate.windowStart >= LOG_WINDOW_TICKS) {
            gate.windowStart = now
            gate.lines = 0
        }
        if (gate.lines >= LOG_LINES) return
        gate.lines++
        LOG.info("Body unit {} in {}: $message", unitKey, dimension, *args)
    }

    private fun warnOnce(unitKey: String, reason: String) {
        if (warned.add("$unitKey|$reason")) LOG.warn("Body unit {} in {}: {}", unitKey, dimension, reason)
    }

    private fun clearWarnings(unitKey: String) {
        if (warned.isNotEmpty()) warned.removeIf { it.startsWith("$unitKey|") }
    }

    /** The record with its pose in the WORLD frame, for the codec. */
    private fun worldRecordOf(r: BodyRecord): BodyRecord {
        val ship = if (r.hostShipId != 0L) level.shipObjectWorld.allShips.getById(r.hostShipId) else null
        ship ?: return r
        val shipRotation = ship.transform.shipToWorldRotation
        return BodyRecord(
            kind = r.kind,
            hostShipId = r.hostShipId,
            position = ship.transform.shipToWorld.transformPosition(Vector3d(r.position)),
            rotation = Quaterniond(shipRotation).mul(r.rotation),
            velocity = shipRotation.transform(Vector3d(r.velocity)),
            angularVelocity = shipRotation.transform(Vector3d(r.angularVelocity)),
            scale = r.scale,
            isStatic = r.isStatic,
            hold = r.hold,
            fixed = r.fixed,
        )
    }

    private fun unitOrNew(unitKey: String): LiveUnit = units.getOrPut(unitKey) {
        LiveUnit(unitKey).also {
            it.index = order.size
            order.add(it)
        }
    }

    private fun dropIfEmpty(unit: LiveUnit) {
        if (unit.members.isEmpty() && unit.ships.isEmpty() && unit.anchors.isEmpty()) detach(unit)
    }

    /** Removes [unit] from every live table. Leaves its bodies alone. */
    private fun detach(unit: LiveUnit) {
        if (units[unit.key] !== unit) return
        units.remove(unit.key)
        for (member in unit.members) unitByBody.remove(member.bodyId)
        for (member in unit.ships) unitByShip.remove(member.shipId)
        liveIndex.remove(unit.key)
        clearTickets(unit)
        endWake(unit)
        val last = order.removeAt(order.size - 1)
        if (last !== unit) {
            order[unit.index] = last
            last.index = unit.index
        }
        unit.index = -1
    }

    private companion object {
        const val CHECK_TICKS = 20L
        const val LOG_WINDOW_TICKS = 1200L
        const val LOG_LINES = 4
        const val NO_CHUNK = Long.MIN_VALUE

        /** Ticket level 31 on the chunk itself: entity ticking, so the member chunk simulates as a player's does. */
        const val TICKET_DISTANCE = 2

        // Value is the chunk itself, so each chunk holds one ticket of ours.
        val UNIT_TICKET: TicketType<ChunkPos> = TicketType.create("enderkinesis_body_unit", Comparator.comparingLong(ChunkPos::toLong))

        /** Chunks along one axis of a ship's world AABB. Bounds the member chunks of a huge or broken ship. */
        const val MAX_SHIP_CHUNK_SPAN = 16

        fun chunkOf(x: Double, z: Double): Long =
            ChunkPos.asLong(SectionPos.blockToSectionCoord(Mth.floor(x)), SectionPos.blockToSectionCoord(Mth.floor(z)))
    }
}
