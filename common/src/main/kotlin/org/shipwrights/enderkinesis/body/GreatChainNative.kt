package org.shipwrights.enderkinesis.body

import com.mojang.logging.LogUtils
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.TicketType
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.saveddata.SavedData
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.block.stapleFrame
import org.shipwrights.enderkinesis.dimension.bodyKillY
import org.shipwrights.enderkinesis.dimension.isBelowKillPlane
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.teleport.DimensionJump
import org.shipwrights.enderkinesis.teleport.DimensionJumpListener
import org.shipwrights.enderkinesis.teleport.JumpSide
import org.shipwrights.enderkinesis.teleport.jumpSplitLink
import org.shipwrights.enderkinesis.util.ShipBlockMove
import org.shipwrights.enderkinesis.util.ShipMoveListener
import org.shipwrights.enderkinesis.util.WorldAssemblyListener
import org.shipwrights.enderkinesis.vine.centroidHome
import org.shipwrights.enderkinesis.vine.hasChunk
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.chains.ChainAttachmentState
import org.valkyrienskies.core.api.chains.ChainCreateData
import org.valkyrienskies.core.api.chains.ChainEnd
import org.valkyrienskies.core.api.chains.ChainEndpoint
import org.valkyrienskies.core.api.chains.ChainId
import org.valkyrienskies.core.api.chains.ChainLifecycle
import org.valkyrienskies.core.api.chains.ChainStatus
import org.valkyrienskies.core.api.chains.ServerChain
import org.valkyrienskies.core.api.particles.ParticleMaterial
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.api.world.PhysLevel
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import java.util.Arrays
import kotlin.math.sqrt

/** Unit key prefix of the rigid end links of the first native test; their records are dropped on load. */
const val GREAT_CHAIN_NATIVE_UNIT_PREFIX = "great_chain_native:"

private const val NATIVE_LINK_BITS = 16

/** A native link index at or above this has no [nativeLinkKey]. */
const val NATIVE_MAX_LINKS = 1 shl NATIVE_LINK_BITS

/** A key for link [index] of native chain [chainId]. It is negative, so it never matches a link body id. */
fun nativeLinkKey(chainId: Long, index: Int): Long {
    require(index in 0 until NATIVE_MAX_LINKS) { "native link index $index out of range" }
    return -1L - ((chainId shl NATIVE_LINK_BITS) or index.toLong())
}

/** True for a [nativeLinkKey], false for a link body id. */
fun isNativeLinkKey(key: Long): Boolean = key < 0L

fun nativeKeyChain(key: Long): Long = (-1L - key) ushr NATIVE_LINK_BITS

fun nativeKeyIndex(key: Long): Int = ((-1L - key) and (NATIVE_MAX_LINKS - 1L)).toInt()

/** A native chain and the anchors it hangs on, on either side. A null anchor is a free end. */
interface NativeChainRef {
    val chainId: ChainId
    val anchorA: GreatChainAnchorRef?
    val anchorB: GreatChainAnchorRef?
}

/** The staple of a loaded anchor block in its own frame (world, or shipyard for a ship anchor); null when not loaded. */
internal fun Level.localStaple(ref: GreatChainAnchorRef): LocalStaple? {
    if (!isLoaded(ref.pos)) return null
    val state = getBlockState(ref.pos)
    if (!state.`is`(EKBlocks.GREAT_CHAIN_ANCHOR.get())) return null
    val f = stapleFrame(ref.pos, state)
    return LocalStaple(Vector3d(f.hook), Vector3d(f.out), Vector3d(f.across), Vector3d(f.normal))
}

/** One native test chain: node 0 is in staple A's hole, the last node in staple B's. */
class NativeGreatChain(
    override val chainId: ChainId,
    override var anchorA: GreatChainAnchorRef?,
    override var anchorB: GreatChainAnchorRef?,
) : NativeChainRef {
    // Server thread only, not saved.
    var loggedActive = false
    var loggedClump = false
    var stapleA: LocalStaple? = null
    var stapleB: LocalStaple? = null

    /** The collision poses, kept from tick to tick. */
    val poses = NativeLinkPoses(GreatChainLinkMeasure.maxPitch, GreatChainLinkMeasure.minPitch)
    var nodes = DoubleArray(0)

    /** Redstone between the two anchors; one cell for each link. Not saved, as a replaced record starts dark too. */
    var signal: GreatChainSignalLine? = null
    var signalKeys = LongArray(0)
    var signalCountdown = 0

    /** True while the line needs shifts; a new record checks its inputs one time. */
    var signalActive = true

    /** Game time of the last pose step; the next step covers the ticks since. */
    var posedAt = Long.MIN_VALUE

    /** The nodes and staple axes at the last pose step. */
    private var posedNodes = DoubleArray(0)
    private var posedCount = 0
    private val posedEndA = PosedEnd()
    private val posedEndB = PosedEnd()

    /** Game time before which a tear that VS refused is not tried again. Not saved. */
    var tearRetryAt = Long.MIN_VALUE

    /** Node velocities of the chain this piece came from, set on its nodes once VS has made them. Not saved. */
    var pendingVelocities: DoubleArray? = null

    /**
     * VS's revision of our last command on this chain: VS numbers each chain's commands 1, 2, 3 at send
     * (ServerParticleStore.revision), and only this object sends them. NO_REVISION until known. Not saved.
     */
    var revision = NO_REVISION

    /** The anchor moved to another ship; that end pins to it once VS has its body. Not saved. */
    var repinA: NativeRepin? = null
    var repinB: NativeRepin? = null

    /** Saved: the node positions at the last check, to rebuild the chain when VS does not restore it. */
    var saved = DoubleArray(0)
    var savedCount = 0

    companion object {
        const val NO_REVISION = -1L

        /** create() sends one command, setTargetLength. */
        const val CREATE_COMMANDS = 1L
    }

    fun keep(positions: DoubleArray, n: Int) {
        if (saved.size < n * 3) saved = DoubleArray(n * 3)
        positions.copyInto(saved, 0, 0, n * 3)
        savedCount = n
    }

    /** The largest squared move of the first [n] of [nodes] since the last pose step; infinite when the count changed. */
    fun moveSqrSincePosed(n: Int): Double {
        if (n != posedCount) return Double.POSITIVE_INFINITY
        var most = 0.0
        for (i in 0 until n * 3 step 3) {
            val dx = nodes[i] - posedNodes[i]
            val dy = nodes[i + 1] - posedNodes[i + 1]
            val dz = nodes[i + 2] - posedNodes[i + 2]
            most = maxOf(most, dx * dx + dy * dy + dz * dz)
        }
        return most
    }

    /** True when a staple turned since the last pose step; a ship turning about the staple keeps its pinned node still. */
    fun endsTurnedSincePosed(a: NativeChainEnd, b: NativeChainEnd, eps: Double): Boolean =
        posedEndA.turned(a, eps) || posedEndB.turned(b, eps)

    fun notePosed(n: Int, a: NativeChainEnd, b: NativeChainEnd) {
        if (posedNodes.size < n * 3) posedNodes = DoubleArray(n * 3)
        nodes.copyInto(posedNodes, 0, 0, n * 3)
        posedCount = n
        posedEndA.note(a)
        posedEndB.note(b)
    }

    /** [keep], and true when the saved nodes changed. */
    fun keepIfChanged(positions: DoubleArray, n: Int): Boolean {
        if (n == savedCount && Arrays.equals(saved, 0, n * 3, positions, 0, n * 3)) return false
        keep(positions, n)
        return true
    }
}

/** One chain end's unit staple axes at the last pose step. */
class PosedEnd {
    private var present = false
    private val bar = Vector3d()
    private val outward = Vector3d()

    fun turned(end: NativeChainEnd, eps: Double): Boolean =
        end.present != present || present && (1.0 - bar.dot(end.bar) > eps || 1.0 - outward.dot(end.outward) > eps)

    fun note(end: NativeChainEnd) {
        present = end.present
        bar.set(end.bar)
        outward.set(end.outward)
    }
}

/** One end of a new chain piece: its pin, and the anchor it keeps when that pin is not Free. */
internal class PieceEnd(val pin: ChainEndpoint, val anchor: GreatChainAnchorRef?)

private val FREE_END = PieceEnd(ChainEndpoint.Free, null)

