package org.shipwrights.enderkinesis.body

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.PlayerEvent
import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.util.Mth
import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.block.stapleFrame
import org.shipwrights.enderkinesis.dimension.bodyKillY
import org.shipwrights.enderkinesis.dimension.isBelowKillPlane
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.util.RestoredBodies
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.shipwrights.enderkinesis.util.staticDebug // STATIC-DEBUG: strip
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.VsBodyCreateData
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.vsCore
import java.util.Queue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Great Chains: each link is a standalone VS body that hangs on its neighbours and on the anchor staples by contact.
 * Distance joints with slack only stop a blow-up; they act when two links are further apart than interlocked links can be.
 * [GreatChainPhysics] makes the joints on the physics thread. A chain record is a run of links
 * with an anchor or a free end at each side; a mined link or a lost anchor replaces the record with its pieces.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object GreatChains {
    private val LOG = LogUtils.getLogger()

    /** The [LinkOutcome.failure] when one of the two anchors is no longer there. */
    const val GONE = "gone"

    /** Each chain is checked once in this many ticks, spread by chain id. */
    private const val CHECK_TICKS = 10L

    // Server thread only.
    private val anchorScratch = Vector3d()

    private class DimChains {
        /** The physics thread reads this map. */
        val chains = ConcurrentHashMap<Long, GreatChainData>()
        /** Replaced records whose joints the physics thread must remove. */
        val retired: Queue<GreatChainData> = ConcurrentLinkedQueue()
        /** Anchor pos (world or shipyard; the two ranges do not meet) to the ids of the chains it holds. */
        val byAnchor = HashMap<Long, LongArrayList>()
        val linkToChain = Long2LongOpenHashMap()
        /** Insertion order keeps each chain's links together for the entity-collision group cull. */
        val linkIds = LongLinkedOpenHashSet()
        val near = OrbNear.Cache()
        /** Ship id to the kg of moving chain and staples that hang on it; rebuilt on read after a change. */
        val shipLoad = Long2DoubleOpenHashMap()
        var loadDirty = false
        /** Links that a unit wake made this tick; the next chain tick rebuilds their records. */
        val restored = ArrayList<HeldLink>()
    }

    // Keyed by VS dimension id. The physics thread reads it through inVsDim and retiredInVsDim.
    private val byDim = ConcurrentHashMap<String, DimChains>()
    private val savedLinks = RestoredBodies(GreatChainLinkHold::class.java)
    private val due = ArrayList<GreatChainData>()

    fun init() {
        savedLinks.init()
        LifecycleEvent.SERVER_LEVEL_LOAD.register { level ->
            byDim[level.dimensionId] = DimChains()
        }
        onServerLevelPostTick { level -> tick(level) }
        GreatChainPhysics.register()
        GreatChainNative.registerMoves()
        GreatChainMining.init()
        GreatChainWatch.init()
        CrepusculightHang.init()
        PlayerEvent.PLAYER_JOIN.register { player -> sendFullList(player) }
        PlayerEvent.CHANGE_DIMENSION.register { player, _, _ -> sendFullList(player) }
        // A respawn into a different dimension is not a CHANGE_DIMENSION event.
        PlayerEvent.PLAYER_RESPAWN.register { player, _ -> sendFullList(player) }
    }

    /** In singleplayer the JVM lives across worlds, and VS2 ids start again in each save. */
    fun clearSession() {
        byDim.clear()
        savedLinks.clear()
        GreatChainMining.clearSession()
        GreatChainWatch.clearSession()
        CrepusculightHang.clearSession()
        GreatChainStaples.clearSession()
        GreatChainLinkJoints.mode = GreatChainLinkMode.CONTACTS
        GreatChainLinkJoints.newChainsNative = true
        GreatChainNative.clearSession()
        GreatChainSignal.clearSession()
    }

    /** Live chain records in all dimensions. Server thread. */
    fun liveCount(): Int = byDim.values.sumOf { dim -> dim.chains.values.count { !it.removed } }

    /** True when no dimension has a chain. For the per-move fast exit; server thread. */
    fun hasNone(): Boolean = byDim.values.all { it.chains.isEmpty() }

    /** Link ids of [level] near a player. Server thread only; the array is shared. */
    fun near(level: ServerLevel): LongArray {
        val dim = byDim[level.dimensionId] ?: return NO_IDS
        return dim.near.get(level, dim.linkIds)
    }

    fun holdsAnchor(level: ServerLevel, pos: BlockPos): Boolean =
        byDim[level.dimensionId]?.byAnchor?.containsKey(pos.asLong()) == true || GreatChainNative.holdsAnchor(level, pos)

    private val NO_CHAINS = emptyList<GreatChainData>()

    /** The live records that join the anchor at [pos] to another anchor. Server thread. */
    fun chainsAt(level: ServerLevel, pos: BlockPos): List<GreatChainData> {
        val dim = byDim[level.dimensionId] ?: return NO_CHAINS
        val ids = dim.byAnchor[pos.asLong()] ?: return NO_CHAINS
        var found: ArrayList<GreatChainData>? = null
        for (i in 0 until ids.size) {
            val data = dim.chains[ids.getLong(i)] ?: continue
            val a = data.anchorA ?: continue
            val b = data.anchorB ?: continue
            if (data.removed || a.pos == b.pos) continue
            (found ?: ArrayList<GreatChainData>(2).also { found = it }).add(data)
        }
        return found ?: NO_CHAINS
    }

    /** The live record that runs between anchors [a] and [b], either way round, or null. Server thread. */
    fun chainBetween(level: ServerLevel, a: GreatChainAnchorRef, b: GreatChainAnchorRef): GreatChainData? {
        val dim = byDim[level.dimensionId] ?: return null
        val ids = dim.byAnchor[a.pos.asLong()] ?: return null
        for (i in 0 until ids.size) {
            val data = dim.chains[ids.getLong(i)] ?: continue
            if ((data.anchorA == a && data.anchorB == b) || (data.anchorA == b && data.anchorB == a)) return data
        }
        return null
    }

    fun isLink(level: ServerLevel, bodyId: Long): Boolean = byDim[level.dimensionId]?.linkIds?.contains(bodyId) == true


    /** The chains of a VS dimension, for the physics thread. */
    internal fun inVsDim(dimId: String): Map<Long, GreatChainData>? = byDim[dimId]?.chains

    internal fun retiredInVsDim(dimId: String): Queue<GreatChainData>? = byDim[dimId]?.retired

    private fun dim(level: ServerLevel): DimChains = byDim.getOrPut(level.dimensionId) { DimChains() }

    /** Kg of moving chain links and staples that hang on ship [shipId]: a chain's share for each anchored end. Server thread. */
    fun hangingLoad(level: ServerLevel, shipId: Long): Double {
        val native = GreatChainNative.hangingLoad(level, shipId)
        val dim = byDim[level.dimensionId] ?: return native
        if (dim.loadDirty) rebuildLoads(dim)
        return dim.shipLoad.get(shipId) + native
    }

    // A frozen or waking chain is static, so it pulls on nothing.
    private fun rebuildLoads(dim: DimChains) {
        dim.loadDirty = false
        dim.shipLoad.clear()
        for (data in dim.chains.values) {
            if (data.frozen || !data.active) continue
            dim.shipLoad.addChainShare(data.linkIds.size, GREAT_CHAIN_LINK_MASS, data.anchorA, data.anchorB)
        }
        for ((key, ids) in dim.byAnchor) {
            val data = dim.chains[ids.getLong(0)] ?: continue
            if (!data.active) continue
            val anchor = if (data.anchorA?.pos?.asLong() == key) data.anchorA else data.anchorB
            if (anchor != null && anchor.shipId != NO_SHIP) dim.shipLoad.addTo(anchor.shipId, GREAT_CHAIN_STAPLE_MASS)
        }
    }

    private fun sendFullList(player: ServerPlayer) {
        val ids = byDim[player.serverLevel().dimensionId]?.linkIds?.toLongArray() ?: NO_IDS
        GreatChainNetwork.sendFullList(player, ids)
        GreatChainWatch.restart(player)
    }

    private fun tick(level: ServerLevel) {
        indexBodies(level)
        GreatChainNative.tick(level)
        GreatChainWatch.tick(level)
        GreatChainSignal.tick(level)
        val dim = byDim[level.dimensionId] ?: return
        if (dim.restored.isNotEmpty()) rebuildRestored(level, dim)
        val phase = level.gameTime % CHECK_TICKS
        if (phase == 0L) GreatChainStaples.sweep(level) { dim.byAnchor.containsKey(it) }
        if (dim.chains.isEmpty()) return
        // A review can replace records, so the due chains are copied first.
        due.clear()
        for (data in dim.chains.values) if (Math.floorMod(data.chainId, CHECK_TICKS) == phase) due.add(data)
        for (data in due) if (!data.removed) review(level, data)
        due.clear()
    }

    /**
     * VS2 saves each link's [GreatChainLinkHold] with its body, so the body list is the chain index. Each unbroken
     * run of a saved chain's links becomes a record; only a run that reaches a saved end keeps that end's anchor.
     */
    private fun indexBodies(level: ServerLevel) {
        val arrived = savedLinks.take(level)
        if (arrived.isEmpty()) return
        val links = ArrayList<HeldLink>()
        for (body in arrived) {
            val hold = body.getAttachment(GreatChainLinkHold::class.java) ?: continue
            // A rigid end link of the first native test is not part of any chain now.
            if (!GreatChainLinkHold.isReadable(hold) || hold.unitKey.startsWith(GREAT_CHAIN_NATIVE_UNIT_PREFIX)) {
                level.deleteBodyWhenLanded(body.id)
                continue
            }
            links.add(HeldLink(body.id, hold))
        }
        val bodies = level.shipObjectWorld.loadedBodies
        val pieces = chainPiecesOf(links)
        for (piece in pieces) {
            // The links stay static until the review finds the whole chain loaded and in the physics world.
            for (id in piece.ids) {
                val link = bodies.getById(id) ?: continue
                staticDebug("GreatChains.afterLoad link", id, true, level, link.dimension) // STATIC-DEBUG: strip
                link.isStatic = true
            }
            addPiece(level, piece.ids, piece.anchorA, piece.anchorB, frozen = true, piece.unitKey)
        }
        LOG.info("Great Chains in {} after load: {} records from {} link bodies", level.dimensionId, pieces.size, links.size)
        for (player in level.players()) sendFullList(player)
    }

    /** The links of a unit wake, as one batch: the wake restores every link of a unit in one call. */
    private fun rebuildRestored(level: ServerLevel, dim: DimChains) {
        val pieces = chainPiecesOf(dim.restored)
        // One line for each wake batch, not for each link.
        LOG.info("Great Chains in {}: {} records rebuilt from {} woken links", level.dimensionId, pieces.size, dim.restored.size)
        dim.restored.clear()
        for (piece in pieces) {
            val data = addPiece(level, piece.ids, piece.anchorA, piece.anchorB, frozen = true, piece.unitKey)
            GreatChainNetwork.broadcastAdded(level, data.linkIds)
        }
    }

    /** A unit wake: one static link at its stored WORLD pose, held until [rebuildRestored]. */
    internal fun restoreLink(level: ServerLevel, centre: Vector3dc, rotation: Quaterniondc, hold: GreatChainLinkHold): Long? {
        val id = createLinkBody(level, centre, rotation) ?: return null
        level.shipObjectWorld.loadedBodies.getById(id)?.setAttachment(hold)
        dim(level).restored.add(HeldLink(id, hold))
        return id
    }

    /** A unit store: the link's record goes at once; the store deletes every link of the unit in the same tick. */
    internal fun forgetLink(level: ServerLevel, linkId: Long) {
        val dim = byDim[level.dimensionId] ?: return
        dim.restored.removeIf { it.bodyId == linkId }
        if (!dim.linkToChain.containsKey(linkId)) return
        val data = dim.chains[dim.linkToChain.get(linkId)] ?: return
        retire(level, data)
        GreatChainNetwork.broadcastRemoved(level, data.linkIds)
    }

    /** The hold of a live or wake-pending link, from the index: a stored body type has no attachments. */
    internal fun holdOf(level: ServerLevel, linkId: Long): GreatChainLinkHold? {
        val dim = byDim[level.dimensionId] ?: return null
        for (i in dim.restored.indices) if (dim.restored[i].bodyId == linkId) return dim.restored[i].hold
        if (!dim.linkToChain.containsKey(linkId)) return null
        val data = dim.chains[dim.linkToChain.get(linkId)] ?: return null
        val index = data.linkIds.indexOf(linkId)
        if (index < 0) return null
        return GreatChainLinkHold(data.chainId, index, data.linkIds.size, data.anchorA, data.anchorB, data.unitKey)
    }

    internal fun isLinkReady(level: ServerLevel, linkId: Long): Boolean {
        val dim = byDim[level.dimensionId] ?: return false
        if (!dim.linkToChain.containsKey(linkId)) return false
        val data = dim.chains[dim.linkToChain.get(linkId)] ?: return false
        return data.wantJoints && data.physicsReady
    }

    /** Registers a record for [ids] (all loaded) and writes its holds. */
    private fun addPiece(
        level: ServerLevel, ids: LongArray, a: GreatChainAnchorRef?, b: GreatChainAnchorRef?, frozen: Boolean, unitKey: String,
    ): GreatChainData {
        // An unloaded link keeps its old hold; the next load splits by those holds, and a gone anchor frees its end again.
        val loaded = level.shipObjectWorld.loadedBodies
        for (i in ids.indices) loaded.getById(ids[i])?.setAttachment(GreatChainLinkHold(ids[0], i, ids.size, a, b, unitKey))
        val data = GreatChainData(ids[0], ids, a, b, frozen, unitKey)
        register(level, data)
        return data
    }

    private fun register(level: ServerLevel, data: GreatChainData) {
        val dim = dim(level)
        dim.chains[data.chainId] = data
        for (anchor in arrayOf(data.anchorA, data.anchorB)) {
            if (anchor != null) dim.byAnchor.getOrPut(anchor.pos.asLong()) { LongArrayList() }.add(data.chainId)
        }
        for (id in data.linkIds) {
            dim.linkIds.add(id)
            dim.linkToChain.put(id, data.chainId)
        }
        dim.near.invalidate()
        dim.loadDirty = true
        GreatChainSignal.refreshChain(level, data)
        val units = level.bodyUnits
        for (id in data.linkIds) units.join(data.unitKey, id, GreatChainLinkCodec)
        for (anchor in arrayOf(data.anchorA, data.anchorB)) {
            if (anchor != null && anchor.shipId == NO_SHIP) units.anchor(data.unitKey, anchor.pos)
        }
    }

    /** Takes the record out; the physics thread removes its joints. */
    private fun retire(level: ServerLevel, data: GreatChainData) {
        val dim = byDim[level.dimensionId] ?: return
        data.removed = true
        if (dim.chains[data.chainId] === data) dim.chains.remove(data.chainId)
        dim.retired.add(data)
        for (anchor in arrayOf(data.anchorA, data.anchorB)) {
            if (anchor == null) continue
            val key = anchor.pos.asLong()
            val list = dim.byAnchor[key] ?: continue
            list.rem(data.chainId)
            if (list.isEmpty()) dim.byAnchor.remove(key)
            if (anchor.shipId == NO_SHIP && !anchorUsedInUnit(dim, list, data.unitKey)) level.bodyUnits.unanchor(data.unitKey, anchor.pos)
        }
        for (id in data.linkIds) {
            dim.linkIds.remove(id)
            dim.linkToChain.remove(id)
        }
        dim.near.invalidate()
        dim.loadDirty = true
        GreatChainSignal.retired(level, data)
    }

    private fun anchorUsedInUnit(dim: DimChains, chainIds: LongArrayList, unitKey: String): Boolean {
        for (i in 0 until chainIds.size) if (dim.chains[chainIds.getLong(i)]?.unitKey == unitKey) return true
        return false
    }

    /**
     * Replaces [old] with a record for each run of its links that [keep] takes. The end anchors are [a] and [b];
     * a run that does not reach an end of [old] has a free end there.
     */
    private fun replace(level: ServerLevel, old: GreatChainData, a: GreatChainAnchorRef?, b: GreatChainAnchorRef?, keep: (Long) -> Boolean) {
        retire(level, old)
        val n = old.linkIds.size
        // Kept links stay unit members: a leave and a join would lose their held state.
        val units = level.bodyUnits
        for (id in old.linkIds) if (!keep(id)) units.leave(id)
        forEachRun(n, { keep(old.linkIds[it]) }) { from, to ->
            val ids = old.linkIds.copyOfRange(from, to)
            addPiece(level, ids, a.takeIf { from == 0 }, b.takeIf { to == n }, old.frozen, old.unitKey)
        }
    }

    private enum class Readiness { READY, WAITING, GONE }

    /**
     * The links run only while every link, both anchors and the terrain under the links are loaded. While the unit is
     * WAKING, BodyUnits alone sets the links' static flag; the review only makes the staples and joints ready for the wake.
     */
    private fun review(level: ServerLevel, data: GreatChainData) {
        val world = level.shipObjectWorld
        val killY = level.bodyKillY()
        val readyA = anchorReadiness(level, data.anchorA, killY)
        val readyB = anchorReadiness(level, data.anchorB, killY)
        var lost = false
        var fallen = false
        var waiting = readyA == Readiness.WAITING || readyB == Readiness.WAITING
        for (id in data.linkIds) {
            val body = world.loadedBodies.getById(id)
            if (body == null) {
                if (world.allBodies.getById(id) == null) lost = true else waiting = true
                continue
            }
            val p = body.kinematics.position
            if (isBelowKillPlane(p.y(), killY)) fallen = true
            if (!level.hasChunk(Mth.floor(p.x()) shr 4, Mth.floor(p.z()) shr 4)) waiting = true
        }
        if (fallen) {
            dropFallen(level, data, killY)
            return
        }
        // A lost anchor leaves its end hanging free; the links never turn to items.
        if (lost || readyA == Readiness.GONE || readyB == Readiness.GONE) {
            val a = data.anchorA.takeIf { readyA != Readiness.GONE }
            val b = data.anchorB.takeIf { readyB != Readiness.GONE }
            replace(level, data, a, b) { world.allBodies.getById(it) != null }
            return
        }
        val state = level.bodyUnits.stateOf(data.unitKey)
        val active = state == null || state == UnitState.ACTIVE
        if (data.active != active) {
            data.active = active
            byDim[level.dimensionId]?.loadDirty = true
        }
        if (waiting) {
            data.wantJoints = false
            if (active) setFrozen(level, data, true)
            return
        }
        // Heals an anchor that kept stale power while its far end was unloaded.
        GreatChainSignal.refreshChain(level, data)
        data.anchorA?.let { GreatChainStaples.ensure(level, it) }
        data.anchorB?.let { GreatChainStaples.ensure(level, it) }
        if (data.hooks == null) data.hooks = GreatChainHooks(hook(level, data.anchorA), hook(level, data.anchorB))
        data.wantJoints = true
        // A link that moves before its staple is in the physics world falls out of the staple.
        if (active && data.inPhysics) setFrozen(level, data, false)
    }

    /** A free end is always ready. */
    private fun anchorReadiness(level: ServerLevel, ref: GreatChainAnchorRef?, killY: Double): Readiness {
        if (ref == null) return Readiness.READY
        if (ref.shipId != NO_SHIP) {
            val ship = level.shipObjectWorld.loadedShips.getById(ref.shipId)
                ?: return if (level.shipObjectWorld.allShips.getById(ref.shipId) != null) Readiness.WAITING else Readiness.GONE
            // A staple under the kill plane lets go like a lost anchor; the sweep then deletes the staple body.
            val p = ship.transform.shipToWorld.transformPosition(anchorScratch.set(ref.pos.x + 0.5, ref.pos.y + 0.5, ref.pos.z + 0.5))
            if (isBelowKillPlane(p.y, killY)) return Readiness.GONE
        }
        if (!level.hasChunk(ref.pos.x shr 4, ref.pos.z shr 4)) return Readiness.WAITING
        return if (level.getBlockState(ref.pos).`is`(EKBlocks.GREAT_CHAIN_ANCHOR.get())) Readiness.READY else Readiness.GONE
    }

    /** The anchor is a loaded anchor block when this runs. The hook is in its block's frame: world or shipyard. */
    private fun hook(level: ServerLevel, ref: GreatChainAnchorRef?): GreatChainHook? {
        if (ref == null) return null
        val hook = Vector3d(stapleFrame(ref.pos, level.getBlockState(ref.pos)).hook)
        return GreatChainHook(ref.shipId.takeIf { it != NO_SHIP }, hook)
    }

    /** Sets each link that differs, as a unit release gives back the flag that the links had at the hold. */
    private fun setFrozen(level: ServerLevel, data: GreatChainData, frozen: Boolean) {
        if (data.frozen != frozen) {
            data.frozen = frozen
            byDim[level.dimensionId]?.loadDirty = true
        }
        val bodies = level.shipObjectWorld.loadedBodies
        for (id in data.linkIds) {
            val body = bodies.getById(id) ?: continue
            if (body.isStatic != frozen) {
                staticDebug("GreatChains.setFrozen link", id, frozen, level, body.dimension) // STATIC-DEBUG: strip
                body.isStatic = frozen
            }
        }
    }

    /** Removes one link body. The pieces on each side stay physical; the joints across the gap go. */
    fun removeLink(level: ServerLevel, linkId: Long) {
        val dim = byDim[level.dimensionId] ?: return
        if (!dim.linkToChain.containsKey(linkId)) return
        val data = dim.chains[dim.linkToChain.get(linkId)] ?: return
        removeLinks(level, data, longArrayOf(linkId))
    }

    /** Removes [gone] link bodies of [data]; the pieces between them stay physical. No items. */
    private fun removeLinks(level: ServerLevel, data: GreatChainData, gone: LongArray) {
        for (id in gone) {
            level.bodyUnits.leave(id)
            level.deleteBodyWhenLanded(id)
        }
        replace(level, data, data.anchorA, data.anchorB) { id -> gone.none { it == id } }
        GreatChainNetwork.broadcastRemoved(level, gone)
    }

    /** Links under the kill plane leave the game the way a mined link does, without a drop. */
    private fun dropFallen(level: ServerLevel, data: GreatChainData, killY: Double) {
        val bodies = level.shipObjectWorld.loadedBodies
        val gone = LongArrayList()
        for (id in data.linkIds) {
            val y = bodies.getById(id)?.kinematics?.position?.y() ?: continue
            if (isBelowKillPlane(y, killY)) gone.add(id)
        }
        if (gone.isEmpty) return
        LOG.info("Great Chain {}: {} links fell under the Ygann kill plane", data.chainId, gone.size)
        removeLinks(level, data, gone.toLongArray())
    }

    /** Every chain that the anchor at [pos] holds lets go of it; that end hangs free. */
    fun onAnchorRemoved(level: ServerLevel, pos: BlockPos) {
        GreatChainNative.onAnchorRemoved(level, pos)
        val dim = byDim[level.dimensionId] ?: return
        val key = pos.asLong()
        val ids = dim.byAnchor[key]?.toLongArray() ?: return
        for (id in ids) {
            val data = dim.chains[id] ?: continue
            replace(level, data, data.anchorA.takeIf { it?.pos != pos }, data.anchorB.takeIf { it?.pos != pos }) { true }
        }
    }

    /** The result of a link use: [cost] items to take, or a [failure] for the log, with an [error] when the player gets a thought. */
    class LinkOutcome(val cost: Int, val failure: String? = null, val error: Component? = null)

    /**
     * Links the anchors at [a] and [b] with a new chain when [available] items pay for it. An anchor may hold any number
     * of chains. The chain is at least [slack] times the straight hook-to-hook length; with [hang] it starts at rest.
     */
    fun link(level: ServerLevel, a: BlockPos, b: BlockPos, available: Int, slack: Double = 1.0, hang: Boolean = false): LinkOutcome {
        val stateA = level.getBlockState(a)
        val stateB = level.getBlockState(b)
        val anchor = EKBlocks.GREAT_CHAIN_ANCHOR.get()
        if (!stateA.`is`(anchor) || !stateB.`is`(anchor)) return failed(GONE)
        if (a == b) return LinkOutcome(0, "same")
        val shipA = level.getShipManagingPos(a)
        val shipB = level.getShipManagingPos(b)
        val frameA = stapleFrame(a, stateA).inWorld(shipA)
        val frameB = stapleFrame(b, stateB).inWorld(shipB)
        // A NaN ship transform would trip the require in greatChainLeastLinks and crash the server thread.
        if (!frameA.hook.distance(frameB.hook).isFinite()) return LinkOutcome(0, "failed")
        // A rest catenary that sags through rock (a deck edge under its anchor) falls back to the plain lay.
        val hung = if (hang && GreatChainLinkJoints.newChainsNative) {
            planHangingGreatChain(frameA, frameB, slack) { clearOfWorld(level, it) } as? ChainPlanResult.Made
        } else {
            null
        }
        val plan = hung ?: planGreatChain(frameA, frameB, slack) { clearOfWorld(level, it) }
        val made = when (plan) {
            is ChainPlanResult.Failed -> return failed(plan.reason.name.lowercase())
            is ChainPlanResult.Made -> plan
        }
        val cost = greatChainCost(made.count)
        if (available < cost) return failed("needs")
        val refA = GreatChainAnchorRef(shipA?.id ?: NO_SHIP, a.immutable())
        val refB = GreatChainAnchorRef(shipB?.id ?: NO_SHIP, b.immutable())
        if (GreatChainLinkJoints.newChainsNative) {
            return if (GreatChainNative.createFromPlan(level, made, refA, refB, hang = hung != null)) LinkOutcome(cost) else LinkOutcome(0, "failed")
        }
        val ids = createBodies(level, made) ?: return LinkOutcome(0, "failed")
        // A chain on one of our fragment ships loads with that ship's cluster.
        val units = level.bodyUnits
        val unitKey = shipA?.let { units.unitOfShip(it.id) } ?: shipB?.let { units.unitOfShip(it.id) } ?: chainUnitKey(refA, refB)
        val data = addPiece(level, ids, refA, refB, frozen = true, unitKey)
        GreatChainNetwork.broadcastAdded(level, data.linkIds)
        review(level, data)
        return LinkOutcome(cost)
    }

    private fun failed(key: String) = LinkOutcome(0, key, Component.translatable("item.enderkinesis.great_chain.$key"))

    private fun StapleFrame.inWorld(ship: Ship?): StapleFrame {
        if (ship == null) return this
        val t = ship.transform
        val rot = t.shipToWorldRotation
        return StapleFrame(
            t.shipToWorld.transformPosition(hook, Vector3d()),
            rot.transform(out, Vector3d()), rot.transform(across, Vector3d()), rot.transform(normal, Vector3d()),
        )
    }

    /** New links start static; the review lets them move once they and their staples are in the physics world. */
    private fun createBodies(level: ServerLevel, plan: ChainPlanResult.Made): LongArray? {
        val ids = LongArray(plan.count)
        for (i in 0 until plan.count) {
            val id = createLinkBody(level, plan.centres[i], plan.rotations[i])
            if (id == null) {
                for (j in 0 until i) level.deleteBodyWhenLanded(ids[j])
                return null
            }
            ids[i] = id
        }
        return ids
    }

    /** One static link body, or null when VS2 refuses it or does not load it. */
    private fun createLinkBody(level: ServerLevel, centre: Vector3dc, rotation: Quaterniondc): Long? {
        val shipWorld = level.shipObjectWorld
        val id = try {
            shipWorld.createBody(
                VsBodyCreateData(
                    dimensionId = level.dimensionId,
                    inertiaData = vsCore.newShipInertiaData(Vector3d(), GREAT_CHAIN_LINK_MASS, Matrix3d(GREAT_CHAIN_LINK.inertia)),
                    kinematics = vsCore.newBodyKinematics(
                        Vector3d(), Vector3d(), Vector3d(centre), Quaterniond(rotation), Vector3d(1.0), Vector3d(),
                    ),
                    collisionShape = greatChainLinkShape,
                    isStatic = true,
                    collisionMask = -1,
                    staticFrictionCoefficient = LINK_STATIC_FRICTION,
                    dynamicFrictionCoefficient = LINK_DYNAMIC_FRICTION,
                    restitutionCoefficient = LINK_RESTITUTION,
                ),
            ).id
        } catch (t: Throwable) {
            LOG.warn("Great Chain link body creation failed at {}", centre, t)
            return null
        }
        // A failed lay deletes its links at once; the mark holds that delete until physics has them.
        level.markBodyCreated(id)
        if (shipWorld.loadedBodies.getById(id) == null) {
            LOG.warn("Great Chain link body {} is not loaded after creation", id)
            level.deleteBodyWhenLanded(id)
            return null
        }
        staticDebug("GreatChains.createBody link", id, true, level, null) // STATIC-DEBUG: strip
        return id
    }

    /** Low bounce and firm grip, so interlocked links settle instead of rattling. */
    internal const val LINK_STATIC_FRICTION = 0.6
    internal const val LINK_DYNAMIC_FRICTION = 0.5
    private const val LINK_RESTITUTION = 0.0

    /**
     * No planned link may meet a block shape (world or ship) or a link of another chain, as two chains on one anchor
     * share its staple. Contacts stay on, so physics would push an overlap apart and unthread the links.
     */
    private fun clearOfWorld(level: ServerLevel, plan: ChainPlanResult.Made): Boolean {
        val bodies = level.shipObjectWorld.allBodies
        val others = dim(level).linkIds
        for (i in 0 until plan.count) {
            val turn = Matrix3d().set(plan.rotations[i])
            if (!GreatChainPlacement.clearOfBlocks(level, plan.centres[i], turn, GREAT_CHAIN_PLACE_SHRINK)) return false
            for (other in others) {
                val kin = bodies.getById(other)?.kinematics ?: continue
                if (linksOverlap(plan.centres[i], plan.rotations[i], kin.position, kin.rotation)) return false
            }
        }
        return true
    }

    private val NO_IDS = LongArray(0)
}
