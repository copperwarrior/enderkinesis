package org.shipwrights.enderkinesis.vine

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.InteractionEvent
import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.PlayerEvent
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ThreadLocalRandom
import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.saveddata.SavedData
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.body.onBodyLinksChanged
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.valkyrienskies.core.api.chains.ChainAttachmentState
import org.valkyrienskies.core.api.chains.ChainCreateData
import org.valkyrienskies.core.api.chains.ChainEnd
import org.valkyrienskies.core.api.chains.ChainEndpoint
import org.valkyrienskies.core.api.chains.ChainId
import org.valkyrienskies.core.api.chains.ChainLifecycle
import org.valkyrienskies.core.api.chains.ServerChain
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import kotlin.math.ceil
import kotlin.math.max

/** S2C: one page of the vines of one chunk; the first page replaces the chunk's vines on the client. */
val WOGGAK_VINE_SYNC: ResourceLocation = EnderkinesisMod.id("woggak_vine/sync")
/** S2C: the client forgets the vines of one chunk. */
val WOGGAK_VINE_FORGET: ResourceLocation = EnderkinesisMod.id("woggak_vine/forget")

/** Ticks from the loss of the last anchor to the end of the grey fade; the client uses it for the fade too. */
const val WOGGAK_VINE_FADE_TICKS = 60

/** At least four particle radii, so that no node count makes a link shorter than one particle diameter. */
internal const val VINE_TARGET_SPACING = 0.4
internal const val PARTICLE_RADIUS = 0.1
internal const val MASS_PER_LENGTH = 5.0
/** Newtons on one link or end joint. */
internal const val VINE_BREAK_FORCE = 1.0e7
/** Rigid for now: a finite stiffness snaps vines under their own movement; a VS bug report is pending. */
internal const val VINE_LINK_STIFFNESS = Double.POSITIVE_INFINITY
/** Full width of a player-made vine; the physics values above are for this width. */
const val VINE_WIDTH = 2 * VINE_HALF_WIDTH
const val MIN_VINE_WIDTH = 2.0 / 16
const val MAX_VINE_WIDTH = 6.0 / 16
private const val MIN_LENGTH = 1.0
internal const val BLOCKS_PER_ITEM = 1.0
/** Rule 2 cap on the block tests for the route of one new vine. */
private const val MAX_ROUTE_TESTS = 40_000
/** [WoggakVine.thinning] of a vine that keeps its full width all along. */
const val NO_THINNING = -1
private const val DATA_NAME = "enderkinesis_woggak_vines"

internal val LOG = LogUtils.getLogger()

/**
 * [local] is in shipyard coordinates when [shipId] is set, else in world coordinates.
 * A point with a [joint] sits on another vine; then [block] has no meaning.
 */
class VinePoint(val block: BlockPos, val local: Vector3dc, val shipId: Long?, val joint: VineJoint? = null) {
    fun save(): CompoundTag = CompoundTag().apply {
        putLong("block", block.asLong())
        putDouble("x", local.x()); putDouble("y", local.y()); putDouble("z", local.z())
        if (shipId != null) putLong("ship", shipId)
        joint?.let { put("joint", it.save()) }
    }

    companion object {
        fun load(tag: CompoundTag) = VinePoint(
            BlockPos.of(tag.getLong("block")),
            Vector3d(tag.getDouble("x"), tag.getDouble("y"), tag.getDouble("z")),
            if (tag.contains("ship", Tag.TAG_LONG.toInt())) tag.getLong("ship") else null,
            if (tag.contains("joint", Tag.TAG_COMPOUND.toInt())) VineJoint.load(tag.getCompound("joint")) else null,
        )
    }
}

/** A null [point] is a free end. */
class WoggakVineAnchor(val point: VinePoint?) {
    var released = point == null
    /** The physics-thread pair of a joined end, made when both chains are active; not saved. */
    var pair: JointPair? = null
}

/**
 * [id] is ours and stays the same over a chunk unload and load; [chain] is the VS chain, which a reload replaces.
 * [fromBreak]: made by a split after a link broke; such a vine does not split again on a break.
 */
