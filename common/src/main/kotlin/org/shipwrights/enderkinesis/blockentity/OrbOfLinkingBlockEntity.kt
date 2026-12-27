package org.shipwrights.enderkinesis.blockentity

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtUtils
import net.minecraft.nbt.Tag
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.item.ItemMoverTomeOrbBehavior
import org.shipwrights.enderkinesis.block.OrbOfLinkingBlock
import org.shipwrights.enderkinesis.block.OrbOfLinkingSounds
import org.shipwrights.enderkinesis.block.OrbRole
import org.shipwrights.enderkinesis.item.TomeOrbBehavior
import org.shipwrights.enderkinesis.item.TomeOrbBehaviors
import org.shipwrights.enderkinesis.registry.EKBlockEntities
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.teleport.DimensionJump
import org.shipwrights.enderkinesis.teleport.DimensionJumpListener
import org.shipwrights.enderkinesis.util.ShipBlockMove
import org.shipwrights.enderkinesis.util.ShipMoveListener
import org.shipwrights.enderkinesis.util.SavedJoints
import org.shipwrights.enderkinesis.util.retireJoint
import org.valkyrienskies.core.internal.joints.VSJoint
import org.valkyrienskies.core.internal.joints.VSJointPose
import org.valkyrienskies.mod.common.ValkyrienSkiesMod
import org.valkyrienskies.mod.common.executeOrSchedule
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.isBlockInShipyard
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Block-entity backing an [OrbOfLinkingBlock]. The orb is a **generic substrate** for the
 * whole tome suite: it stores zero or more links per tome, in either direction. An orb can
 * simultaneously be a SEND in one tome's network (e.g. Signal) and a RECEIVE in another
 * (e.g. Binding); within a single tome's network it can have multiple senders (multi-input
 * receiver) and/or multiple receivers (broadcast send).
 *
 * State is split into two maps keyed by [LinkKey] (tomeKind + peer position):
 *  - [outgoing] — pairs where THIS orb is the SEND end.
 *  - [incoming] — pairs where THIS orb is the RECEIVE end.
 *
 * Each [LinkData] carries the runtime joint id (for joint tomes like Binding/Chaining) and a
 * persistent metadata stash (for things like Chaining's locked rope length). Every mutator
 * keeps the two sides symmetric: adding an outgoing link on A automatically writes the mirror
 * incoming entry on B, and removing fires the symmetric drop plus the tome behavior's
 * `onUnlinking` hook.
 *
 * Signal-specific propagation lives in [org.shipwrights.enderkinesis.item.SignalTomeOrbBehavior]
 * — the BE just holds the tome-agnostic link bookkeeping plus an `inputSignal` cache the
 * Signal behavior populates (kept on the BE since the block's `neighborChanged` reads it).
 */
class OrbOfLinkingBlockEntity(pos: BlockPos, state: BlockState) :
    BlockEntity(EKBlockEntities.ORB_OF_LINKING.get(), pos, state), ShipMoveListener {

    /** All links where this orb sends to a peer. Iteration order is insertion order so the
     *  client beam renderer is stable across ticks. */
    private val outgoing: MutableMap<LinkKey, LinkData> = LinkedHashMap()
    /** All links where this orb receives from a peer. */
    private val incoming: MutableMap<LinkKey, LinkData> = LinkedHashMap()

    /** Ulder Beam Anchors that bend this orb's beams. Each one lists this orb in its bound orbs. */
    private val anchors: MutableList<BlockPos> = ArrayList()

    /** Signal-tome scratch — strongest neighbour redstone signal last sampled. Lives on the
     *  BE rather than per-link metadata because `neighborChanged` is BE-scoped, not link-
     *  scoped. Only [org.shipwrights.enderkinesis.item.SignalTomeOrbBehavior] writes it. */
    var inputSignal: Int = 0

    /** Per-orb item filter — set by [org.shipwrights.enderkinesis.item.TomeOfFilteringItem]
     *  via the right-click-with-offhand-item gesture. Empty = no filter (orb accepts /
     *  pulls any item). Currently consulted by the item-mover tomes (Transportation,
     *  Vacuum) on both the SEND side (only pull items matching the filter) and the RECEIVE
     *  side (only accept items matching the filter); other tomes ignore it. Stored as a
     *  1-count [ItemStack] so the held NBT (for filter strictness if extended later) is
     *  preserved without representing a stack quantity. */
    var filter: ItemStack = ItemStack.EMPTY
        private set

    /** Per-orb enchanted book — set by right-clicking the orb with an enchanted book in
     *  hand. Consulted by [org.shipwrights.enderkinesis.item.DisintegrationTomeOrbBehavior]
     *  for damage / mining / drop modifiers; other tomes ignore it. Storage is a single-
     *  count [ItemStack] so the book's enchantments (the whole point) are preserved. */
    var book: ItemStack = ItemStack.EMPTY
        private set

    /** True until the first server tick after load, after which it stays false. Drives the
     *  one-shot `onLoad` notification each tome behavior gets so it can refresh state that
     *  may have gone stale during chunk unload (Signal re-samples + propagates; joint tomes
     *  ignore it since their own tick already rebuilds). */
    private var pendingChunkLoadTick: Boolean = true

    /** The active-face direction — points from this orb toward its support block. Tomes that
     *  interface with the outside world (Signal, Transportation) read/write only on this
     *  side. Mirrors [OrbOfLinkingBlock.FACING]. */
    val facing: Direction get() = blockState.getValue(OrbOfLinkingBlock.FACING)

    /** Redstone signal arriving on the orb's active face — what tomes like Signal, Pulling,
     *  Pushing, Hinging treat as their "input strength."
     *
     *  Two paths combined, mirroring how vanilla redstone wires read through a conductor:
     *   - **Direct emission from the support itself** — if the support block at FACING is a
     *     redstone source (lever, button, redstone block, etc.) [Level.getSignal] returns
     *     its emitted level. (`level.getSignal` does *not* aggregate the support's incoming
     *     signals, despite the legacy comment claiming it did — that was the bug.)
     *   - **Conductor walk** — when the support is a redstone conductor (plain stone, wool,
     *     etc.), a lever or wire on any of its *other* faces strongly powers the support
     *     and that arrives at us only by visiting the support's other neighbours. The orb
     *     side is skipped so the orb's own POWER (set by Signal RECEIVE / etc.) can't feed
     *     back into its own input. */
    fun readActiveFaceSignal(level: ServerLevel): Int {
        val supportPos = blockPos.relative(facing)
        val supportState = level.getBlockState(supportPos)
        var best = level.getSignal(supportPos, facing)
        if (best >= 15) return 15
        if (supportState.isRedstoneConductor(level, supportPos)) {
            val orbDir = facing.opposite               // direction from support back to this orb
            for (dir in net.minecraft.core.Direction.entries) {
                if (dir == orbDir) continue
                val s = level.getSignal(supportPos.relative(dir), dir)
                if (s > best) best = s
                if (best >= 15) return 15
            }
        }
        return best
    }

    /** Game time of the last send, arrive and suck sound, by [TRANSFER_SEND] etc. Not saved. */
    private val lastTransferSound = LongArray(TRANSFER_SOUND_KINDS) { Long.MIN_VALUE }

    /** True at most once each [TRANSFER_SOUND_TICKS] for each [kind]. */
    fun transferSoundReady(kind: Int, gameTime: Long): Boolean {
        if (gameTime - lastTransferSound[kind] < TRANSFER_SOUND_TICKS) return false
        lastTransferSound[kind] = gameTime
        return true
    }

    /** Client side. Set by [EVENT_GRIND] from the Disintegration sender. */
    var grinding: Boolean = false
        private set

    override fun triggerEvent(id: Int, param: Int): Boolean {
        if (id != EVENT_GRIND) return super.triggerEvent(id, param)
        grinding = param != 0
        return true
    }

    /** Per-tome scratchpad — lazily populated via [TomeOrbBehavior.createState]. Transient,
     *  not persisted. Used by behaviors that need per-orb state outside the per-link maps
     *  (e.g. Transportation's round-robin cursor + in-flight delivery list). */
    private val tomeStates: MutableMap<ResourceLocation, Any> = HashMap()

    // --- Read-only views ---------------------------------------------------------------------

    /** All outgoing links keyed by (tomeKind, peerPos). Client uses for beam rendering. */
    fun allOutgoing(): Map<LinkKey, LinkData> = outgoing

    /** All incoming links keyed by (tomeKind, peerPos). Mirrors [allOutgoing] for the receive
     *  side so the client beam renderer can draw beams from RECEIVE orbs whose SEND end is
     *  in an unloaded chunk — without this, the beam disappears the moment the send drifts
     *  out of view distance. */
    fun allIncoming(): Map<LinkKey, LinkData> = incoming

    fun beamAnchors(): List<BlockPos> = anchors

    /** False when the orb already has [MAX_ANCHORS] anchors. Call through [UlderBeamAnchorBlockEntity.claim]. */
    fun addAnchor(level: ServerLevel, pos: BlockPos): Boolean {
        if (pos in anchors) return true
        if (anchors.size >= MAX_ANCHORS) {
            // An anchor that went while unloaded, or with a stale owner, stays in the list.
            anchors.removeIf {
                level.isLoaded(it) && UlderBeamAnchorBlockEntity.loadedAt(level, it)?.boundOrbs()?.contains(blockPos) != true
            }
            if (anchors.size >= MAX_ANCHORS) return false
        }
        anchors.add(pos)
        sync()
        return true
    }

    fun removeAnchor(pos: BlockPos) {
        if (anchors.remove(pos)) sync()
    }

    // The tome behaviours read these lists on each tick. They are built again only after a
    // change of the link maps; each change site calls [linksChanged].
    private var outgoingPeersByTome: Map<ResourceLocation, List<BlockPos>>? = null
    private var incomingPeersByTome: Map<ResourceLocation, List<BlockPos>>? = null

    private fun linksChanged() {
        outgoingPeersByTome = null
        incomingPeersByTome = null
    }

    private fun peersByTome(links: Map<LinkKey, LinkData>): Map<ResourceLocation, List<BlockPos>> {
        val out = LinkedHashMap<ResourceLocation, MutableList<BlockPos>>()
        for (key in links.keys) out.getOrPut(key.tomeKind) { ArrayList() }.add(key.peerPos)
        return out
    }

    /** Receiver positions for [tomeKind]. Do not change the list. */
    fun outgoingPeers(tomeKind: ResourceLocation): List<BlockPos> =
        (outgoingPeersByTome ?: peersByTome(outgoing).also { outgoingPeersByTome = it })[tomeKind] ?: emptyList()

    /** Sender positions for [tomeKind]. Do not change the list. */
    fun incomingPeers(tomeKind: ResourceLocation): List<BlockPos> =
        (incomingPeersByTome ?: peersByTome(incoming).also { incomingPeersByTome = it })[tomeKind] ?: emptyList()

    /** Distinct tome kinds that have this orb as a SEND. Used by the block's `neighborChanged`
     *  to fire `onNeighborChanged` once per affected tome. */
    fun outgoingTomes(): Set<ResourceLocation> =
        (outgoingPeersByTome ?: peersByTome(outgoing).also { outgoingPeersByTome = it }).keys

    /** Whether a specific outgoing link exists (used by tomes' toggle-off gesture). */
    fun hasOutgoingLink(tomeKind: ResourceLocation, receiverPos: BlockPos): Boolean =
        outgoing.containsKey(LinkKey(tomeKind, receiverPos))

    /** True if this orb currently has any outgoing links and no incoming. Locked into the
     *  "sender" direction across every tome it participates in until all its outgoing links
     *  are dropped. */
    fun isPureSend(): Boolean = outgoing.isNotEmpty() && incoming.isEmpty()

    /** True if this orb currently has any incoming links and no outgoing. Locked into the
     *  "receiver" direction across every tome until all its incoming links are dropped. */
    fun isPureReceive(): Boolean = incoming.isNotEmpty() && outgoing.isEmpty()

    // --- Mutators ----------------------------------------------------------------------------

    /** Add a SEND→RECEIVE link from this orb to [receiverPos] for [tomeKind]. Writes both the
     *  outgoing entry on this BE and the mirror incoming entry on the peer; fires
     *  `behavior.onLinked` after both ends are in place. Returns false if the link already
     *  existed or the peer's BE is missing. */
    fun addOutgoingLink(level: ServerLevel, tomeKind: ResourceLocation, receiverPos: BlockPos): Boolean {
        if (receiverPos == blockPos) return false           // self-loops are nonsense
        val key = LinkKey(tomeKind, receiverPos)
        if (outgoing.containsKey(key)) return false
        val peer = level.getBlockEntity(receiverPos) as? OrbOfLinkingBlockEntity ?: return false
        // Direction-commitment rule: a pure-receive orb can never become a sender, and a
        // pure-send orb can never become a receiver. The tome's gesture flow filters these
        // up-front for a better message; this is a defensive guard for any other caller.
        if (isPureReceive()) return false
        if (peer.isPureSend()) return false
        outgoing[key] = LinkData()
        peer.incoming[LinkKey(tomeKind, blockPos)] = LinkData()
        linksChanged()
        peer.linksChanged()
        sync()
        peer.sync()
        TomeOrbBehaviors.behaviorFor(tomeKind)?.onLinked(level, this, receiverPos)
        return true
    }

    /** Remove the SEND→RECEIVE link from this orb to [receiverPos] for [tomeKind]. Fires
     *  `behavior.onUnlinking` first (so it can tear down joints with the link state still
     *  intact), then clears both ends. Returns false if no such link existed. */
    fun removeOutgoingLink(level: ServerLevel, tomeKind: ResourceLocation, receiverPos: BlockPos): Boolean {
        val key = LinkKey(tomeKind, receiverPos)
        if (!outgoing.containsKey(key)) return false
        TomeOrbBehaviors.behaviorFor(tomeKind)?.onUnlinking(level, this, receiverPos)
        outgoing.remove(key)
        linksChanged()
        val peer = level.getBlockEntity(receiverPos) as? OrbOfLinkingBlockEntity
        if (peer != null) {
            peer.incoming.remove(LinkKey(tomeKind, blockPos))
            peer.linksChanged()
            peer.sync()
            // Symmetric: notify peer's tome behavior that its incoming changed (Signal uses
            // this to recompute its aggregate POWER after losing one sender).
            TomeOrbBehaviors.behaviorFor(tomeKind)?.onIncomingChanged(level, peer)
        }
        sync()
        return true
    }

    /** The runtime drop of a link that drifted past [MAX_LINK_DISTANCE]. The two ends are far apart, so each snaps. */
    fun dropOverDistance(level: ServerLevel, tomeKind: ResourceLocation, receiverPos: BlockPos) {
        if (!removeOutgoingLink(level, tomeKind, receiverPos)) return
        OrbOfLinkingSounds.play(level, blockPos, EKSounds.ORB_OF_LINKING_SNAP)
        OrbOfLinkingSounds.play(level, receiverPos, EKSounds.ORB_OF_LINKING_SNAP)
    }

    /** Drop every link for [tomeKind] through this orb, in either direction. The sneak-click
     *  gesture uses this — "the player wants this tome to leave this orb alone". */
    fun removeAllForTome(level: ServerLevel, tomeKind: ResourceLocation) {
        val outgoingPeers = outgoingPeers(tomeKind)
        for (peer in outgoingPeers) removeOutgoingLink(level, tomeKind, peer)
        val incomingPeers = incomingPeers(tomeKind)
        for (peer in incomingPeers) {
            val sendBe = level.getBlockEntity(peer) as? OrbOfLinkingBlockEntity ?: continue
            sendBe.removeOutgoingLink(level, tomeKind, blockPos)
        }
    }

    /** Block destroyed (or replaced). Clean up every link through this orb across all tomes,
     *  preserving the symmetric onUnlinking notifications. */
    fun onBlockDestroyed(level: ServerLevel) {
        // The player gave this book to the orb; the orb's loot table drops only the orb.
        // A ship move copies the block entity with its book, so nothing drops then.
        if (!book.isEmpty && !org.shipwrights.enderkinesis.util.ShipMoves.isMovingBlocks(level)) {
            net.minecraft.world.level.block.Block.popResource(level, blockPos, book)
            book = ItemStack.EMPTY
        }
        if ((outgoing.isNotEmpty() || incoming.isNotEmpty()) &&
            !org.shipwrights.enderkinesis.util.ShipMoves.isMovingBlocks(level)
        ) {
            OrbOfLinkingSounds.play(level, blockPos, EKSounds.ORB_OF_LINKING_SNAP)
        }
        // The anchors stay as blocks. A ship move copies the list, and the anchors follow.
        if (!org.shipwrights.enderkinesis.util.ShipMoves.isMovingBlocks(level)) {
            for (pos in anchors) (level.getBlockEntity(pos) as? UlderBeamAnchorBlockEntity)?.removeOrb(blockPos)
            anchors.clear()
        }
        val touchedPeers = HashSet<BlockPos>()

        for (key in outgoing.keys.toList()) {
            touchedPeers.add(key.peerPos)
            removeOutgoingLink(level, key.tomeKind, key.peerPos)
        }
        for (key in incoming.keys.toList()) {
            touchedPeers.add(key.peerPos)
            val sendBe = level.getBlockEntity(key.peerPos) as? OrbOfLinkingBlockEntity ?: continue
            sendBe.removeOutgoingLink(level, key.tomeKind, blockPos)
        }

        // Re-broadcast every peer's final state. Each peer was synced once during the
        // inner removeOutgoingLink call, but that packet captured a possibly-intermediate
        // state when the dying orb held multiple links to the same peer (one packet per
        // tome, each with the next tome's link still present). The final sync here
        // captures the actually-final empty state.
        for (peerPos in touchedPeers) {
            val peerBe = level.getBlockEntity(peerPos) as? OrbOfLinkingBlockEntity ?: continue
            peerBe.sync()
        }
    }

    /** A VS2 split or weld moved a peer; its links follow it. Joints were already released
     *  by [releaseJointsBeforeMove], so the tome behaviors rebind them on the new ships. */
    override fun onShipBlocksMoved(level: ServerLevel, move: ShipBlockMove) {
        val outgoingMoved = followMovedPeers(outgoing, move)
        val incomingMoved = followMovedPeers(incoming, move)
        if (outgoingMoved || incomingMoved) linksChanged()
        var anchorsMoved = false
        for (i in anchors.indices) {
            if (!move.contains(anchors[i])) continue
            anchors[i] = move.mapBlock(anchors[i])
            anchorsMoved = true
        }
        if (move.isShift) followShift(move)
        if (outgoingMoved || incomingMoved || anchorsMoved) sync()
    }

    /** A split releases the joints and clears their bodies; a shift keeps both, so the saved poses and flights must follow. */
    private fun followShift(move: ShipBlockMove) {
        for (data in outgoing.values) SavedJoints.followShift(data.metadata, move)
        for (state in tomeStates.values) (state as? ItemMoverTomeOrbBehavior.MoverState)?.followShift(move)
        setChanged()
    }

    private fun followMovedPeers(links: MutableMap<LinkKey, LinkData>, move: ShipBlockMove): Boolean {
        if (links.keys.none { move.contains(it.peerPos) }) return false
        // Rebuilt, not re-put: the insertion order drives the beam renderer.
        val rebuilt = LinkedHashMap<LinkKey, LinkData>()
        for ((key, data) in links) {
            val peerPos = if (move.contains(key.peerPos)) move.mapBlock(key.peerPos) else key.peerPos
            rebuilt[key.copy(peerPos = peerPos)] = data
        }
        links.clear()
        links.putAll(rebuilt)
        return true
    }

    /** Server-tick entry called by the block's ticker. On the first tick after load, fires
     *  `onLoad` once per tome the orb participates in (either direction) — gives Signal a
     *  chance to refresh propagation after chunks unloaded with stale state. Then fires
     *  `serverTick` for each outgoing tome on every tick — joint tomes use it for rebind /
     *  distance enforcement; Signal's is a no-op. */
    fun serverTick(level: ServerLevel) {
        if (pendingChunkLoadTick) {
            pendingChunkLoadTick = false
            dropLostJoints(level)
            val tomes = LinkedHashSet<net.minecraft.resources.ResourceLocation>()
            for (k in outgoing.keys) tomes.add(k.tomeKind)
            for (k in incoming.keys) tomes.add(k.tomeKind)
            for (kind in tomes) {
                TomeOrbBehaviors.behaviorFor(kind)?.onLoad(level, this)
            }
        }
        for (kind in outgoingTomes()) {
            TomeOrbBehaviors.behaviorFor(kind)?.serverTick(level, this)
        }
        if (anchors.isNotEmpty()) dropFarAnchors(level)
    }

    /** A ship can carry the orb or an anchor past [MAX_LINK_DISTANCE]; that binding snaps. */
    private fun dropFarAnchors(level: ServerLevel) {
        val orbOnShip = level.isBlockInShipyard(blockPos)
        var centre: Vec3? = null
        var dropped = false
        for (i in anchors.indices.reversed()) {
            val pos = anchors[i]
            if (!orbOnShip && !level.isBlockInShipyard(pos)) continue
            val anchor = UlderBeamAnchorBlockEntity.loadedAt(level, pos) ?: continue
            val c = centre ?: worldCenter() ?: return
            centre = c
            if (UlderBeamAnchorBlockEntity.inRange(level, c, anchor)) continue
            anchors.removeAt(i)
            anchor.removeOrb(blockPos)
            OrbOfLinkingSounds.play(level, pos, EKSounds.ORB_OF_LINKING_SNAP)
            dropped = true
        }
        if (dropped) sync()
    }

    /** Called by the block's `neighborChanged`. Each outgoing tome's behavior decides whether
     *  the change is interesting (Signal does; joint tomes don't). */
    fun onNeighborChanged(level: ServerLevel) {
        for (kind in outgoingTomes()) {
            TomeOrbBehaviors.behaviorFor(kind)?.onNeighborChanged(level, this)
        }
    }

    // --- Per-link accessors (joint state, metadata) ------------------------------------------

    /** Return the per-orb scratchpad for [behavior], lazy-creating it via
     *  [TomeOrbBehavior.createState] on first access. Null if the behavior's factory returned
     *  null (the default). Callers cast to their state's concrete type. */
    fun tomeState(behavior: TomeOrbBehavior): Any? {
        val existing = tomeStates[behavior.tomeKind]
        if (existing != null) return existing
        val fresh = behavior.createState() ?: return null
        tomeStates[behavior.tomeKind] = fresh
        return fresh
    }

    fun getJointId(tomeKind: ResourceLocation, peerPos: BlockPos): Int =
        outgoing[LinkKey(tomeKind, peerPos)]?.jointId ?: -1

    fun setJointId(tomeKind: ResourceLocation, peerPos: BlockPos, id: Int) {
        val data = outgoing[LinkKey(tomeKind, peerPos)] ?: return
        data.jointId = id
        data.jointPending = false
    }

    fun clearJointId(tomeKind: ResourceLocation, peerPos: BlockPos): Int {
        val data = outgoing[LinkKey(tomeKind, peerPos)] ?: return -1
        val id = data.jointId
        data.jointId = -1
        data.jointPending = false
        return id
    }

    fun isJointPending(tomeKind: ResourceLocation, peerPos: BlockPos): Boolean =
        outgoing[LinkKey(tomeKind, peerPos)]?.jointPending ?: false

    fun markJointPending(tomeKind: ResourceLocation, peerPos: BlockPos) {
        outgoing[LinkKey(tomeKind, peerPos)]?.jointPending = true
    }

    fun clearJointPending(tomeKind: ResourceLocation, peerPos: BlockPos) {
        outgoing[LinkKey(tomeKind, peerPos)]?.jointPending = false
    }

    /** VS2 can drop a saved joint (a body was deleted); a kept id would then block the rebind. */
    private fun dropLostJoints(level: ServerLevel) {
        val shipId0 = level.getShipManagingPos(blockPos)?.id
        for ((key, data) in outgoing) {
            if (data.jointId < 0) continue
            val shipId1 = level.getShipManagingPos(key.peerPos)?.id
            data.jointId = SavedJoints.reclaim(level, data.jointId, shipId0, shipId1)
        }
    }

    /** Adds [joint] for the link. The pending flag covers the addJoint → callback round trip. */
    fun addLinkJoint(level: ServerLevel, tomeKind: ResourceLocation, peerPos: BlockPos, joint: VSJoint) {
        val gtpa = ValkyrienSkiesMod.getOrCreateGTPA(level.dimensionId)
        markJointPending(tomeKind, peerPos)
        gtpa.addJoint(joint.serialized(), 0) { id: Int ->
            level.executeOrSchedule {
                if (!isJointPending(tomeKind, peerPos) || !hasOutgoingLink(tomeKind, peerPos)) {
                    level.retireJoint(id)
                    clearJointPending(tomeKind, peerPos)
                } else {
                    setJointId(tomeKind, peerPos, id)
                    setChanged()
                }
            }
        }
    }

    /** Link-time poses for a joint that keeps the relative pose of the bodies. A rebind after
     *  a load reuses them, so a drift before the rebind is not welded in. */
    fun linkJointPoses(
        tomeKind: ResourceLocation, peerPos: BlockPos, shipId0: Long?, shipId1: Long?,
        compute: () -> Pair<VSJointPose, VSJointPose>?,
    ): Pair<VSJointPose, VSJointPose>? {
        val data = outgoing[LinkKey(tomeKind, peerPos)] ?: return compute()
        SavedJoints.readPoses(data.metadata, shipId0, shipId1)?.let { return it }
        val poses = compute() ?: return null
        SavedJoints.writePoses(data.metadata, shipId0, shipId1, poses)
        setChanged()
        return poses
    }

    fun getLinkMetadata(tomeKind: ResourceLocation, peerPos: BlockPos): CompoundTag? =
        outgoing[LinkKey(tomeKind, peerPos)]?.metadata

    fun setLinkMetadata(tomeKind: ResourceLocation, peerPos: BlockPos, tag: CompoundTag) {
        val data = outgoing[LinkKey(tomeKind, peerPos)] ?: return
        data.metadata = tag
        setChanged()
    }

    // --- Signal-specific helper called by SignalTomeOrbBehavior ------------------------------

    /** Stamp [newPower] into the blockstate's POWER property, firing neighbour updates if it
     *  actually changed. Called by Signal's propagate path on receivers; the BE doesn't
     *  interpret the value.
     *
     *  Reads the **world** state (not the BE's cached `blockState`) and bails if the orb is
     *  gone. During destruction, vanilla sets `pos` to air *before* `Block.onRemove` runs;
     *  if a setBlock then re-placed the orb here it would resurrect the block at the
     *  player's feet and they'd have to break it twice. The cached `blockState` still says
     *  "orb" at that moment, so the world-state read is the authoritative check.
     *
     *  Updates are fired on **both** the orb's neighbours (via `UPDATE_ALL` in setBlock)
     *  **and** the support's neighbours (via an explicit `updateNeighborsAt(supportPos)`).
     *  The two-call pattern mirrors vanilla
     *  [net.minecraft.world.level.block.LeverBlock]/`ButtonBlock`: the orb's update reaches
     *  blocks adjacent to the orb itself, the support's update reaches blocks adjacent to
     *  the support (wires / repeaters / pistons on the support's other faces). Without the
     *  support-side call, those 2-hops-from-orb components don't see POWER changes and stay
     *  out of sync with the orb's emitted signal. */
    fun applyPower(level: ServerLevel, newPower: Int) {
        val st = level.getBlockState(blockPos)
        if (st.block !is OrbOfLinkingBlock) return
        val cur = st.getValue(OrbOfLinkingBlock.POWER)
        if (cur == newPower) return
        val want = st.setValue(OrbOfLinkingBlock.POWER, newPower)
        level.setBlock(blockPos, want, Block.UPDATE_ALL)
        val supportPos = blockPos.relative(facing)
        level.updateNeighborsAt(supportPos, want.block)
    }

    // --- World-space geometry ----------------------------------------------------------------

    /** This orb's centre in world coordinates, accounting for VS2 ships. */
    fun worldCenter(): Vec3? {
        val l = level ?: return null
        return orbWorldCenter(l, blockPos)
    }

    /** Set the per-orb filter from a player's offhand. Pass [ItemStack.EMPTY] to clear.
     *  The stored stack is always a single-count copy so it represents "an item type", not
     *  "a quantity of items". Marks the BE dirty *and* syncs the filter to clients so the
     *  filter renderer updates immediately. Invalidates the cached
     *  [OrbFilter] so the next [orbFilter] call re-parses against
     *  the new stack (written-book pages, NBT braces, tag prefixes
     *  — all freshly resolved). */
    fun setFilter(stack: ItemStack) {
        filter = if (stack.isEmpty) ItemStack.EMPTY else stack.copy().also { it.count = 1 }
        cachedOrbFilter = null
        sync()
    }

    /** Compiled filter predicate parsed from [filter]. Cached: the
     *  parse runs at most once per filter change (cleared in
     *  [setFilter] and on BE load via [loadAdditional]) so per-tick
     *  match calls don't re-walk the filter stack's NBT every time. */
    @Volatile private var cachedOrbFilter: org.shipwrights.enderkinesis.item.OrbFilter? = null
    fun orbFilter(): org.shipwrights.enderkinesis.item.OrbFilter {
        val cached = cachedOrbFilter
        if (cached != null) return cached
        val built = org.shipwrights.enderkinesis.item.OrbFilter.from(filter)
        cachedOrbFilter = built
        return built
    }

    /** Set the per-orb enchanted book. Pass [ItemStack.EMPTY] to clear. Always stored as a
     *  single-count copy so the book represents "an item with these enchantments", not "a
     *  stack". Marks the BE dirty and syncs to clients so the book renderer updates
     *  immediately. */
    fun setBook(stack: ItemStack) {
        book = if (stack.isEmpty) ItemStack.EMPTY else stack.copy().also { it.count = 1 }
        sync()
    }

    // --- Persistence + sync ------------------------------------------------------------------

    override fun saveAdditional(tag: CompoundTag) {
        super.saveAdditional(tag)
        if (outgoing.isNotEmpty()) tag.put("Outgoing", writeLinkMap(outgoing))
        if (incoming.isNotEmpty()) tag.put("Incoming", writeLinkMap(incoming))
        if (anchors.isNotEmpty()) tag.put("Anchors", writeAnchors())
        if (inputSignal != 0) tag.putInt("Input", inputSignal)
        if (!filter.isEmpty) tag.put("Filter", filter.save(CompoundTag()))
        if (!book.isEmpty) tag.put("Book", book.save(CompoundTag()))
        // Not in getUpdateTag: clients get each flight as its own packet.
        val pendingTag = CompoundTag()
        for ((kind, state) in tomeStates) {
            if (state is ItemMoverTomeOrbBehavior.MoverState && state.pending.isNotEmpty()) {
                pendingTag.put(kind.toString(), state.savePending())
            }
        }
        if (!pendingTag.isEmpty) tag.put("PendingDeliveries", pendingTag)
    }

    override fun load(tag: CompoundTag) {
        super.load(tag)
        outgoing.clear()
        incoming.clear()
        linksChanged()
        // Old (pre-multi-tome) saves used "TomeKind"/"Receivers"/"SendX..." — those are dropped
        // silently. This mod is pre-release; no migration shim.
        if (tag.contains("Outgoing")) readLinkMap(tag.getList("Outgoing", Tag.TAG_COMPOUND.toInt()), outgoing)
        if (tag.contains("Incoming")) readLinkMap(tag.getList("Incoming", Tag.TAG_COMPOUND.toInt()), incoming)
        anchors.clear()
        val anchorList = tag.getList("Anchors", Tag.TAG_COMPOUND.toInt())
        for (i in 0 until minOf(anchorList.size, MAX_ANCHORS)) {
            anchors.add(NbtUtils.readBlockPos(anchorList.getCompound(i)))
        }
        inputSignal = if (tag.contains("Input")) tag.getInt("Input") else 0
        filter = if (tag.contains("Filter"))
            ItemStack.of(tag.getCompound("Filter"))
        else ItemStack.EMPTY
        cachedOrbFilter = null
        book = if (tag.contains("Book"))
            ItemStack.of(tag.getCompound("Book"))
        else ItemStack.EMPTY
        val pendingTag = tag.getCompound("PendingDeliveries")
        for (key in pendingTag.allKeys) {
            val behavior = TomeOrbBehaviors.behaviorFor(ResourceLocation.tryParse(key)) ?: continue
            (tomeState(behavior) as? ItemMoverTomeOrbBehavior.MoverState)
                ?.loadPending(pendingTag.getList(key, Tag.TAG_COMPOUND.toInt()))
        }
    }

    private fun writeLinkMap(map: Map<LinkKey, LinkData>): ListTag {
        val list = ListTag()
        for ((key, data) in map) {
            val entry = CompoundTag()
            entry.putString("Tome", key.tomeKind.toString())
            entry.putInt("X", key.peerPos.x); entry.putInt("Y", key.peerPos.y); entry.putInt("Z", key.peerPos.z)
            if (!data.metadata.isEmpty) entry.put("Meta", data.metadata)
            if (data.jointId >= 0) entry.putInt(NBT_JOINT_ID, data.jointId)
            list.add(entry)
        }
        return list
    }

    private fun writeAnchors(): ListTag {
        val list = ListTag()
        for (pos in anchors) list.add(NbtUtils.writeBlockPos(pos))
        return list
    }

    private fun readLinkMap(list: ListTag, into: MutableMap<LinkKey, LinkData>) {
        for (i in 0 until list.size) {
            val entry = list.getCompound(i)
            val kind = ResourceLocation.tryParse(entry.getString("Tome")) ?: continue
            val pos = BlockPos(entry.getInt("X"), entry.getInt("Y"), entry.getInt("Z"))
            val data = LinkData()
            if (entry.contains("Meta")) data.metadata = entry.getCompound("Meta")
            if (entry.contains(NBT_JOINT_ID)) data.jointId = entry.getInt(NBT_JOINT_ID)
            into[LinkKey(kind, pos)] = data
        }
    }

    /** Immediate BE-data broadcast to every player tracking this chunk. Bypasses the standard
     *  `sendBlockUpdated`-into-chunk-change-tracker path, which only flushes packets at the
     *  next chunk-broadcast tick — that one-tick lag is enough to leave beam particles
     *  flickering after a link is severed. Sending the BE update packet directly drops the
     *  lag to zero on the receiving client. */
    private fun sync() {
        setChanged()
        val srv = level as? ServerLevel ?: return
        // Reflect the current link state into the blockstate so vanilla
        // pushes the new model variant to clients automatically.
        // Different texture per role (unbound/send/receive) is selected
        // by the blockstate JSON; the pulsing haze BER reads the same
        // property to decide whether to draw at all.
        refreshOrbRoleState(srv)
        val pkt = getUpdatePacket() ?: return
        val chunkPos = net.minecraft.world.level.ChunkPos(blockPos)
        for (player in srv.chunkSource.chunkMap.getPlayers(chunkPos, false)) {
            player.connection.send(pkt)
        }
    }

    /** Compute the orb's current high-level role and stamp it into the
     *  blockstate property [OrbOfLinkingBlock.ORB_ROLE] iff it differs
     *  from the present value. SEND wins over RECEIVE for mixed-role
     *  orbs — the active direction follows whichever way data is
     *  being sent.
     *
     *  Reads the **world** state (not the BE's cached `blockState`) and
     *  bails if the orb is already gone — same defensive pattern as
     *  [applyPower]. During destruction, vanilla sets `pos` to air
     *  *before* `Block.onRemove` runs, but the cached `blockState` on
     *  this BE still says "orb"; without the world-state read, the
     *  in-flight `removeOutgoingLink` calls would each [sync] this BE
     *  and trigger a setBlock that re-places the orb on top of the air
     *  vanilla just set, resurrecting the block at the player's feet. */
    private fun refreshOrbRoleState(level: ServerLevel) {
        val current = level.getBlockState(blockPos)
        if (current.block !is OrbOfLinkingBlock) return
        val role = when {
            outgoing.isNotEmpty() -> OrbRole.SEND
            incoming.isNotEmpty() -> OrbRole.RECEIVE
            else -> OrbRole.UNBOUND
        }
        if (current.getValue(OrbOfLinkingBlock.ORB_ROLE) == role) return
        // Flag 3 = BLOCK_UPDATE | NOTIFY_NEIGHBORS, the standard "state
        // changed" set. Skip neighbour update propagation (16) — link
        // bookkeeping shouldn't trigger redstone/observer chains.
        level.setBlock(blockPos, current.setValue(OrbOfLinkingBlock.ORB_ROLE, role), Block.UPDATE_CLIENTS)
    }

    override fun getUpdateTag(): CompoundTag {
        val tag = super.getUpdateTag()
        // Always written: vanilla sends an empty update tag as null and the client then skips
        // load(), so the last link removed from an orb stayed on the client.
        tag.put("Outgoing", writeLinkMap(outgoing))
        // Receivers need their incoming set client-side so the beam renderer can draw the
        // link from the RECEIVE end when the SEND end's chunk isn't loaded. Without this,
        // the beam vanishes the moment the send orb drifts out of view distance.
        tag.put("Incoming", writeLinkMap(incoming))
        if (anchors.isNotEmpty()) tag.put("Anchors", writeAnchors())
        // Filter and book both go over the wire so the air-side renderer can show their
        // tumbling indicators.
        if (!filter.isEmpty) tag.put("Filter", filter.save(CompoundTag()))
        if (!book.isEmpty) tag.put("Book", book.save(CompoundTag()))
        return tag
    }

    override fun getUpdatePacket(): Packet<ClientGamePacketListener>? =
        ClientboundBlockEntityDataPacket.create(this)

    override fun setLevel(level: Level) {
        super.setLevel(level)
        if (level.isClientSide) OrbOfLinkingClientRegistry.register(level, this)
    }

    override fun setRemoved() {
        super.setRemoved()
        val l = level ?: return
        // Also runs at chunk unload: VS2 keeps the saved joints and the orb that loads again
        // takes them back by id. A break releases them in onBlockDestroyed. A late callback
        // for this object drops its joint, because the pending flag is clear.
        for (data in outgoing.values) data.jointPending = false
        // No client scrub of the peers: a predicted break that the server refuses puts the
        // orb back without its links, and nothing sent them again. The peer syncs clear them.
        if (l.isClientSide) OrbOfLinkingClientRegistry.unregister(l, this)
    }

    /** Each link between this orb and an orb that does not jump with it snaps, as on an unlink. */
    private fun snapLinksLeaving(level: ServerLevel, jump: DimensionJump) {
        var snapped = false
        for (key in outgoing.keys.toList()) {
            if (!jump.movesPos(key.peerPos) && removeOutgoingLink(level, key.tomeKind, key.peerPos)) snapped = true
        }
        for (key in incoming.keys.toList()) {
            if (jump.movesPos(key.peerPos)) continue
            val sender = level.getBlockEntity(key.peerPos) as? OrbOfLinkingBlockEntity
            if (sender != null && sender.removeOutgoingLink(level, key.tomeKind, blockPos)) {
                snapped = true
            } else if (incoming.remove(key) != null) {
                linksChanged()
                snapped = true
            }
        }
        if (!snapped) return
        OrbOfLinkingSounds.play(level, blockPos, EKSounds.ORB_OF_LINKING_SNAP)
        sync()
    }

    /** A link cannot reach across dimensions, so the links that leave a jump group snap before the jump. */
    object JumpLinks : DimensionJumpListener {
        override fun beforeJump(jump: DimensionJump) {
            val level = jump.source
            val orbs = ArrayList<OrbOfLinkingBlockEntity>()
            for (id in jump.shipIds) {
                val ship = level.shipObjectWorld.allShips.getById(id) ?: continue
                ship.activeChunksSet.forEach { cx, cz ->
                    val chunk = level.chunkSource.getChunkNow(cx, cz) ?: return@forEach
                    for (be in chunk.blockEntities.values) if (be is OrbOfLinkingBlockEntity) orbs.add(be)
                }
            }
            for (orb in orbs) orb.snapLinksLeaving(level, jump)
        }
    }

    // --- Types ---

    /** Composite key — a link is uniquely identified by its tome and its peer position. */
    data class LinkKey(val tomeKind: ResourceLocation, val peerPos: BlockPos)

    /** Per-link runtime + persistent state. Tomes that build VS joints write [jointId] /
     *  [jointPending]; tomes that need per-pair persistent state stash it in [metadata]. */
    class LinkData(
        var jointId: Int = -1,
        var jointPending: Boolean = false,
        var metadata: CompoundTag = CompoundTag(),
    )

    companion object {
        /** The orb at [pos], or null when its chunk is not loaded. `Level.getBlockEntity` on the
         *  server loads the chunk, so a per-tick peer read kept each peer chunk loaded. */
        fun loadedAt(level: ServerLevel, pos: BlockPos): OrbOfLinkingBlockEntity? =
            level.chunkSource.getChunkNow(pos.x shr 4, pos.z shr 4)?.getBlockEntity(pos) as? OrbOfLinkingBlockEntity

        /** Joints name ship IDs, so every joint through an orb that VS2 is about to move is
         *  released while the block entities still exist. The sender holds each joint. */
        fun releaseJointsBeforeMove(level: ServerLevel, positions: Collection<BlockPos>) {
            for (pos in positions) {
                val orb = level.getBlockEntity(pos) as? OrbOfLinkingBlockEntity ?: continue
                for (data in orb.outgoing.values) releaseJoint(level, data)
                for (key in orb.incoming.keys) {
                    val sender = level.getBlockEntity(key.peerPos) as? OrbOfLinkingBlockEntity ?: continue
                    sender.outgoing[LinkKey(key.tomeKind, pos)]?.let { releaseJoint(level, it) }
                }
            }
        }

        private fun releaseJoint(level: ServerLevel, data: LinkData) {
            level.retireJoint(data.jointId)
            data.jointId = -1
            data.jointPending = false
        }

        private const val NBT_JOINT_ID = "Joint"

        const val TRANSFER_SEND = 0
        const val TRANSFER_ARRIVE = 1
        const val TRANSFER_SUCK = 2
        private const val TRANSFER_SOUND_KINDS = 3
        private const val TRANSFER_SOUND_TICKS = 4L

        /** Block event: param 1 when the Disintegration beam starts to mine a block, 0 when it stops. */
        const val EVENT_GRIND = 1

        /** Hard cap on world-space link distance (blocks). Measured between orb centres in
         *  world coordinates after the VS2 ship-frame transform. Out-of-range pairs are
         *  refused at link time; runtime drift past this drops the link (joint tomes only). */
        const val MAX_LINK_DISTANCE: Double = 64.0

        /** Bounds the nearest-first route the client builds for each beam on each frame. */
        const val MAX_ANCHORS: Int = 16

        /** Visual offset (blocks) from the block centre toward the active face. The orb's
         *  model is a 12-px cube flush against one face, so its geometric centre sits 4 px
         *  (= 0.25 blocks) toward that face from the block centre. */
        private const val ACTIVE_FACE_OFFSET: Double = 0.25

        /** Compute the world-space centre of an orb at [pos] in [level], applying the VS2
         *  ship-to-world transform when the block lives in a shipyard chunk. The point
         *  returned is the orb's **visual** centre — block centre shifted by
         *  [ACTIVE_FACE_OFFSET] toward the active face — so beams and joint anchors line
         *  up with the rendered geometry. Falls back to the block centre if the block at
         *  [pos] is no longer an orb (e.g., just broken, mid-removal). */
        fun orbWorldCenter(level: Level, pos: BlockPos): Vec3? {
            val state = level.getBlockState(pos)
            val facing = if (state.hasProperty(OrbOfLinkingBlock.FACING))
                state.getValue(OrbOfLinkingBlock.FACING) else Direction.DOWN
            val ship = level.getShipManagingPos(pos)
            val v = Vector3d(
                pos.x + 0.5 + facing.stepX * ACTIVE_FACE_OFFSET,
                pos.y + 0.5 + facing.stepY * ACTIVE_FACE_OFFSET,
                pos.z + 0.5 + facing.stepZ * ACTIVE_FACE_OFFSET,
            )
            ship?.shipToWorld?.transformPosition(v)
            return Vec3(v.x, v.y, v.z)
        }
    }
}