/** A moved anchor's new pin: it waits for its ship in the physics world, then for VS to apply it. */
class NativeRepin(val shipId: Long, val dimension: String) {
    // Written on the physics thread.
    @Volatile var inPhysics = false

    // Server thread: VS's revision of the sent pin command, and the physics tick when it was sent.
    var sentRevision = NOT_SENT
    var sentTick = 0L
    var loggedFailure = false

    companion object {
        const val NOT_SENT = -1L
    }
}

/**
 * The native test chains of one level: which VS chains are ours, their anchors, and their node positions. VS saves
 * the chains only while its physics stage runs, so a save at shutdown has none (VsInternalPipelineImpl.captureParticleCheckpoint).
 */
class GreatChainNativeData : SavedData() {
    val chains = LinkedHashMap<Long, NativeGreatChain>()

    /** Set when the list changes, so the next tick sends it to the players. Not saved. */
    var listDirty = true

    /** Ship id to the kg of native chain that hangs on it; rebuilt on read after a change. Server thread. */
    val shipLoad = Long2DoubleOpenHashMap()
    var loadDirty = true
    /** Set when a chain end changes, so the next tick tells the body units. Not saved. */
    var linksDirty = true

    /** Set while a record has a repin. Not saved. */
    var repinDirty = false

    /** Set while a record has node velocities to carry. Not saved. */
    var velocitiesPending = false

    fun add(chain: NativeGreatChain) {
        chains[chain.chainId.value] = chain
        if (chain.pendingVelocities != null) velocitiesPending = true
        listDirty = true
        loadDirty = true
        linksDirty = true
        setDirty()
    }

    fun remove(id: Long) {
        if (chains.remove(id) == null) return
        listDirty = true
        loadDirty = true
        linksDirty = true
        setDirty()
    }

    // No staple mass: a native chain pins to the anchor block, whose mass is already in the ship's mass.
    fun rebuildLoads() {
        loadDirty = false
        shipLoad.clear()
        for (c in chains.values) shipLoad.addChainShare(c.savedCount - 1, GREAT_CHAIN_LINK_MASS, c.anchorA, c.anchorB)
    }

    override fun save(tag: CompoundTag): CompoundTag {
        val list = ListTag()
        for (c in chains.values) {
            val entry = CompoundTag()
            entry.putLong("id", c.chainId.value)
            c.anchorA?.let { entry.putLong("aShip", it.shipId); entry.putLong("aPos", it.pos.asLong()) }
            c.anchorB?.let { entry.putLong("bShip", it.shipId); entry.putLong("bPos", it.pos.asLong()) }
            entry.putLongArray("nodes", LongArray(c.savedCount * 3) { java.lang.Double.doubleToRawLongBits(c.saved[it]) })
            list.add(entry)
        }
        tag.put("chains", list)
        return tag
    }

    companion object {
        fun load(tag: CompoundTag): GreatChainNativeData {
            val data = GreatChainNativeData()
            val list = tag.getList("chains", Tag.TAG_COMPOUND.toInt())
            for (i in 0 until list.size) {
                val e = list.getCompound(i)
                val id = e.getLong("id")
                val a = if (e.contains("aPos")) GreatChainAnchorRef(e.getLong("aShip"), BlockPos.of(e.getLong("aPos"))) else null
                val b = if (e.contains("bPos")) GreatChainAnchorRef(e.getLong("bShip"), BlockPos.of(e.getLong("bPos"))) else null
                val c = NativeGreatChain(ChainId(id), a, b)
                val bits = e.getLongArray("nodes")
                if (bits.size % 3 == 0) c.keep(DoubleArray(bits.size) { java.lang.Double.longBitsToDouble(bits[it]) }, bits.size / 3)
                data.chains[id] = c
            }
            return data
        }
    }
}

private const val NATIVE_DATA_NAME = "enderkinesis_great_chain_native"

val ServerLevel.greatChainNative: GreatChainNativeData
    get() = dataStorage.computeIfAbsent({ GreatChainNativeData.load(it) }, ::GreatChainNativeData, NATIVE_DATA_NAME)