class WoggakVine(
    val id: Long, val chain: ChainId, start: WoggakVineAnchor, end: WoggakVineAnchor, val fromBreak: Boolean = false,
    /** The VS target link length; every rebuild of this vine uses it again. */
    val spacing: Double = VINE_TARGET_SPACING,
    /** Rope width in blocks; it sets the drawn size and the particle radius, mass and strength. */
    val width: Double = VINE_WIDTH,
) {
    init {
        require(spacing.isFinite() && spacing > 0) { "Woggak Vine $id has spacing $spacing" }
        require(validVineWidth(width)) { "Woggak Vine $id has width $width" }
    }

    var start = start
        internal set
    var end = end
        internal set
    /** Game time when the last anchor went, or -1. */
    var fadeStart = -1L
    /** False on a piece that a creative cut set free; else the vine drops vine items at the end of its fade. */
    var dropsOnFade = true
    /**
     * [NO_THINNING], or the thinner steps this vine starts with; it then gets one step thinner at each vine joined to it.
     * Only the drawn rope thins.
     */
    var thinning = NO_THINNING
    /** Paid blocks that the vine does not hold (reeled in, or a pay-out remainder); always under [BLOCKS_PER_ITEM]. */
    var reelCredit = 0.0
    /** The chunk (ChunkPos long) that saves this vine and whose trackers get it; see [fixedBlockHome]. */
    var home = 0L
        internal set
    /** The path this vine was made along, for a save before VS has its first node positions; not saved. */
    internal var seedNodes: DoubleArray? = null
    internal var seedRest = 0.0
    /** A worldgen vine that no one used yet; only such a vine sleeps. Any use clears it for good. */
    internal var natural = false
    /** Fire fronts on this vine; a save keeps them as ticks left, so a fire goes on after a reload. */
    internal var burns: List<VineBurnFront> = emptyList()
    /** When a joined end of this vine may creak again; not saved. */
    internal val strainGate = StrainGate { EKSounds.WOGGAK_VINE_STRAIN.get() }

    /** Bit 0: the start is joined to another vine; bit 1: the end is. */
    val joinedEnds: Int
        get() = anchorFlags(start, end) and (JOINED_START or JOINED_END)

    /** Bit 2: a ship block holds the start; bit 3: one holds the end. */
    val shipEnds: Int
        get() = anchorFlags(start, end) and (SHIP_START or SHIP_END)

    /** Bit 4: a world block holds the start; bit 5: one holds the end. */
    val blockEnds: Int
        get() = anchorFlags(start, end) and (BLOCK_START or BLOCK_END)
}

/** The joined, ship-held and block-held bits of the two ends, as the sync sends them. */
internal fun anchorFlags(start: WoggakVineAnchor, end: WoggakVineAnchor): Int =
    (if (start.isJoined) JOINED_START else 0) or (if (end.isJoined) JOINED_END else 0) or
        (if (start.isShipHeld) SHIP_START else 0) or (if (end.isShipHeld) SHIP_END else 0) or
        (if (start.isBlockHeld) BLOCK_START else 0) or (if (end.isBlockHeld) BLOCK_END else 0)

/** Vine [old] was split into the vines [pieces] this tick. */
class VineSplit(val old: Long, val pieces: LongArray)

const val JOINED_START = 1
const val JOINED_END = 2
const val SHIP_START = 4
const val SHIP_END = 8
const val BLOCK_START = 16
const val BLOCK_END = 32

internal val WoggakVineAnchor.isJoined get() = !released && point?.joint != null
internal val WoggakVineAnchor.isShipHeld get() = !released && point?.joint == null && point?.shipId != null
internal val WoggakVineAnchor.isBlockHeld get() = !released && point != null && point.joint == null && point.shipId == null

/** A new vine id; random, so that no counter has to be saved before the chunks that hold the ids. */
internal fun newVineId(): Long {
    val id = ThreadLocalRandom.current().nextLong()
    return if (id == 0L) 1L else id
}

/**
 * The vines of the loaded chunks, and the ship-held vines of all chunks. Only the ship-held ones are saved here;
 * VS suspends their chains with the ship. The chunk saves each other vine (see VineChunks).
 */
class WoggakVineData : SavedData() {
    private val live = ArrayList<WoggakVine>()
    val vines: List<WoggakVine> get() = live
    private val byId = HashMap<Long, WoggakVine>()
    private val homes = Long2ObjectOpenHashMap<ArrayList<WoggakVine>>()
    /** Chunks whose vine list changed, so the next sync sends them to their trackers. */
    internal val dirtyChunks = LongOpenHashSet()
    /** Splits of this tick by the home chunk of the split vine, sent with that chunk's sync; not saved. */
    internal val splits = Long2ObjectOpenHashMap<ArrayList<VineSplit>>()
    /** Vines that went with their chunk in this session; joints to them wait. Not saved. */
    internal val unloadedIds = LongOpenHashSet()
    /** VS chains of chunk-saved vines at the last save; VS restores them too, so the first tick deletes them. */
    internal var strayChains = LongArray(0)
    /** Next vine of the round-robin save-copy refresh, and the chunks it did this tick; not saved. */
    internal var snapshotCursor = 0
    internal val snapshotDone = LongOpenHashSet()
    /** Game time of the last tick, so a save can store burn fronts as ticks left; not saved. */
    internal var clock = 0L
    /** Server-thread scratch for node positions; not saved. */
    internal var scratch = DoubleArray(0)
    /** Set when a vine, anchor or joint changes, so the next tick checks which vines still reach an anchor. */
    internal var anchorsDirty = true
    /** Set when a joint pair is made or let go, so the next tick sends the pairs to the physics thread. */
    internal var jointsDirty = true
    /** Entity collision snapshot, rebuilt each tick; not saved. */
    val collider = VineCollider()
    internal val contacts = VineContacts()
    /** Players' masses on the vines they stand on, and their push packet budgets; not saved. */
    internal val riding = VineRiding()
    /** Game time of each player's last shear cut, so shears in both hands cut once a click; not saved. */
    internal val lastPlayerCut = HashMap<UUID, Long>()
    /** Game time of each player's last vine shorten; not saved. */
    internal val lastPlayerShorten = HashMap<UUID, Long>()
    /** Reels by vine id, one for each vine, so a link that comes in is paid once; not saved. */
    internal val reels = Long2ObjectOpenHashMap<VineReel>()
    /** Each player's vine hold; not saved, because a hold ends with the session. */
    internal val holds = HashMap<UUID, VineHold>()
    /** Mantle pulls in progress by player; not saved. */
    internal val mantles = HashMap<UUID, VineMantle>()
    /** Each player's last drawn-rope pick from its client; not saved. */
    internal val aims = HashMap<UUID, VineAim>()
    /** Thrown vines in flight, by vine id; they count as anchored. Not saved, so a reload ends the flight in a fade. */
    internal val throws = Long2ObjectOpenHashMap<VineThrow>()
    /** Ritual of Capturing strikes in flight; not saved. */
    internal val strikes = ArrayList<VineStrike>()
    /** Chains the landed strikes may make this tick; reset each tick. */
    internal val strikeBudget = VineBuildBudget(STRIKE_NODES_PER_TICK, STRIKE_CHAINS_PER_TICK)
    /** Set once the first tick deleted the hold particles that the last session left; not saved. */
    internal var strayHoldsDeleted = false
    internal val sleep = VineSleep()
    /** Game time of the last pin of each vine tip that an animal chews, by vine id; not saved. */
    internal val chewedTips = Long2LongOpenHashMap()
    internal val burns = VineBurns()

    fun vine(id: Long): WoggakVine? = byId[id]

    fun inChunk(chunk: Long): List<WoggakVine> = homes.get(chunk) ?: emptyList()

    internal fun add(vine: WoggakVine) {
        live.add(vine)
        byId[vine.id] = vine
        homeList(vine.home).add(vine)
        unloadedIds.remove(vine.id)
        dirtyChunks.add(vine.home)
    }

    internal fun removeAt(index: Int): WoggakVine {
        val vine = live.removeAt(index)
        if (byId[vine.id] === vine) byId.remove(vine.id)
        unhome(vine)
        return vine
    }

    internal fun remove(vine: WoggakVine) {
        val index = live.indexOf(vine)
        if (index >= 0) removeAt(index)
    }