/**
 * The native-chain test mode, after the vines: a VS chain whose nodes are the link contacts, pinned in the two staple
 * holes. A ship anchor pins to the SHIP's body at the hole in shipyard space, so the chain's weight pulls on the ship;
 * a world anchor pins to the world. Never to a standalone body: VS keeps such a joint in its native checkpoint and the
 * next load fails to map it ("Unmapped retirement placeholder"), which kills the physics thread.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object GreatChainNative : DimensionJumpListener, ShipMoveListener, WorldAssemblyListener {
    private val LOG = LogUtils.getLogger()
    internal const val CHECK_TICKS = 10L
    private val JUMP_TICKET: TicketType<ChunkPos> = TicketType.create("enderkinesis_chain_jump", Comparator.comparingLong(ChunkPos::toLong))
    /** VS snaps pinned path ends to its own anchor points, so the resample gets half a segment of give either way. */
    private const val SPACING_GIVE = 0.5

    /**
     * N/m for each link and end pin: the top link of a 40-block span hung with 1.1 slack (230 kN on 727 kg links) opens
     * 0.4 %. A gap shows from 18 % (about 9 MN), and a link opens 56 % (0.6 blocks) just before it tears.
     */
    internal const val LINK_STIFFNESS = 5.0e7

    /**
     * N; VS tears at it natively. Village ships weigh thousands of tonnes, so a small jolt difference between two linked
     * ships tore a link at 1.5 MN. A steady 1.5 m/s² push on one of two 30 000 t ships peaks near 25 MN.
     */
    private const val LINK_BREAK_FORCE = 3.0e7

    /** m/s. A lay is near straight, so a rest set at once drops the chain into its 1.1 slack and snaps it. */
    private const val REST_RATE = 0.5

    // VS moves a pinned end node onto its anchor at creation, which can shorten the first gap a little.
    private const val PIECE_GAP_MARGIN = 1.05

    /** Spheres touch at the mean pitch where links two apart clash. */
    val nodeRadius: Double get() = GreatChainLinkMeasure.minPitch / 2.0

    private val material = ParticleMaterial(GreatChains.LINK_STATIC_FRICTION, GreatChains.LINK_DYNAMIC_FRICTION, 0.0)

    // Server thread only.
    private var scratch = DoubleArray(0)
    private val checkGone = LongArrayList()
    private val checkLost = ArrayList<NativeGreatChain>()
    private val endA = NativeChainEnd()
    private val endB = NativeChainEnd()
    private const val SECONDS_PER_TICK = 0.05

    /** Node movement in blocks since the last pose step below which a chain counts as still. */
    private const val REST_EPS = 1.0e-4
    private const val REST_EPS_SQR = REST_EPS * REST_EPS

    /** 1 - cos of the staple turn since the last pose step below which an end counts as still: about 1e-4 rad. */
    private const val END_TURN_EPS = 1.0e-8

    // CHAIN-SLEEP-DEBUG: strip. Server thread only.
    private const val SLEEP_DEBUG_TICKS = 1200L
    private var sleepDebugSkips = 0
    private var sleepDebugSteps = 0
    private var sleepDebugMovedMin = Double.POSITIVE_INFINITY

    /**
     * One node for each point of [path]; the links between them each weigh one link, and the rest length is the taut
     * pitch, so the chain can open up to it.
     */
    private fun create(level: ServerLevel, path: List<Vector3dc>, start: ChainEndpoint, end: ChainEndpoint): ServerChain? {
        if (path.size < 2) return null
        var length = 0.0
        for (i in 1 until path.size) length += path[i].distance(path[i - 1])
        if (!length.isFinite() || length <= 0.0) return null
        val links = path.size - 1
        return try {
            level.shipObjectWorld.createChain(
                ChainCreateData(
                    dimensionId = level.dimensionId,
                    path = path,
                    start = start,
                    end = end,
                    // ceil(length / spacing) segments: one for each gap while VS's length stays within half a gap.
                    targetSpacing = length / (links - SPACING_GIVE),
                    particleRadius = nodeRadius,
                    massPerLength = GREAT_CHAIN_LINK_MASS * links / length,
                    material = material,
                    collisionMask = -1,
                    stiffness = LINK_STIFFNESS,
                    breakForce = LINK_BREAK_FORCE,
                ),
            ).also { it.setTargetLength(links * GreatChainLinkMeasure.maxPitch, REST_RATE) }
        } catch (e: IllegalArgumentException) {
            LOG.warn("[native chain] create failed", e)
            null
        } catch (e: UnsupportedOperationException) {
            LOG.warn("[native chain] chains are not available", e)
            null
        }
    }

    /** The hole of [ref] in world space, and its pin: the ship's body for a ship anchor; null while either is not here. */
    private fun anchorPin(level: ServerLevel, ref: GreatChainAnchorRef): Pair<Vector3d, ChainEndpoint>? {
        val local = level.localStaple(ref) ?: return null
        if (ref.shipId == NO_SHIP) return Vector3d(local.hook) to ChainEndpoint.World(Vector3d(local.hook))
        val ship = level.shipObjectWorld.loadedShips.getById(ref.shipId) ?: return null
        val bodyId = ship.bodyId ?: return null
        // Body anchors are in model space, which for a ship is shipyard space.
        return ship.transform.shipToWorld.transformPosition(Vector3d(local.hook)) to ChainEndpoint.Body(bodyId, Vector3d(local.hook))
    }

    /**
     * A new chain for a planned lay of [made].count links between the anchors: the nodes are the two holes and the
     * contacts between planned links. With [hang], the nodes start on the catenary of the rest length instead, so the
     * chain does not drop from the near-straight lay into its slack and swing. False when an anchor is not ready or VS
     * refuses the chain.
     */
    fun createFromPlan(
        level: ServerLevel, made: ChainPlanResult.Made, refA: GreatChainAnchorRef, refB: GreatChainAnchorRef, hang: Boolean = false,
    ): Boolean {
        val (holeA, pinA) = anchorPin(level, refA) ?: return false
        val (holeB, pinB) = anchorPin(level, refB) ?: return false
        val c = made.centres
        val hung = if (hang) catenaryPath(holeA, holeB, c.size * GreatChainLinkMeasure.maxPitch, c.size) else null
        val path = hung ?: ArrayList<Vector3dc>(c.size + 1).apply {
            add(holeA)
            for (i in 0 until c.size - 1) add(Vector3d(c[i]).add(c[i + 1]).mul(0.5))
            add(holeB)
        }
        val chain = create(level, path, pinA, pinB) ?: return false
        val record = NativeGreatChain(chain.id, refA, refB)
        record.revision = NativeGreatChain.CREATE_COMMANDS
        record.keep(DoubleArray(path.size * 3) { path[it / 3].get(it % 3) }, path.size)
        level.greatChainNative.add(record)
        LOG.info("[native chain] {} made: {} links, ends {} and {}", chain.id.value, path.size - 1, pinA.javaClass.simpleName, pinB.javaClass.simpleName)
        return true
    }

    // Server thread only: every repin still open, in any level. Mirrored to [watchedRepins] for the physics thread.
    private val openRepins = ArrayList<NativeRepin>()
    @Volatile private var watchedRepins: Array<NativeRepin> = emptyArray()

    fun clearSession() {
        scratch = DoubleArray(0)
        openRepins.clear()
        watchedRepins = emptyArray()
    }

    fun tick(level: ServerLevel) {
        val data = level.greatChainNative
        if (data.linksDirty) {
            data.linksDirty = false
            level.onBodyLinksChanged()
        }
        if (data.repinDirty) repin(level, data)
        if (data.velocitiesPending) carryVelocities(level, data)
        if (data.chains.isNotEmpty() && level.gameTime % CHECK_TICKS == 0L) checkChains(level, data)
        if (data.chains.isNotEmpty()) {
            tickSignals(level, data)
            stepPoses(level, data)
            GreatChainNativeBreak.step(level, data)
        }
    }

    /** Split, fracture or weld: an anchor that VS2 moved takes its chain end to the new ship. */
    override fun onShipBlocksMoved(level: ServerLevel, move: ShipBlockMove) {
        follow(level, move.fromShipId, move.toShipId, { move.contains(it) }, move::mapBlock)
    }

    /** World-to-ship assembly: a world anchor among the blocks takes its chain end to the new ship. */
    override fun onWorldBlocksAssembled(level: ServerLevel, move: ShipBlockMove) {
        follow(level, NO_SHIP, move.toShipId, { move.contains(it) }, move::mapBlock)
    }

    fun registerMoves() {
        vsApi.physTickEvent.on { event, _ -> markRepinsInPhysics(event.world) }
    }

    private fun follow(level: ServerLevel, fromShipId: Long, toShipId: Long, moved: (BlockPos) -> Boolean, map: (BlockPos) -> BlockPos) {
        val data = level.greatChainNative
        var any = false
        for (c in data.chains.values) {
            val a = c.anchorA
            if (a != null && a.shipId == fromShipId && moved(a.pos)) {
                c.anchorA = GreatChainAnchorRef(toShipId, map(a.pos))
                c.stapleA = null
                c.repinA = openRepin(level, c.repinA, toShipId)
                any = true
            }
            val b = c.anchorB
            if (b != null && b.shipId == fromShipId && moved(b.pos)) {
                c.anchorB = GreatChainAnchorRef(toShipId, map(b.pos))
                c.stapleB = null
                c.repinB = openRepin(level, c.repinB, toShipId)
                any = true
            }
        }
        if (!any) return
        data.repinDirty = true
        data.listDirty = true
        data.loadDirty = true
        data.linksDirty = true
        data.setDirty()
    }

    /** A new repin to ship [shipId] in place of [old]. */
    private fun openRepin(level: ServerLevel, old: NativeRepin?, shipId: Long): NativeRepin {
        old?.let(openRepins::remove)
        val fresh = NativeRepin(shipId, level.dimensionId)
        openRepins.add(fresh)
        watchedRepins = openRepins.toTypedArray()
        return fresh
    }

    private fun closeRepin(repin: NativeRepin?) {
        if (repin == null || !openRepins.remove(repin)) return
        watchedRepins = openRepins.toTypedArray()
    }

    @OptIn(PhysTickOnly::class)
    private fun markRepinsInPhysics(level: PhysLevel) {
        for (r in watchedRepins) {
            if (!r.inPhysics && r.dimension == level.dimension && level.getShipById(r.shipId) != null) r.inPhysics = true
        }
    }

    /**
     * Until VS applies a moved anchor's pin, the end stays on its old pin, which is the same place at the move. VS keeps
     * the old pin when a new one fails, so a repin closes only on the chain's own report.
     */
    private fun repin(level: ServerLevel, data: GreatChainNativeData) {
        val chains = level.shipObjectWorld.allChains
        var waiting = false
        for (c in data.chains.values) {
            if (c.repinA == null && c.repinB == null) continue
            val chain = chains.getById(c.chainId)
            val lifecycle = chain?.status?.lifecycle
            // A missing or failed chain is rebuilt from the moved refs.
            if (chain == null || lifecycle == ChainLifecycle.FAILED || lifecycle == ChainLifecycle.REMOVED) {
                closeRepin(c.repinA)
                closeRepin(c.repinB)
                c.repinA = null
                c.repinB = null
                continue
            }
            stepRepin(level, c, chain)
            if (c.repinA != null || c.repinB != null) waiting = true
        }
        data.repinDirty = waiting
    }

    // One endpoint command in flight per chain, so VS's failure field belongs to it.
    private fun stepRepin(level: ServerLevel, c: NativeGreatChain, chain: ServerChain) {
        val status = chain.status
        val a = c.repinA
        val b = c.repinB
        val sent = when {
            a != null && a.sentRevision != NativeRepin.NOT_SENT -> ChainEnd.START
            b != null && b.sentRevision != NativeRepin.NOT_SENT -> ChainEnd.END
            else -> null
        }
        if (sent != null && !settleSent(c, status, sent)) return
        sendNext(level, c, chain, status)
    }

    /** False while VS has not reported the sent pin of end [end]; true once it closed or must go again. */
    private fun settleSent(c: NativeGreatChain, status: ChainStatus, end: ChainEnd): Boolean {
        val r = checkNotNull(if (end == ChainEnd.START) c.repinA else c.repinB)
        val attached = (if (end == ChainEnd.START) status.startAttachment else status.endAttachment) == ChainAttachmentState.ATTACHED
        if (status.appliedRevision >= r.sentRevision && status.failure == null && attached) {
            closeRepin(r)
            if (end == ChainEnd.START) c.repinA = null else c.repinB = null
            val ref = if (end == ChainEnd.START) c.anchorA else c.anchorB
            LOG.info("[native chain] {} {} follows its anchor to ship {} at {}", c.chainId.value, end, r.shipId, ref?.pos?.toShortString())
            return true
        }
        if (status.failure == null || status.physicsTick <= r.sentTick) return false
        if (!r.loggedFailure) {
            r.loggedFailure = true
            LOG.warn("[native chain] {} {}: VS refused the moved pin ({}); sending it again", c.chainId.value, end, status.failure)
        }
        r.sentRevision = NativeRepin.NOT_SENT
        return true
    }

    private fun sendNext(level: ServerLevel, c: NativeGreatChain, chain: ServerChain, status: ChainStatus) {
        val end = when {
            c.repinA != null -> ChainEnd.START
            c.repinB != null -> ChainEnd.END
            else -> return
        }
        val r = checkNotNull(if (end == ChainEnd.START) c.repinA else c.repinB)
        if (!r.inPhysics || r.sentRevision != NativeRepin.NOT_SENT || !canSend(c, chain)) return
        val ref = (if (end == ChainEnd.START) c.anchorA else c.anchorB) ?: return
        val pin = anchorPin(level, ref)?.second ?: return
        r.sentTick = status.physicsTick
        r.sentRevision = sendEndpoint(c, chain, end, pin)
    }

    /** Sends [endpoint] and returns its VS revision. Callers check [canSend] first. */
    private fun sendEndpoint(c: NativeGreatChain, chain: ServerChain, end: ChainEnd, endpoint: ChainEndpoint): Long {
        check(c.revision != NativeGreatChain.NO_REVISION) { "chain ${c.chainId.value}: endpoint sent before its revision is known" }
        chain.setEndpoint(end, endpoint)
        return ++c.revision
    }

    /** True once [c]'s revision is known; an ACTIVE or SUSPENDED chain learns it here. Before that a free waits for the next check. */
    private fun canSend(c: NativeGreatChain, chain: ServerChain): Boolean {
        learnRevision(c, chain, chain.status.lifecycle)
        return c.revision != NativeGreatChain.NO_REVISION
    }

    private fun carryVelocities(level: ServerLevel, data: GreatChainNativeData) {
        val chains = level.shipObjectWorld.allChains
        var waiting = false
        for (c in data.chains.values) {
            val carried = c.pendingVelocities ?: continue
            val chain = chains.getById(c.chainId)
            val lifecycle = chain?.status?.lifecycle
            // VS seeds a new piece from its pins only, so a free piece would start at rest; the first ACTIVE tick sets it.
            when {
                chain == null || lifecycle == ChainLifecycle.FAILED || lifecycle == ChainLifecycle.REMOVED -> c.pendingVelocities = null
                lifecycle == ChainLifecycle.ACTIVE && setNodeVelocities(level, chain, carried) -> c.pendingVelocities = null
                else -> waiting = true
            }
        }
        data.velocitiesPending = waiting
    }

    /** The native chains in [player]'s view; [GreatChainWatch] picks them. */
    internal fun sendList(player: ServerPlayer, chains: List<NativeGreatChain>) {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeVarInt(chains.size)
        for (c in chains) {
            buf.writeLong(c.chainId.value)
            writeAnchor(buf, c.anchorA)
            writeAnchor(buf, c.anchorB)
        }
        NetworkManager.sendToPlayer(player, GreatChainNetwork.NATIVE_LIST, buf)
    }

    private fun writeAnchor(buf: FriendlyByteBuf, ref: GreatChainAnchorRef?) {
        buf.writeBoolean(ref != null)
        if (ref == null) return
        buf.writeLong(ref.shipId)
        buf.writeLong(ref.pos.asLong())
    }

    fun readAnchor(buf: FriendlyByteBuf): GreatChainAnchorRef? =
        if (buf.readBoolean()) GreatChainAnchorRef(buf.readLong(), BlockPos.of(buf.readLong())) else null

    private fun checkChains(level: ServerLevel, data: GreatChainNativeData) {
        val gone = checkGone
        val lost = checkLost
        try {
            collectCheck(level, data, gone, lost)
            for (i in 0 until gone.size) drop(level, data, gone.getLong(i))
            for (c in lost) rebuild(level, data, c)
        } finally {
            gone.clear()
            lost.clear()
        }
    }

    private fun collectCheck(level: ServerLevel, data: GreatChainNativeData, gone: LongArrayList, lost: ArrayList<NativeGreatChain>) {
        val world = level.shipObjectWorld
        val killY = level.bodyKillY()
        for (c in data.chains.values) {
            val chain = world.allChains.getById(c.chainId)
            val lifecycle = chain?.status?.lifecycle
            if (lifecycle == ChainLifecycle.REMOVED) {
                LOG.info("[native chain] {} is gone (removed)", c.chainId.value)
                gone.add(c.chainId.value)
                continue
            }
            // VS lists a restored chain from the moment the world opens, so a missing one was not saved by VS.
            // A failed one (its ship not in physics yet) is made again from the saved nodes.
            if (chain == null || lifecycle == ChainLifecycle.FAILED) {
                lost.add(c)
                continue
            }
            learnRevision(c, chain, lifecycle)
            freeLostAnchors(level, data, c, chain)
            val n = copyNodes(chain)
            if (n == 0) continue
            if (c.keepIfChanged(scratch, n)) data.setDirty()
            if (lifecycle == ChainLifecycle.ACTIVE) noteActive(c, chain, n)
            if (!c.loggedClump) logClump(c, n)
            if (scratchBelowKillPlane(n, killY)) {
                LOG.info("[native chain] {} fell under the kill plane", c.chainId.value)
                world.deleteChain(c.chainId)
                gone.add(c.chainId.value)
            }
        }
    }

    /**
     * A restored chain publishes its saved revision once physics has it, ACTIVE or SUSPENDED (a SUSPENDED one waits for
     * its pinned bodies, so a Free must not wait for ACTIVE). [sendEndpoint] sends nothing before then, so none of ours
     * is in flight here. PENDING publishes no revision.
     */
    private fun learnRevision(c: NativeGreatChain, chain: ServerChain, lifecycle: ChainLifecycle?) {
        if (c.revision != NativeGreatChain.NO_REVISION) return
        if (lifecycle != ChainLifecycle.ACTIVE && lifecycle != ChainLifecycle.SUSPENDED) return
        c.revision = chain.status.appliedRevision
    }

    private fun noteActive(c: NativeGreatChain, chain: ServerChain, n: Int) {
        if (c.loggedActive) return
        c.loggedActive = true
        LOG.info("[native chain] {} active: nodes={} rest={}", c.chainId.value, n, chain.status.currentRestLength)
    }

    /** True when one of the first [n] nodes in [scratch] is under the kill plane. */
    private fun scratchBelowKillPlane(n: Int, killY: Double): Boolean {
        for (i in 0 until n) if (isBelowKillPlane(scratch[i * 3 + 1], killY)) return true
        return false
    }

    /** A gone ship or anchor block frees that end. VS frees a Body pin itself when the ship goes or changes dimension. */
    private fun freeLostAnchors(level: ServerLevel, data: GreatChainNativeData, c: NativeGreatChain, chain: ServerChain) {
        for (end in ChainEnd.entries) {
            val ref = (if (end == ChainEnd.START) c.anchorA else c.anchorB) ?: continue
            val shipGone = ref.shipId != NO_SHIP && !level.holdsShip(ref.shipId)
            val blockGone = !shipGone && level.isLoaded(ref.pos) && !level.getBlockState(ref.pos).`is`(EKBlocks.GREAT_CHAIN_ANCHOR.get())
            // A free that must wait for the revision comes again at the next check.
            if (shipGone || blockGone) free(level, data, c, chain, end)
        }
    }

    /** False, with nothing changed, while the chain's revision is not known; freeLostAnchors tries again. */
    private fun free(level: ServerLevel, data: GreatChainNativeData, c: NativeGreatChain, chain: ServerChain, end: ChainEnd): Boolean {
        if (!canSend(c, chain)) return false
        val ref = if (end == ChainEnd.START) c.anchorA else c.anchorB
        LOG.info( // CHAIN-FREE-DEBUG: strip
            "[CHAIN-FREE-DEBUG] t={} chain={} end={} via={} ship={} holds={} pos={} loaded={} block={} pins={}/{}",
            level.gameTime, c.chainId.value, end, Throwable().stackTrace.getOrNull(1)?.methodName, ref?.shipId,
            ref?.shipId?.let { it == NO_SHIP || level.holdsShip(it) }, ref?.pos, ref?.pos?.let { level.isLoaded(it) },
            ref?.pos?.takeIf { level.isLoaded(it) }?.let { level.getBlockState(it) },
            chain.status.startAttachment, chain.status.endAttachment,
        )
        if (end == ChainEnd.START) {
            c.anchorA = null
            closeRepin(c.repinA)
            c.repinA = null
        } else {
            c.anchorB = null
            closeRepin(c.repinB)
            c.repinB = null
        }
        sendEndpoint(c, chain, end, ChainEndpoint.Free)
        data.listDirty = true
        data.loadDirty = true
        data.linksDirty = true
        data.setDirty()
        return true
    }

    /**
     * A chain VS did not restore comes back from its saved nodes with the same pins, as the vines rebuild theirs. It
     * waits while an anchor's ship or block is not loaded; a gone anchor leaves that end free.
     */
    private fun rebuild(level: ServerLevel, data: GreatChainNativeData, c: NativeGreatChain) {
        val n = c.savedCount
        if (n < 2) {
            LOG.info("[native chain] {} is gone (missing, no saved nodes)", c.chainId.value)
            drop(level, data, c.chainId.value)
            return
        }
        if (!level.hasChunk(homeOf(c))) return
        if (!anchorSettled(level, c.anchorA) || !anchorSettled(level, c.anchorB)) return
        val start = pinOrWait(level, c.anchorA)?.let { if (endTorn(level, c.anchorA, c.saved, 0)) ChainEndpoint.Free else it } ?: return
        val end = pinOrWait(level, c.anchorB)?.let { if (endTorn(level, c.anchorB, c.saved, n - 1)) ChainEndpoint.Free else it } ?: return
        level.shipObjectWorld.allChains.getById(c.chainId)?.let { level.shipObjectWorld.deleteChain(c.chainId) }
        drop(level, data, c.chainId.value)
        val path = List(n) { Vector3d(c.saved[it * 3], c.saved[it * 3 + 1], c.saved[it * 3 + 2]) }
        val anchorA = c.anchorA.takeIf { start != ChainEndpoint.Free }
        val anchorB = c.anchorB.takeIf { end != ChainEndpoint.Free }
        val chain = create(level, path, start, end) ?: return
        val fresh = NativeGreatChain(chain.id, anchorA, anchorB)
        fresh.revision = NativeGreatChain.CREATE_COMMANDS
        fresh.keep(c.saved, n)
        data.add(fresh)
        CrepusculightChains.remap(level, c.chainId.value, chain.id.value, 0, n)
        LOG.info("[native chain] {} rebuilt as {} from {} saved nodes", c.chainId.value, chain.id.value, n)
    }

    /**
     * False while [ref]'s ship is in a body unit that is not ACTIVE. On a waking unit the ship is not in physics yet (VS
     * fails the restored chain for that); a chain made then pins to it, and the release tore the end links in 2-3 s.
     */
    private fun anchorSettled(level: ServerLevel, ref: GreatChainAnchorRef?): Boolean {
        if (ref == null || ref.shipId == NO_SHIP) return true
        val units = level.bodyUnits
        val key = units.unitOfShip(ref.shipId) ?: return true
        return units.stateOf(key) == UnitState.ACTIVE
    }

    /** The pin of [ref] for an end at node [node]; Free for no anchor, or when that end is too far from its hole. */
    private fun pinUnlessTorn(level: ServerLevel, ref: GreatChainAnchorRef?, positions: DoubleArray, node: Int): ChainEndpoint {
        val (hole, pin) = ref?.let { anchorPin(level, it) } ?: return ChainEndpoint.Free
        return if (endTorn(hole, positions, node)) ChainEndpoint.Free else pin
    }

    private fun endTorn(level: ServerLevel, ref: GreatChainAnchorRef?, positions: DoubleArray, node: Int): Boolean {
        val hole = ref?.let { anchorPin(level, it) }?.first ?: return false
        return endTorn(hole, positions, node)
    }

    // VS moves a pinned end node onto its hole, so a far hole would make one link of that whole gap.
    private fun endTorn(hole: Vector3dc, positions: DoubleArray, node: Int): Boolean {
        val i = node * 3
        return hole.distance(positions[i], positions[i + 1], positions[i + 2]) >
            GreatChainLinkMeasure.maxPitch * GreatChainNativeBreak.BREAK_STRETCH
    }

    /** The pin for [ref]: Free for no anchor or a gone one, null to wait for a ship or block to load. */
    private fun pinOrWait(level: ServerLevel, ref: GreatChainAnchorRef?): ChainEndpoint? {
        if (ref == null) return ChainEndpoint.Free
        if (ref.shipId != NO_SHIP && !level.holdsShip(ref.shipId)) return ChainEndpoint.Free
        if (ref.shipId == NO_SHIP && level.isLoaded(ref.pos) && !level.getBlockState(ref.pos).`is`(EKBlocks.GREAT_CHAIN_ANCHOR.get())) {
            return ChainEndpoint.Free
        }
        return anchorPin(level, ref)?.second
    }

    /** Every chain that the anchor at [pos] holds lets go of it; that end hangs free. */
    fun onAnchorRemoved(level: ServerLevel, pos: BlockPos) {
        val data = level.greatChainNative
        val world = level.shipObjectWorld
        for (c in data.chains.values) {
            val chain = world.allChains.getById(c.chainId) ?: continue
            // A free that must wait for the revision is done by freeLostAnchors, which sees the block gone.
            if (c.anchorA?.pos == pos) free(level, data, c, chain, ChainEnd.START)
            if (c.anchorB?.pos == pos) free(level, data, c, chain, ChainEnd.END)
        }
    }

    /** Writes the two nodes of link [link] of chain [chainId] to [start] and [end]; false when the chain or link is gone. */
    fun linkNodes(level: ServerLevel, chainId: Long, link: Int, start: Vector3d, end: Vector3d): Boolean {
        val c = level.greatChainNative.chains[chainId] ?: return false
        val chain = level.shipObjectWorld.allChains.getById(c.chainId) ?: return false
        val n = copyNodes(chain)
        if (link !in 0 until n - 1) return false
        val i = link * 3
        start.set(scratch[i], scratch[i + 1], scratch[i + 2])
        end.set(scratch[i + 3], scratch[i + 4], scratch[i + 5])
        return true
    }

    /** The live VS chain of record [chainId]; null when the record or its chain is not here. */
    fun liveChain(level: ServerLevel, chainId: Long): ServerChain? {
        val c = level.greatChainNative.chains[chainId] ?: return null
        return level.shipObjectWorld.allChains.getById(c.chainId)
    }

    /** Record id and link count of the newest native chain between anchors [a] and [b], either way round. */
    fun chainBetween(level: ServerLevel, a: BlockPos, b: BlockPos): Pair<Long, Int>? {
        var found: NativeGreatChain? = null
        for (c in level.greatChainNative.chains.values) {
            val pa = c.anchorA?.pos ?: continue
            val pb = c.anchorB?.pos ?: continue
            if ((pa == a && pb == b) || (pa == b && pb == a)) found = c
        }
        return found?.let { it.chainId.value to it.savedCount - 1 }
    }

    /** True while record [chainId] exists, live or waiting for its rebuild. */
    fun hasRecord(level: ServerLevel, chainId: Long): Boolean = level.greatChainNative.chains.containsKey(chainId)

    /** Once per chain: in a clump, do nodes two apart hold their spheres apart (same-chain self-collision)? */
    private fun logClump(c: NativeGreatChain, n: Int) {
        val r = nodeRadius
        var closest = Double.MAX_VALUE
        for (i in 0 until n - 2) {
            val dx = scratch[i * 3] - scratch[i * 3 + 6]
            val dy = scratch[i * 3 + 1] - scratch[i * 3 + 7]
            val dz = scratch[i * 3 + 2] - scratch[i * 3 + 8]
            closest = minOf(closest, Math.sqrt(dx * dx + dy * dy + dz * dz))
        }
        if (closest >= 4.0 * r) return
        c.loggedClump = true
        LOG.info(
            "[native chain] {} clump: nodes two apart at {} px; spheres touch at {} px -> {}",
            c.chainId.value, "%.2f".format(closest * 16.0), "%.2f".format(2.0 * r * 16.0),
            if (closest < 2.0 * r * 0.95) "OVERLAP, no same-chain self-collision" else "held apart, self-collision works",
        )
    }

    /** Node count, with the positions in [scratch]; 0 when the chain has none. */
    private fun copyNodes(chain: ServerChain): Int {
        val n = chain.copyNodePositions(scratch)
        if (n * 3 <= scratch.size) return n
        scratch = DoubleArray(n * 3)
        return chain.copyNodePositions(scratch)
    }

    /**
     * As a Woggak Vine (VineChunks.unloadVineChunk): a chain with no ship end leaves physics when its home chunk
     * unloads, and [rebuild] makes it again from its saved nodes once that chunk and both anchors are back. VS
     * suspends a ship-held chain with its ship, so that one stays. Server thread, before the chunk goes.
     */
    fun unloadChunk(level: ServerLevel, chunk: Long) {
        val data = level.greatChainNative
        if (data.chains.isEmpty()) return
        val world = level.shipObjectWorld
        for (c in data.chains.values) {
            if (c.hasShipEnd() || c.savedCount < 2 || homeOf(c) != chunk) continue
            val chain = world.allChains.getById(c.chainId) ?: continue
            val n = copyNodes(chain)
            if (n >= 2) c.keep(scratch, n)
            world.deleteChain(c.chainId)
            c.signal?.let { GreatChainSignal.sendDark(level, c.signalKeys, it) }
            c.signal = null
            c.signalActive = false
            // The unloading chunk was saved just before; a block change there now would be lost.
            for (ref in arrayOf(c.anchorA, c.anchorB)) {
                if (ref != null && ChunkPos.asLong(ref.pos.x shr 4, ref.pos.z shr 4) != chunk) GreatChainSignal.settleAnchor(level, ref.pos)
            }
            data.listDirty = true
            data.setDirty()
        }
    }

    private fun NativeGreatChain.hasShipEnd(): Boolean =
        (anchorA?.shipId ?: NO_SHIP) != NO_SHIP || (anchorB?.shipId ?: NO_SHIP) != NO_SHIP

    // As fixedBlockHome for vines: a world anchor's chunk, else the chunk under the saved nodes.
    private fun homeOf(c: NativeGreatChain): Long {
        val ref = c.anchorA?.takeIf { it.shipId == NO_SHIP } ?: c.anchorB?.takeIf { it.shipId == NO_SHIP }
        return if (ref != null) ChunkPos.asLong(ref.pos.x shr 4, ref.pos.z shr 4) else centroidHome(c.saved, c.savedCount)
    }

    /**
     * Mining link [link] (between nodes link and link + 1): the chain goes, and each side with a link left comes back as
     * its own chain from the current node positions. A side that still reaches a staple keeps that pin, so mining an
     * end link frees that end.
     */
    fun cut(level: ServerLevel, chainId: Long, link: Int): Boolean =
        split(level, chainId, intArrayOf(link), freeStart = false, freeEnd = false) == SplitResult.DONE

    /** STALE: the chain or its nodes do not match yet, so try again next tick. REFUSED: VS refused a piece. */
    enum class SplitResult { DONE, STALE, REFUSED }

    /**
     * Takes out every link in [cuts] (rising) in one pass, and lets go of each end whose pin VS reports torn
     * ([freeStart], [freeEnd]), so no torn link or pin lives on in a new piece. With no cut, the live chain only lets go.
     */
    fun split(level: ServerLevel, chainId: Long, cuts: IntArray, freeStart: Boolean, freeEnd: Boolean): SplitResult {
        val data = level.greatChainNative
        val c = data.chains[chainId] ?: return SplitResult.STALE
        val world = level.shipObjectWorld
        val chain = world.allChains.getById(c.chainId) ?: return SplitResult.STALE
        if (cuts.isEmpty()) return letGo(level, data, c, chain, freeStart, freeEnd)
        val n = copyNodes(chain)
        if (n < 2 || cuts.any { it !in 0 until n - 1 }) return SplitResult.STALE
        val positions = scratch.copyOf(n * 3)
        val start = PieceEnd(if (freeStart) ChainEndpoint.Free else pinUnlessTorn(level, c.anchorA, positions, 0), c.anchorA)
        val end = PieceEnd(if (freeEnd) ChainEndpoint.Free else pinUnlessTorn(level, c.anchorB, positions, n - 1), c.anchorB)
        val ranges = nativeCutLinks(n, cuts)
        val pieces = cutPieces(level, positions, ranges, start, end, nodeVelocities(level, chain, n)) ?: return SplitResult.REFUSED
        world.deleteChain(c.chainId)
        drop(level, data, chainId)
        for (i in pieces.indices) {
            val range = ranges[i]
            data.add(pieces[i])
            CrepusculightChains.remap(level, chainId, pieces[i].chainId.value, range.first, range.last - range.first + 1)
        }
        LOG.info("[native chain] {} cut at links {} of {}", chainId, cuts.contentToString(), n - 1)
        for (ref in arrayOf(c.anchorA, c.anchorB)) ref?.let { GreatChainSignal.settleAnchor(level, it.pos) }
        return SplitResult.DONE
    }

    /** With no cut, the live chain only lets go of each torn end that has an anchor. */
    private fun letGo(
        level: ServerLevel, data: GreatChainNativeData, c: NativeGreatChain, chain: ServerChain, freeStart: Boolean, freeEnd: Boolean,
    ): SplitResult {
        val startFreed = freeStart && c.anchorA != null && free(level, data, c, chain, ChainEnd.START)
        val endFreed = freeEnd && c.anchorB != null && free(level, data, c, chain, ChainEnd.END)
        return if (startFreed || endFreed) SplitResult.DONE else SplitResult.STALE
    }

    /** The pieces of [ranges]; null, with none left behind, when VS refused one. Only the outer pieces keep [start] and [end]. */
    private fun cutPieces(
        level: ServerLevel, positions: DoubleArray, ranges: List<IntRange>, start: PieceEnd, end: PieceEnd, velocities: DoubleArray,
    ): List<NativeGreatChain>? {
        val last = positions.size / 3 - 1
        val pieces = ArrayList<NativeGreatChain>(ranges.size)
        // The old chain stays until every piece exists, so a refused piece cannot erase the whole chain.
        for (range in ranges) {
            val made = piece(
                level, positions, range, if (range.first == 0) start else FREE_END, if (range.last == last) end else FREE_END, velocities,
            )
            if (made == null) {
                for (p in pieces) level.shipObjectWorld.deleteChain(p.chainId)
                return null
            }
            pieces.add(made)
        }
        return pieces
    }

    /**
     * A new chain for the nodes in [range], not yet in the data; null when VS refused it. Its gaps are opened to a
     * valid spacing from the pinned end, as VS refuses a chain whose spacing is under its particle diameter.
     */
    private fun piece(
        level: ServerLevel, positions: DoubleArray, range: IntRange, start: PieceEnd, end: PieceEnd, velocities: DoubleArray? = null,
    ): NativeGreatChain? {
        val path = nativePiecePath(positions, range, nodeRadius * 2.0 * PIECE_GAP_MARGIN, fromEnd = end.pin != ChainEndpoint.Free)
        val chain = create(level, path, start.pin, end.pin) ?: return null
        val record = NativeGreatChain(
            chain.id, start.anchor.takeIf { start.pin != ChainEndpoint.Free }, end.anchor.takeIf { end.pin != ChainEndpoint.Free },
        )
        record.revision = NativeGreatChain.CREATE_COMMANDS
        record.keep(DoubleArray(path.size * 3) { path[it / 3].get(it % 3) }, path.size)
        record.pendingVelocities = velocities?.copyOfRange(range.first * 3, (range.last + 1) * 3)
        return record
    }

    /** The velocity of each of the first [n] nodes of [chain]; zero for a node VS has not published. */
    private fun nodeVelocities(level: ServerLevel, chain: ServerChain, n: Int): DoubleArray {
        val out = DoubleArray(n * 3)
        val ids = chain.nodeIds
        val particles = level.shipObjectWorld.allParticles
        for (i in 0 until minOf(n, ids.size)) {
            val v = particles.getById(ids[i])?.velocity ?: continue
            out[i * 3] = v.x()
            out[i * 3 + 1] = v.y()
            out[i * 3 + 2] = v.z()
        }
        return out
    }

    /**
     * Sets [velocities] on the nodes of [chain], matched by place along the chain, as VS may make one node more or
     * fewer than the path. False while VS has not made the nodes.
     */
    private fun setNodeVelocities(level: ServerLevel, chain: ServerChain, velocities: DoubleArray): Boolean {
        val ids = chain.nodeIds
        val from = velocities.size / 3
        if (ids.isEmpty() || from == 0) return ids.isNotEmpty()
        val particles = level.shipObjectWorld.allParticles
        val last = ids.size - 1
        for (i in ids.indices) {
            val j = if (last == 0) 0 else ((i.toLong() * (from - 1) + last / 2) / last).toInt()
            particles.getById(ids[i])?.setVelocity(Vector3d(velocities[j * 3], velocities[j * 3 + 1], velocities[j * 3 + 2]))
        }
        return true
    }

    /** Centre of link [link], for the mining reach check; null when the chain or link is gone. */
    fun linkCentre(level: ServerLevel, chainId: Long, link: Int): Vector3d? {
        val c = level.greatChainNative.chains[chainId] ?: return null
        val chain = level.shipObjectWorld.allChains.getById(c.chainId) ?: return null
        val n = copyNodes(chain)
        if (link !in 0 until n - 1) return null
        val i = link * 3
        return Vector3d(scratch[i] + scratch[i + 3], scratch[i + 1] + scratch[i + 4], scratch[i + 2] + scratch[i + 5]).mul(0.5)
    }

    /** Steps each chain's collision poses by the game time since its last step; the entity collision only reads them. */
    private fun stepPoses(level: ServerLevel, data: GreatChainNativeData) {
        val now = level.gameTime
        for (c in data.chains.values) {
            val chain = level.shipObjectWorld.allChains.getById(c.chainId) ?: continue
            var n = chain.copyNodePositions(c.nodes)
            if (n * 3 > c.nodes.size) {
                c.nodes = DoubleArray(n * 3)
                n = chain.copyNodePositions(c.nodes)
            }
            if (n <= 0) continue
            if (c.stapleA == null) c.stapleA = c.anchorA?.let { level.localStaple(it) }
            if (c.stapleB == null) c.stapleB = c.anchorB?.let { level.localStaple(it) }
            setEnd(level, c.anchorA, c.stapleA, endA)
            setEnd(level, c.anchorB, c.stapleB, endB)
            val moveSqr = c.moveSqrSincePosed(n)
            // A still chain keeps its poses; the twist resumes from dt 0, not from the ticks it slept.
            if (moveSqr <= REST_EPS_SQR && !c.endsTurnedSincePosed(endA, endB, END_TURN_EPS) && !GreatChainWatch.watched(level, c)) {
                c.posedAt = Long.MIN_VALUE
                sleepDebugSkips++ // CHAIN-SLEEP-DEBUG: strip
                continue
            }
            sleepDebugSteps++ // CHAIN-SLEEP-DEBUG: strip
            if (moveSqr > REST_EPS_SQR && moveSqr.isFinite()) sleepDebugMovedMin = minOf(sleepDebugMovedMin, moveSqr) // CHAIN-SLEEP-DEBUG: strip
            val dt = if (c.posedAt == Long.MIN_VALUE) 0.0 else (now - c.posedAt) * SECONDS_PER_TICK
            c.posedAt = now
            c.poses.update(c.nodes, n, endA, endB, dt)
            c.notePosed(n, endA, endB)
        }
        if (now % SLEEP_DEBUG_TICKS == 0L) logSleepDebug(level, data) // CHAIN-SLEEP-DEBUG: strip
    }

    // CHAIN-SLEEP-DEBUG: strip
    private fun logSleepDebug(level: ServerLevel, data: GreatChainNativeData) {
        val movedMin = if (sleepDebugMovedMin.isFinite()) sqrt(sleepDebugMovedMin) else -1.0
        LOG.info(
            "[CHAIN-SLEEP-DEBUG] t={} dim={} chains={} skips={} steps={} smallestMoveAboveEps={}",
            level.gameTime, level.dimensionId, data.chains.size, sleepDebugSkips, sleepDebugSteps, movedMin,
        )
        sleepDebugSkips = 0
        sleepDebugSteps = 0
        sleepDebugMovedMin = Double.POSITIVE_INFINITY
    }

    /** A ship anchor's staple moves with the ship; a world anchor's stays put. */
    private fun setEnd(level: ServerLevel, ref: GreatChainAnchorRef?, local: LocalStaple?, end: NativeChainEnd) {
        end.clear()
        if (ref == null || local == null) return
        if (ref.shipId == NO_SHIP) {
            end.setStaple(local, null, null)
            return
        }
        val t = level.shipObjectWorld.allShips.getById(ref.shipId)?.transform ?: return
        end.setStaple(local, t.shipToWorld, t.shipToWorldRotation)
    }

    /** Moves each live, fully anchored chain's redstone one link every [GreatChainSignal.TICKS_PER_LINK] ticks. */
    private fun tickSignals(level: ServerLevel, data: GreatChainNativeData) {
        for (c in data.chains.values) {
            if (!c.signalActive) continue
            val a = c.anchorA
            val b = c.anchorB
            if (a == null || b == null) {
                c.signalActive = false
                continue
            }
            if (--c.signalCountdown > 0) continue
            c.signalCountdown = GreatChainSignal.TICKS_PER_LINK
            c.signalActive = GreatChainSignal.advance(level, c.chainId.value, lineOf(level, c), c.signalKeys, a.pos, b.pos)
        }
    }

    /** An input that changes between shifts still enters the native chains at [pos], and wakes them. */
    fun sampleAt(level: ServerLevel, pos: BlockPos, power: Int) {
        for (c in level.greatChainNative.chains.values) {
            val atA = c.anchorA?.pos == pos
            if (!atA && c.anchorB?.pos != pos) continue
            val line = lineOf(level, c)
            line.sample(atA, line.charged(atA, power, level.gameTime))
            if (!c.signalActive) {
                c.signalActive = true
                c.signalCountdown = GreatChainSignal.TICKS_PER_LINK
            }
        }
    }

    /** Each native chain's signal line in [level] with its link keys. */
    internal inline fun forEachLine(level: ServerLevel, action: (LongArray, GreatChainSignalLine) -> Unit) {
        for (c in level.greatChainNative.chains.values) c.signal?.let { action(c.signalKeys, it) }
    }

    // A count change after a check makes a new, dark line, like a replaced body record.
    private fun lineOf(level: ServerLevel, c: NativeGreatChain): GreatChainSignalLine {
        val links = maxOf(c.savedCount - 1, 1)
        val old = c.signal
        if (old != null) {
            if (old.count == links) return old
            GreatChainSignal.sendDark(level, c.signalKeys, old)
        }
        val line = GreatChainSignalLine(links)
        c.signal = line
        c.signalKeys = LongArray(links) { nativeLinkKey(c.chainId.value, it) }
        return line
    }

    /** True when ship [shipId] exists and is in this level; a ship in another dimension holds no chain here. */
    private fun ServerLevel.holdsShip(shipId: Long): Boolean =
        shipObjectWorld.allShips.getById(shipId)?.chunkClaimDimension == dimensionId

    /**
     * A chain with an end on a jumping ship goes with it when its other end goes too or is free. When its other end
     * stays, the chain splits at its middle link: one half hangs from each anchor, each in its own dimension.
     */
    override fun beforeJump(jump: DimensionJump) {
        val level = jump.source
        val data = level.greatChainNative
        if (data.chains.isEmpty()) return
        for (c in data.chains.values.toList()) {
            val a = jump.sideOf(c.anchorA)
            val b = jump.sideOf(c.anchorB)
            if (a != JumpSide.GOES && b != JumpSide.GOES) continue
            if (a == JumpSide.STAYS || b == JumpSide.STAYS) splitForJump(level, data, c, startGoes = a == JumpSide.GOES, jump)
            else carryForJump(level, data, c, jump)
        }
    }

    private fun DimensionJump.sideOf(ref: GreatChainAnchorRef?): JumpSide = when {
        ref == null -> JumpSide.FREE
        moves(ref.shipId.takeIf { it != NO_SHIP }) -> JumpSide.GOES
        else -> JumpSide.STAYS
    }

    /** Where [ref] of a jumping ship is after the move. */
    private fun DimensionJump.shifted(ref: GreatChainAnchorRef?): GreatChainAnchorRef? = ref?.copy(pos = shifts.mapBlock(ref.pos))

    private fun carryForJump(level: ServerLevel, data: GreatChainNativeData, c: NativeGreatChain, jump: DimensionJump) {
        val chain = level.shipObjectWorld.allChains.getById(c.chainId)
        val live = chain?.let { copyNodes(it) } ?: 0
        val n = if (live >= 2) live else c.savedCount
        if (n < 2) return
        val moved = jump.move.applyNodes(if (live >= 2) scratch else c.saved, n)
        val anchorA = c.anchorA
        val anchorB = c.anchorB
        if (chain != null) level.shipObjectWorld.deleteChain(c.chainId)
        drop(level, data, c.chainId.value)
        LOG.info("[native chain] {} goes with a dimension jump", c.chainId.value)
        val oldId = c.chainId.value
        jump.onChainArrival(oldId, anchorA, anchorB) { dest -> arriveFromJump(dest, oldId, moved, 0 until n, jump.shifted(anchorA), jump.shifted(anchorB)) }
    }

    private fun splitForJump(level: ServerLevel, data: GreatChainNativeData, c: NativeGreatChain, startGoes: Boolean, jump: DimensionJump) {
        val world = level.shipObjectWorld
        // A chain that waits for its rebuild has no nodes to split; its jumping end then lets go.
        val chain = world.allChains.getById(c.chainId) ?: return
        val n = copyNodes(chain)
        if (n < 2) return
        val positions = scratch.copyOf(n * 3)
        val (before, after) = nativeCutLink(n, jumpSplitLink(n))
        val stayRange = if (startGoes) after else before
        val goRange = if (startGoes) before else after
        val stayRef = if (startGoes) c.anchorB else c.anchorA
        val goRef = if (startGoes) c.anchorA else c.anchorB
        val stayPin = stayRef?.let { anchorPin(level, it)?.second } ?: ChainEndpoint.Free
        val stay = stayRange?.let {
            if (startGoes) piece(level, positions, it, FREE_END, PieceEnd(stayPin, stayRef))
            else piece(level, positions, it, PieceEnd(stayPin, stayRef), FREE_END)
        }
        world.deleteChain(c.chainId)
        drop(level, data, c.chainId.value)
        if (stay != null && stayRange != null) {
            data.add(stay)
            CrepusculightChains.remap(level, c.chainId.value, stay.chainId.value, stayRange.first, stayRange.last - stayRange.first + 1)
        }
        LOG.info("[native chain] {} split in half by a dimension jump", c.chainId.value)
        if (goRange == null) return
        val moved = jump.move.applyNodes(positions, n)
        val oldId = c.chainId.value
        jump.onChainArrival(oldId, goRef, null) { dest ->
            val anchor = jump.shifted(goRef)
            if (startGoes) arriveFromJump(dest, oldId, moved, goRange, anchor, null) else arriveFromJump(dest, oldId, moved, goRange, null, anchor)
        }
    }

    /**
     * Runs [work] as an arrival. While it waits, a ticket loads each anchor chunk that is not loaded, so the wait ends.
     * The tickets go when [work] is done, or at settle when the jump drops its arrivals.
     */
    private fun DimensionJump.onChainArrival(
        oldId: Long, anchorA: GreatChainAnchorRef?, anchorB: GreatChainAnchorRef?, work: (ServerLevel) -> Boolean,
    ) {
        val held = LongOpenHashSet(2)
        var logged = false
        fun release(level: ServerLevel) {
            val it = held.iterator()
            while (it.hasNext()) {
                val chunk = ChunkPos(it.nextLong())
                level.chunkSource.removeRegionTicket(JUMP_TICKET, chunk, 0, chunk)
            }
            held.clear()
        }
        fun hold(level: ServerLevel, ref: GreatChainAnchorRef?) {
            if (ref == null || level.isLoaded(ref.pos)) return
            val chunk = ChunkPos(ref.pos)
            if (held.add(chunk.toLong())) level.chunkSource.addRegionTicket(JUMP_TICKET, chunk, 0, chunk)
        }
        onArrival { dest ->
            val done = work(dest)
            if (done) {
                release(dest)
            } else {
                if (!logged) {
                    logged = true
                    LOG.info("[native chain] {} waits after a dimension jump: {}", oldId, arrivalWait(dest, shifted(anchorA), shifted(anchorB)))
                }
                hold(dest, anchorA)
                hold(dest, anchorB)
            }
            done
        }
        onSettled(::release)
    }

    /** False while an anchor of the jumped chain is not loaded yet in [level]. */
    private fun arriveFromJump(
        level: ServerLevel, oldId: Long, positions: DoubleArray, range: IntRange, anchorA: GreatChainAnchorRef?, anchorB: GreatChainAnchorRef?,
    ): Boolean {
        val start = arrivalPin(level, anchorA) ?: return false
        val end = arrivalPin(level, anchorB) ?: return false
        val record = piece(level, positions, range, PieceEnd(start, anchorA), PieceEnd(end, anchorB))
        if (record == null) {
            LOG.warn("[native chain] VS refused a chain that came with a dimension jump")
            return true
        }
        level.greatChainNative.add(record)
        CrepusculightChains.remap(level, oldId, record.chainId.value, range.first, range.last - range.first + 1)
        LOG.info("[native chain] {} came with a dimension jump as {}", oldId, record.chainId.value)
        return true
    }

    /** The pin of [ref] after a jump: Free for no anchor or a gone one, null while its block is not loaded. */
    private fun arrivalPin(level: ServerLevel, ref: GreatChainAnchorRef?): ChainEndpoint? {
        if (ref == null) return ChainEndpoint.Free
        if (ref.shipId != NO_SHIP && !level.holdsShip(ref.shipId)) return ChainEndpoint.Free
        if (!level.isLoaded(ref.pos)) return null
        if (!level.getBlockState(ref.pos).`is`(EKBlocks.GREAT_CHAIN_ANCHOR.get())) return ChainEndpoint.Free
        return anchorPin(level, ref)?.second
    }

    /** Why [arrivalPin] waits for one of the anchors. */
    private fun arrivalWait(level: ServerLevel, anchorA: GreatChainAnchorRef?, anchorB: GreatChainAnchorRef?): String {
        for (ref in listOfNotNull(anchorA, anchorB)) {
            if (arrivalPin(level, ref) != null) continue
            if (!level.isLoaded(ref.pos)) return "the chunk of anchor ${ref.pos.toShortString()} is not loaded"
            if (ref.shipId != NO_SHIP && level.shipObjectWorld.loadedShips.getById(ref.shipId) == null) return "ship ${ref.shipId} is not loaded"
            return "ship ${ref.shipId} has no body"
        }
        return "no anchor waits"
    }

    private fun drop(level: ServerLevel, data: GreatChainNativeData, id: Long) {
        val c = data.chains[id] ?: return
        c.signal?.let { GreatChainSignal.sendDark(level, c.signalKeys, it) }
        closeRepin(c.repinA)
        closeRepin(c.repinB)
        data.remove(id)
        c.anchorA?.let { GreatChainSignal.settleAnchor(level, it.pos) }
        c.anchorB?.let { GreatChainSignal.settleAnchor(level, it.pos) }
    }

    /** Kg of native chain links that hang on ship [shipId]. Server thread. */
    fun hangingLoad(level: ServerLevel, shipId: Long): Double {
        val data = level.greatChainNative
        if (data.loadDirty) data.rebuildLoads()
        return data.shipLoad.get(shipId)
    }

    /** True when a native chain hangs on the anchor at [pos]. */
    fun holdsAnchor(level: ServerLevel, pos: BlockPos): Boolean =
        level.greatChainNative.chains.values.any { it.anchorA?.pos == pos || it.anchorB?.pos == pos }

    /** The strongest delivery of the native chains to the anchor at [pos]. */
    fun deliveredAt(level: ServerLevel, pos: BlockPos): Int {
        var power = 0
        for (c in level.greatChainNative.chains.values) {
            val line = c.signal ?: continue
            if (c.anchorA?.pos == pos) power = maxOf(power, line.arrivingAtA)
            if (c.anchorB?.pos == pos) power = maxOf(power, line.arrivingAtB)
        }
        return power
    }
}