    /** Moves [vine] to [chunk], and the joints to it with it, so a joint knows where its target waits. */
    internal fun rehome(vine: WoggakVine, chunk: Long) {
        if (vine.home == chunk) return
        unhome(vine)
        vine.home = chunk
        homeList(chunk).add(vine)
        dirtyChunks.add(chunk)
        for (other in live) {
            other.start.point?.joint?.let { if (it.vine == vine.id) it.home = chunk }
            other.end.point?.joint?.let { if (it.vine == vine.id) it.home = chunk }
        }
    }

    /** Tells the trackers of [old]'s chunk that [pieces] replace it, so they draw it until the pieces show. */
    internal fun noteSplit(old: WoggakVine, pieces: List<SplitPiece>) {
        if (pieces.isEmpty()) return
        val list = splits.get(old.home) ?: ArrayList<VineSplit>().also { splits.put(old.home, it) }
        list.add(VineSplit(old.id, LongArray(pieces.size) { pieces[it].vine.id }))
        dirtyChunks.add(old.home)
    }

    /** Sends [vine]'s chunk again, after a change that the client draws. */
    internal fun touch(vine: WoggakVine) {
        vine.natural = false
        dirtyChunks.add(vine.home)
    }

    private fun homeList(chunk: Long): ArrayList<WoggakVine> =
        homes.get(chunk) ?: ArrayList<WoggakVine>().also { homes.put(chunk, it) }

    private fun unhome(vine: WoggakVine) {
        val list = homes.get(vine.home) ?: return
        list.remove(vine)
        if (list.isEmpty()) homes.remove(vine.home)
        dirtyChunks.add(vine.home)
    }

    override fun save(tag: CompoundTag): CompoundTag {
        val list = ListTag()
        var strays = LongArray(live.size)
        var strayCount = 0
        for (vine in live) {
            if (vine.shipEnds == 0) {
                strays[strayCount++] = vine.chain.value
                continue
            }
            list.add(CompoundTag().apply {
                putLong("id", vine.id)
                putLong("chain", vine.chain.value)
                putAnchor("a", vine.start)
                putAnchor("b", vine.end)
                putLong("fade", vine.fadeStart)
                putBoolean("fromBreak", vine.fromBreak)
                putBoolean("noDrops", !vine.dropsOnFade)
                putDouble("reelCredit", vine.reelCredit)
                putDouble("spacing", vine.spacing)
                putDouble("width", vine.width)
                putInt("thinning", vine.thinning)
                putBoolean("natural", vine.natural)
                putLong("home", vine.home)
                putIntArray("burns", vine.burns.saveBurns(clock))
            })
        }
        if (strayCount < strays.size) strays = strays.copyOf(strayCount)
        tag.put("vines", list)
        tag.putLongArray("chunkChains", strays)
        return tag
    }

    companion object {
        fun load(tag: CompoundTag, now: Long): WoggakVineData {
            val data = WoggakVineData()
            val list = tag.getList("vines", Tag.TAG_COMPOUND.toInt())
            for (i in 0 until list.size) {
                val t = list.getCompound(i)
                val spacing = t.getDouble("spacing")
                val width = t.getDouble("width")
                if (!spacing.isFinite() || spacing <= 0 || !validVineWidth(width)) continue
                val vine = WoggakVine(
                    t.getLong("id"), ChainId(t.getLong("chain")), t.getAnchor("a"), t.getAnchor("b"), t.getBoolean("fromBreak"), spacing, width,
                )
                vine.natural = t.getBoolean("natural")
                vine.fadeStart = t.getLong("fade")
                vine.dropsOnFade = !t.getBoolean("noDrops")
                vine.thinning = t.getInt("thinning")
                vine.reelCredit = validReelCredit(t.getDouble("reelCredit"))
                vine.home = t.getLong("home")
                data.add(vine)
                data.restoreBurns(vine, t.getIntArray("burns"), now, null)
            }
            data.strayChains = tag.getLongArray("chunkChains")
            return data
        }
    }
}

internal fun CompoundTag.putAnchor(key: String, anchor: WoggakVineAnchor) {
    anchor.point?.let { put(key, it.save()) }
    putBoolean("${key}r", anchor.released)
}

internal fun CompoundTag.getAnchor(key: String): WoggakVineAnchor {
    val point = if (contains(key, Tag.TAG_COMPOUND.toInt())) VinePoint.load(getCompound(key)) else null
    return WoggakVineAnchor(point).apply { released = getBoolean("${key}r") || point == null }
}

// Lets the entity-move hooks skip the data-storage lookup; filled by the getter, emptied on level unload.
private val loadedVines = ConcurrentHashMap<ServerLevel, WoggakVineData>()

val ServerLevel.woggakVines: WoggakVineData
    get() = dataStorage.computeIfAbsent({ WoggakVineData.load(it, gameTime) }, ::WoggakVineData, DATA_NAME)
        .also { loadedVines.putIfAbsent(this, it) }

/** The vine data once the level ticked at least once; null before, when no vine can exist. */
internal val ServerLevel.loadedWoggakVines: WoggakVineData? get() = loadedVines[this]

fun registerWoggakVineEvents() {
    onServerLevelPostTick { level -> level.tickWoggakVines() }
    registerVinePushes()
    registerVineJoints()
    registerVineHolds()
    registerVineChunks()
    registerVineThrows()
    registerVineTipHolds()
    registerWohlonWind()
    registerVineBurns()
    LifecycleEvent.SERVER_LEVEL_UNLOAD.register { level ->
        // The hold particles go with the level save; the next load deletes them by tag.
        loadedVines.remove(level)?.holds?.clear()
        clearVinePushes(level.dimensionId)
    }
    PlayerEvent.PLAYER_QUIT.register { player -> player.letGoOfVine(false) }
    LifecycleEvent.SERVER_STOPPED.register {
        loadedVines.clear()
        clearVinePushes()
        clearVineJoints()
    }
    InteractionEvent.RIGHT_CLICK_ITEM.register(::shearWoggakVine)
    VineCutNetwork.init()
}

/** [cost] is the number of vine items the vine uses, null when no vine is made; [error] is the thought to show, if any. */
class VineResult(val cost: Int?, val error: Component? = null)

internal fun vineWontReachThought(): Component = Component.translatable("item.enderkinesis.woggak_vine.not_enough")

/** Vine items for a vine between two points; one for each started [BLOCKS_PER_ITEM] blocks. */
fun woggakVineCost(length: Double): Int = ceil(length / BLOCKS_PER_ITEM).toInt().coerceAtLeast(1)

/** The longest span that [items] vine items can link; see [woggakVineCost]. */
internal fun woggakVineReach(items: Int): Double = items * BLOCKS_PER_ITEM

@OptIn(GameTickOnly::class)
fun ServerLevel.createWoggakVine(a: VinePoint, b: VinePoint, available: Int): VineResult {
    val (worldA, start) = attachment(a) ?: return VineResult(null)
    val (worldB, end) = attachment(b) ?: return VineResult(null)
    val length = worldA.distance(worldB)
    if (length < MIN_LENGTH) return VineResult(null)
    val cost = woggakVineCost(length)
    if (cost > available) return VineResult(null, vineWontReachThought())

    val path = newVinePath(worldA, worldB)
    val chain = makeVineChain(path, start, end) ?: return VineResult(null)
    addVine(WoggakVine(newVineId(), chain.id, WoggakVineAnchor(a), WoggakVineAnchor(b)), path)
    return VineResult(cost)
}

/** The path of a new vine from [a] to [b], clear of blocks where it can be. */
private fun ServerLevel.newVinePath(a: Vector3dc, b: Vector3dc): List<Vector3dc> {
    val obstacles = vineObstacles(this).apply { findShips(this@newVinePath, a, b) }
    return VineRoute(obstacles).run {
        lay(a, b, VINE_SAG, newVineLength(a.distance(b)), MAX_ROUTE_TESTS)
        toPath()
    }
}

internal fun validVineWidth(width: Double): Boolean = width in MIN_VINE_WIDTH..MAX_VINE_WIDTH

/** Radius goes with the width; mass and break force go with the cross-section, so with the width squared. */
internal fun vineParticleRadius(width: Double): Double = PARTICLE_RADIUS * width / VINE_WIDTH
internal fun vineMassPerLength(width: Double): Double = MASS_PER_LENGTH * (width / VINE_WIDTH).let { it * it }
internal fun vineBreakForce(width: Double): Double = VINE_BREAK_FORCE * (width / VINE_WIDTH).let { it * it }

/** At least four particle radii, as for [VINE_TARGET_SPACING]: a rebuild then never makes a link under one diameter. */
internal fun vineSpacing(width: Double): Double = max(VINE_TARGET_SPACING, 4 * vineParticleRadius(width))

/** [massPerLength] is for the [VINE_WIDTH] rope; the chain scales it to [width]. */
@OptIn(GameTickOnly::class)
internal fun ServerLevel.makeVineChain(
    path: List<Vector3dc>, start: ChainEndpoint, end: ChainEndpoint, initialVelocity: Vector3dc = Vector3d(),
    massPerLength: Double = MASS_PER_LENGTH, targetSpacing: Double = VINE_TARGET_SPACING, width: Double = VINE_WIDTH,
): ServerChain? = try {
    shipObjectWorld.createChain(ChainCreateData(
        dimensionId = dimensionId,
        path = path,
        start = start,
        end = end,
        targetSpacing = targetSpacing,
        particleRadius = vineParticleRadius(width),
        massPerLength = massPerLength * vineMassPerLength(width) / MASS_PER_LENGTH,
        breakForce = vineBreakForce(width),
        stiffness = VINE_LINK_STIFFNESS,
        initialVelocity = initialVelocity,
    ))
} catch (e: UnsupportedOperationException) {
    LOG.warn("Woggak Vine: chains are not available", e)
    null
}

/** Adds [vine], laid along [path] in world coordinates, to the live list of its home chunk. */
internal fun ServerLevel.addVine(vine: WoggakVine, path: List<Vector3dc>, fallbackHome: Long? = null) {
    vine.home = chooseHome(vine, path, fallbackHome)
    val nodes = DoubleArray(path.size * 3)
    var rest = 0.0
    for ((i, p) in path.withIndex()) {
        nodes[i * 3] = p.x(); nodes[i * 3 + 1] = p.y(); nodes[i * 3 + 2] = p.z()
        if (i > 0) rest += p.distance(path[i - 1])
    }
    vine.seedNodes = nodes
    vine.seedRest = rest
    val data = woggakVines
    data.add(vine)
    data.anchorsDirty = true
    data.setDirty()
}

/** World position and endpoint for [point]; null when its ship or the ship's body is gone, or a joint target is not here. */
internal fun ServerLevel.attachment(point: VinePoint): Pair<Vector3d, ChainEndpoint>? {
    // A joined end is free; the joint solver in VineJoints holds it to the target node.
    point.joint?.let { joint -> return jointPosition(joint)?.let { it to ChainEndpoint.Free } }
    val shipId = point.shipId ?: return Vector3d(point.local) to ChainEndpoint.World(Vector3d(point.local))
    val ship = shipObjectWorld.allShips.getById(shipId) ?: return null
    val bodyId = ship.bodyId ?: return null
    // Body anchors are in model space, which for a ship is shipyard space.
    return ship.shipToWorld.transformPosition(Vector3d(point.local)) to ChainEndpoint.Body(bodyId, Vector3d(point.local))
}

@OptIn(GameTickOnly::class)
private fun ServerLevel.tickWoggakVines() {
    val data = loadedWoggakVines ?: woggakVines
    data.clock = gameTime
    deleteStrayVineChains(data)
    data.sleep.collectObservers(this)
    data.sleep.scanVines(data)
    rebuildLoadedVines(data)
    data.collider.clear()
    tickVineThrows(data)
    tickVineStrikes(data)
    tickVineHolds(data)
    tickVineReels(data)
    tickVineRiders(data)
    tickVineBurns(data)
    publishWohlonWind(data)
    if (data.vines.isEmpty()) {
        publishJointPairs(data)
        flushVineSync(data)
        return
    }
    val world = shipObjectWorld
    data.collider.particles = world.allParticles
    var topology = false
    // Splits add vines at the end of the list; a snapshot of the size keeps the scan bounded.
    var i = 0
    var count = data.vines.size
    while (i < count) {
        val vine = data.vines[i]
        val chain = world.allChains.getById(vine.chain)
        val status = chain?.status
        if (chain == null || status == null || status.lifecycle == ChainLifecycle.REMOVED || status.lifecycle == ChainLifecycle.FAILED) {
            if (status?.lifecycle == ChainLifecycle.FAILED) LOG.warn("Woggak Vine {} failed: {}", vine.chain.value, status.failure)
            data.removeAt(i); count--; topology = true
            continue
        }
        if (status.lifecycle == ChainLifecycle.ACTIVE) {
            vine.seedNodes = null
            if (releaseIfLost(chain, ChainEnd.START, vine.start, status.startAttachment)) { topology = true; data.touch(vine) }
            if (releaseIfLost(chain, ChainEnd.END, vine.end, status.endAttachment)) { topology = true; data.touch(vine) }
            // One split per break lineage: a piece made inside a block can break again at once, and a split on
            // each break then multiplied the chains until physics froze.
            if (status.brokenLinks.isNotEmpty() && !vine.fromBreak && splitWoggakVine(vine, chain, true)) {
                data.removeAt(i); count--; topology = true
                continue
            }
            followHome(data, vine, chain)
            creakJoinedEnds(vine)
        }
        if (!data.collider.add(chain, vine.joinedEnds, vine.width * 0.5)) {
            LOG.warn("Woggak Vine {} has a position that is not finite; it is removed", vine.chain.value)
            if (!world.deleteChain(vine.chain)) LOG.warn("Woggak Vine {} was already removed", vine.chain.value)
            data.removeAt(i); count--; topology = true
            continue
        }
        if (vine.fadeStart >= 0 && gameTime - vine.fadeStart >= WOGGAK_VINE_FADE_TICKS) {
            if (vine.dropsOnFade && vine.burns.isEmpty()) dropFadedVine(chain, vine.reelCredit)
            puffVine(chain, vine.parts)
            if (!world.deleteChain(vine.chain)) LOG.warn("Woggak Vine {} was already removed", vine.chain.value)
            data.removeAt(i); count--; topology = true
            continue
        }
        i++
    }
    if (topology) {
        data.anchorsDirty = true
        data.jointsDirty = true
        data.setDirty()
    }
    sleepFarVines(data)
    publishJointPairs(data)
    if (data.anchorsDirty) {
        data.anchorsDirty = false
        onBodyLinksChanged()
        if (data.startFadeOfUnanchored(gameTime) { isJointWaiting(data, it) }) data.setDirty()
    }
    flushVineSync(data)
}

/** Frees the end when its anchor block or joined vine is gone; returns true when the anchor changed. */
@OptIn(GameTickOnly::class)
private fun ServerLevel.releaseIfLost(chain: ServerChain, end: ChainEnd, anchor: WoggakVineAnchor, state: ChainAttachmentState): Boolean {
    if (anchor.released) return false
    val point = anchor.point ?: return false
    val detached = state == ChainAttachmentState.BROKEN || state == ChainAttachmentState.BODY_REMOVED
    val joint = point.joint
    val lost = !detached && (
        if (joint != null) !followJoint(chain, end, anchor, joint)
        else isAnchorBlockGone(point.block)
    )
    if (!detached && !lost) return false
    if (state == ChainAttachmentState.ATTACHED) chain.setEndpoint(end, ChainEndpoint.Free)
    anchor.released = true
    anchor.pair?.restoreContacts(this)
    anchor.pair = null
    return true
}

/** False while the chunk is not ready: Level.getBlockState blocks the server thread until a pending chunk loads. */
internal fun ServerLevel.isAnchorBlockGone(pos: BlockPos): Boolean {
    if (isOutsideBuildHeight(pos)) return false
    val chunk = chunkSource.getChunkNow(SectionPos.blockToSectionCoord(pos.x), SectionPos.blockToSectionCoord(pos.z))
        ?: return false
    return chunk.getBlockState(pos).getCollisionShape(this, pos).isEmpty
}
