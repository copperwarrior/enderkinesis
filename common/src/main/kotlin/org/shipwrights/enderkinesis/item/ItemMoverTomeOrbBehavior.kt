package org.shipwrights.enderkinesis.item

import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.Container
import net.minecraft.world.WorldlyContainer
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.ChestBlock
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.block.OrbOfLinkingSounds
import org.shipwrights.enderkinesis.blockentity.AnchoredBeamPath
import org.shipwrights.enderkinesis.blockentity.OrbOfLinkingBlockEntity
import org.shipwrights.enderkinesis.blockentity.UlderBeamAnchorBlockEntity
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.util.ShipBlockMove

/**
 * Shared machinery for tomes that move item stacks between linked orbs at a fixed pace
 * (Transportation, Vacuum, future). Subclasses contribute:
 *
 *  - The tome identity ([tomeKind], inherited from [TomeOrbBehavior]).
 *  - [pullSourceStack] — how to acquire the next stack to dispatch this tick.
 *  - [pushBackToSource] — where a bounced-back stack ends up at the SEND end. Default
 *    drops as an item entity at the SEND orb's air-side; container-backed tomes
 *    override to push into the container instead.
 *
 * Everything else — round-robin dispatch across receivers, in-flight tracking, delivery,
 * bounce-on-failure (outbound ↔ return), broadcasting the dispatch packet — is the same
 * for every subclass and lives here. State is held per-orb via
 * [OrbOfLinkingBlockEntity.tomeState] (one [MoverState] per orb per tome) so two
 * subclasses on the same orb are fully isolated.
 *
 * The visual flight uses [TransportationNetwork.DISPATCH] regardless of subclass — the
 * client doesn't need to distinguish; both look like an item flying between two orbs. Per-
 * tome differentiation lives in the beam accent ([TomeBeamPalette]).
 */
abstract class ItemMoverTomeOrbBehavior : TomeOrbBehavior {

    private companion object {
        /** Hard cap on candidates examined per dispatch; covers a double chest. */
        const val MAX_SOURCE_SCAN = 64
    }

    /** Server ticks of flight for each block of separation. */
    protected open val ticksPerBlock: Double = 10.0
    /** Floor on travel time so adjacent or sub-block links still take a visible beat. */
    protected open val minTravelTicks: Int = 20
    /** Maximum in-flight dispatches per SEND orb. Caps new outbound dispatches; bounces
     *  scheduled via [scheduleBounce] bypass this cap so items aren't silently lost. */
    protected open val maxInFlightPerSend: Int = 16
    /** Drop offset from the orb's block centre into its air-side, used by [dropAt] so
     *  fallback drops don't spawn inside the orb's voxel shape. */
    protected open val dropOffsetFromCentre: Double = 0.4
    /** Send, arrive, return and drop sounds. */
    protected open val transferSounds: Boolean = true

    // ---------------------------------------------------------------------------------------

    /** Per-(send orb) state: the round-robin cursor + the pending deliveries we owe. Open
     *  so subclass tomes can attach their own per-orb scratch (e.g. Disintegration's drop
     *  queue + per-block mining progress) without losing the base mover bookkeeping. */
    open class MoverState {
        var cursor: Int = 0
        /** Position of the candidate the last [peekSourceStack] returned; the matching pull takes it. */
        var scanPos: Int = 0
        val pending: MutableList<PendingDelivery> = mutableListOf()
        internal val route = AnchoredBeamPath()

        /** The blocks of a jumped ship shifted in its shipyard: each flight keeps its two orbs. */
        fun followShift(move: ShipBlockMove) = pending.replaceAll { d ->
            d.copy(
                sendPos = if (move.contains(d.sendPos)) move.mapBlock(d.sendPos) else d.sendPos,
                receiverPos = if (move.contains(d.receiverPos)) move.mapBlock(d.receiverPos) else d.receiverPos,
            )
        }

        /** Saved with the block entity, or a chunk unload or a server stop deletes the
         *  stacks that are in flight. */
        fun savePending(): ListTag {
            val list = ListTag()
            for (d in pending) {
                val t = CompoundTag()
                t.put("Stack", d.stack.save(CompoundTag()))
                t.putLong("Send", d.sendPos.asLong())
                t.putLong("Recv", d.receiverPos.asLong())
                t.putBoolean("Returning", d.returning)
                t.putLong("Tick", d.deliveryTick)
                list.add(t)
            }
            return list
        }

        fun loadPending(list: ListTag) {
            pending.clear()
            for (i in 0 until list.size) {
                val t = list.getCompound(i)
                val stack = ItemStack.of(t.getCompound("Stack"))
                if (stack.isEmpty) continue
                pending.add(
                    PendingDelivery(
                        stack, BlockPos.of(t.getLong("Send")), BlockPos.of(t.getLong("Recv")),
                        t.getBoolean("Returning"), t.getLong("Tick"),
                    ),
                )
            }
        }
    }

    /** A queued delivery — at [deliveryTick] (server game time) we perform the actual stack
     *  move. `(sendPos, receiverPos)` stays constant for the life of the dispatch; only
     *  [returning] flips when a delivery fails and the stack bounces back. */
    data class PendingDelivery(
        val stack: ItemStack,
        val sendPos: BlockPos,
        val receiverPos: BlockPos,
        val returning: Boolean,
        val deliveryTick: Long,
    )

    override fun createState(): Any = MoverState()

    // ---------------------------------------------------------------------------------------
    // Subclass hooks

    /** Take the candidate at [MoverState.scanPos], the one the last [peekSourceStack] returned.
     *  Returning null skips the dispatch (the source changed or emptied). */
    protected abstract fun pullSourceStack(
        level: ServerLevel, sendBe: OrbOfLinkingBlockEntity, state: MoverState,
    ): ItemStack?

    /** Look at the next stack we *would* pull from the source — without removing it. Used by
     *  [tryDispatch] to pre-check destination compatibility (so a chest full of items that
     *  don't stack with what we'd send is correctly treated as "no room for *this* item",
     *  not as "has space" because of a half-full unrelated slot).
     *
     *  Returns null if there's nothing extractable right now. The returned stack is for
     *  inspection only; subclasses don't need to guarantee that a later [pullSourceStack]
     *  pulls the exact same stack (the source could change between calls in the same tick),
     *  but they should return something representative of "what we'd pull *now*".
     *
     *  [from] is the scan position to start at, so [tryDispatch] can step past candidates that no
     *  receiver accepts. Implementations set [MoverState.scanPos] to the position they return. */
    protected abstract fun peekSourceStack(
        level: ServerLevel, sendBe: OrbOfLinkingBlockEntity, state: MoverState, from: Int,
    ): ItemStack?

    /** Place a bounced-back stack at the SEND end. Return the leftover that couldn't fit
     *  into the SEND-end container (empty = fully accepted; [processReturn] will drop any
     *  leftover at the SEND orb rather than bouncing it forward, so an infinite loop can't
     *  form when both source and receiver are saturated).
     *
     *  Default: push into the [Container] at the SEND orb's active face (where
     *  Transportation pulls from, and where a user can optionally place a chest behind a
     *  Vacuum orb to catch bounce-backs). If no container exists there, return the stack
     *  unchanged — [processReturn] will drop it on the floor. */
    protected open fun pushBackToSource(
        level: ServerLevel, sendBe: OrbOfLinkingBlockEntity, stack: ItemStack,
    ): ItemStack {
        val sourceFacing = sendBe.facing
        val sourcePos = sendBe.blockPos.relative(sourceFacing)
        val source = resolveContainer(level, sourcePos) ?: return stack
        return pushStack(source, sourceFacing.opposite, stack)
    }

    /** Will [stack] *specifically* land cleanly at [recvBe] right now? Used by [tryDispatch]
     *  to skip receivers that have no room for the item we'd actually dispatch — not just
     *  "no room for anything", which is too permissive: a chest with 26 maxed-out dragon's
     *  breath slots plus 1 slot of half-stack stone has *space* generically, but it can't
     *  accept another dragon's breath bottle. Dispatching anyway produces the bouncing
     *  oscillation the user reported.
     *
     *  Default: assume yes (subclasses that don't have a destination concept don't filter).
     *  Subclasses with a known destination container should check item-aware: empty slots
     *  (which would accept [stack]), or partially-full slots whose existing item matches
     *  [stack] and isn't yet at max stack size. */
    protected open fun canReceiverAccept(
        level: ServerLevel, recvBe: OrbOfLinkingBlockEntity, stack: ItemStack,
    ): Boolean = true

    // ---------------------------------------------------------------------------------------

    override fun serverTick(level: ServerLevel, sendBe: OrbOfLinkingBlockEntity) {
        val state = sendBe.tomeState(this) as? MoverState ?: return
        processDeliveries(level, sendBe, state)
        tryDispatch(level, sendBe, state)
    }

    override fun onUnlinking(level: ServerLevel, sendBe: OrbOfLinkingBlockEntity, receiverPos: BlockPos) {
        // Any in-flight delivery involving the severed receiver — outbound or returning —
        // drops at the receiver pos so stacks don't oscillate between a no-longer-linked
        // pair or deliver into a stranger's container.
        val state = sendBe.tomeState(this) as? MoverState ?: return
        var dropped = false
        val iter = state.pending.iterator()
        while (iter.hasNext()) {
            val d = iter.next()
            if (d.receiverPos == receiverPos) {
                dropAt(level, receiverPos, d.stack)
                iter.remove()
                dropped = true
            }
        }
        if (!dropped) return
        sendBe.setChanged()
        TransportationNetwork.broadcastCancel(level, sendBe.blockPos, receiverPos)
    }

    // ---------------------------------------------------------------------------------------

    private fun processDeliveries(
        level: ServerLevel,
        sendBe: OrbOfLinkingBlockEntity,
        state: MoverState,
    ) {
        if (state.pending.isEmpty()) return
        val now = level.gameTime
        val arrivals = ArrayList<PendingDelivery>()
        val iter = state.pending.iterator()
        while (iter.hasNext()) {
            val d = iter.next()
            if (now >= d.deliveryTick) {
                arrivals.add(d)
                iter.remove()
            }
        }
        if (arrivals.isNotEmpty()) sendBe.setChanged()
        for (d in arrivals) {
            if (d.returning) processReturn(level, sendBe, state, d)
            else processOutbound(level, sendBe, state, d)
        }
    }

    /** Outbound arrival — push into the receiver's container; on a delivery failure,
     *  schedule a visible return flight back to the SEND orb. The return is the user-
     *  facing signal that the destination wouldn't take this stack ("send it back up the
     *  line to the sender"); item-aware [canReceiverAccept] in [tryDispatch] is what
     *  prevents this from becoming a sustained oscillation, by refusing to dispatch in
     *  the first place when the destination has no room for the item we'd send. */
    private fun processOutbound(
        level: ServerLevel,
        sendBe: OrbOfLinkingBlockEntity,
        state: MoverState,
        d: PendingDelivery,
    ) {
        val recvBe = OrbOfLinkingBlockEntity.loadedAt(level, d.receiverPos)
        val targetContainer: Container? = if (recvBe != null) {
            resolveContainer(level, d.receiverPos.relative(recvBe.facing))
        } else null
        val recvFacing = recvBe?.facing
        val leftover = if (targetContainer != null && recvFacing != null) {
            pushStack(targetContainer, recvFacing.opposite, d.stack)
        } else d.stack
        if (leftover.isEmpty) {                       // delivered cleanly
            if (transferSounds && recvBe != null &&
                recvBe.transferSoundReady(OrbOfLinkingBlockEntity.TRANSFER_ARRIVE, level.gameTime)
            ) {
                OrbOfLinkingSounds.play(level, d.receiverPos, EKSounds.ORB_OF_LINKING_ARRIVE)
            }
            return
        }
        scheduleBounce(level, state, d.copy(stack = leftover))
    }

    /** Return arrival — push back to source via [pushBackToSource]; on leftover, drop at
     *  the SEND orb rather than bouncing forward again. A second forward bounce would just
     *  re-hit the same full receiver and oscillate forever. */
    private fun processReturn(
        level: ServerLevel,
        sendBe: OrbOfLinkingBlockEntity,
        state: MoverState,
        d: PendingDelivery,
    ) {
        val leftover = pushBackToSource(level, sendBe, d.stack)
        if (leftover.isEmpty) {                       // accepted into source
            if (transferSounds) OrbOfLinkingSounds.play(level, sendBe.blockPos, EKSounds.ORB_OF_LINKING_RETURN)
            return
        }
        dropAt(level, sendBe.blockPos, leftover)      // source full too — pile at the SEND
    }

    /** Re-queue [d] as a return delivery (receiver→sender) and broadcast the visual flight.
     *  Bounces bypass [maxInFlightPerSend] — the slot was already counted when the original
     *  outbound was scheduled. */
    private fun scheduleBounce(
        level: ServerLevel,
        state: MoverState,
        d: PendingDelivery,
    ) {
        val sendCentre = OrbOfLinkingBlockEntity.orbWorldCenter(level, d.sendPos)
        val recvCentre = OrbOfLinkingBlockEntity.orbWorldCenter(level, d.receiverPos)
        if (sendCentre == null || recvCentre == null) {
            dropAt(level, d.receiverPos, d.stack)
            return
        }
        val travelTicks = pathTravelTicks(level, state, d.sendPos, sendCentre, d.receiverPos, recvCentre)
        state.pending.add(d.copy(
            returning = true,
            deliveryTick = level.gameTime + travelTicks,
        ))
        level.getBlockEntity(d.sendPos)?.setChanged()
        TransportationNetwork.broadcastDispatch(
            level = level,
            sendPos = d.receiverPos,
            receiverPos = d.sendPos,
            stack = d.stack,
            totalTicks = travelTicks,
        )
    }

    /** Measured along the anchored beam path that the client flies the item on. */
    private fun pathTravelTicks(
        level: ServerLevel, state: MoverState,
        sendPos: BlockPos, sendCentre: Vec3, recvPos: BlockPos, recvCentre: Vec3,
    ): Int {
        state.route.build(
            level, sendCentre, recvCentre,
            OrbOfLinkingBlockEntity.loadedAt(level, sendPos), OrbOfLinkingBlockEntity.loadedAt(level, recvPos),
            UlderBeamAnchorBlockEntity.LoadedAnchorPoints,
        )
        return Math.max(minTravelTicks, Math.ceil(state.route.length() * ticksPerBlock).toInt())
    }

    /** True when a stack left the source. Round-robin dispatch with destination filtering: scan receivers starting from the
     *  cursor, pick the first one whose destination is currently accepting (per
     *  [canReceiverAccept]), pull from the source, and queue the delivery. If **every**
     *  receiver's destination is full, skip the tick without touching the source — items
     *  stay where they are instead of dispatching, bouncing back, and oscillating.
     *
     *  The cursor advances only on a successful dispatch and is anchored on the receiver
     *  we actually chose (so fairness is preserved across saturation windows). On a fully-
     *  saturated tick the cursor doesn't move; the next tick will start from the same
     *  receiver and the same scan will run again, cheaply, until *something* drains. */
    protected fun tryDispatch(
        level: ServerLevel,
        sendBe: OrbOfLinkingBlockEntity,
        state: MoverState,
    ): Boolean {
        if (state.pending.size >= maxInFlightPerSend) return false
        val receivers = sendBe.outgoingPeers(tomeKind)
        if (receivers.isEmpty()) return false

        val sendCentre = sendBe.worldCenter() ?: return false
        val startIdx = state.cursor % receivers.size

        // A candidate that no receiver accepts must not block the ones behind it, so step on.
        var chosenIdx = -1
        var from = 0
        for (attempt in 0 until MAX_SOURCE_SCAN) {
            val candidate = peekSourceStack(level, sendBe, state, from) ?: return false
            chosenIdx = chooseReceiver(level, receivers, startIdx, candidate)
            if (chosenIdx >= 0) break
            from = state.scanPos + 1
        }
        if (chosenIdx < 0) return false                                    // no receiver wants any candidate
        val chosenPos = receivers[chosenIdx]
        val chosenRecvCentre = OrbOfLinkingBlockEntity.orbWorldCenter(level, chosenPos) ?: return false

        val pulled = pullSourceStack(level, sendBe, state) ?: return false  // raced — source emptied
        state.cursor = (chosenIdx + 1) % receivers.size

        val travelTicks = pathTravelTicks(level, state, sendBe.blockPos, sendCentre, chosenPos, chosenRecvCentre)

        state.pending.add(PendingDelivery(
            stack = pulled,
            sendPos = sendBe.blockPos,
            receiverPos = chosenPos,
            returning = false,
            deliveryTick = level.gameTime + travelTicks,
        ))

        TransportationNetwork.broadcastDispatch(
            level = level,
            sendPos = sendBe.blockPos,
            receiverPos = chosenPos,
            stack = pulled,
            totalTicks = travelTicks,
        )
        sendBe.setChanged()
        if (transferSounds && sendBe.transferSoundReady(OrbOfLinkingBlockEntity.TRANSFER_SEND, level.gameTime)) {
            OrbOfLinkingSounds.play(level, sendBe.blockPos, EKSounds.ORB_OF_LINKING_SEND)
        }
        return true
    }

    /** Index of the first receiver, in round-robin order from [startIdx], that takes [candidate].
     *  A receiver whose filter names the item beats every catch-all (empty filter) receiver,
     *  and a catch-all never takes the overflow of a full dedicated receiver. -1 when none fits. */
    private fun chooseReceiver(
        level: ServerLevel, receivers: List<BlockPos>, startIdx: Int, candidate: ItemStack,
    ): Int {
        val onlyFiltered = receivers.any { pos ->
            val recvBe = OrbOfLinkingBlockEntity.loadedAt(level, pos) ?: return@any false
            !recvBe.filter.isEmpty && matchesFilter(recvBe.filter, candidate)
        }
        for (offset in receivers.indices) {
            val idx = (startIdx + offset) % receivers.size
            val pos = receivers[idx]
            val recvBe = OrbOfLinkingBlockEntity.loadedAt(level, pos) ?: continue
            if (OrbOfLinkingBlockEntity.orbWorldCenter(level, pos) == null) continue
            if (onlyFiltered && recvBe.filter.isEmpty) continue
            if (canReceiverAccept(level, recvBe, candidate)) return idx
        }
        return -1
    }

    /** True iff [candidate] passes [filter] — empty filter matches
     *  everything; otherwise the filter is parsed into an [OrbFilter]
     *  predicate and asked. Plain item stacks compile to a single
     *  exact-item rule (cheap); written / writable books compile to
     *  one rule per page line — supporting `#minecraft:arrows` item
     *  tags, `#minecraft:sand` block tags, `minecraft:diamond_sword{nbt}`
     *  subset-NBT matches, and `minecraft:diamond_sword[enchantments={…}]`
     *  bracket components.
     *
     *  Hot-path callers (Disintegration's per-tick block + entity
     *  checks) skip the parse by calling
     *  [OrbOfLinkingBlockEntity.orbFilter] directly, which caches
     *  the compiled predicate until the filter stack changes. */
    protected fun matchesFilter(filter: ItemStack, candidate: ItemStack): Boolean {
        if (filter.isEmpty) return true
        var compiled = lastFilter
        if (compiled == null || lastFilterStack !== filter) {
            compiled = OrbFilter.from(filter)
            lastFilterStack = filter
            lastFilter = compiled
        }
        return compiled.matchesItem(candidate)
    }

    // One entry: a loop over slots or item entities asks with the same filter stack each time,
    // and a written-book filter is costly to parse. Server thread only.
    private var lastFilterStack: ItemStack? = null
    private var lastFilter: OrbFilter? = null

    /** True iff [container] has at least one slot accessible from [side] that would accept
     *  [stack] right now. Item-aware mirror of [pushStack]'s placement logic — exactly the
     *  same checks (`canPlaceItemThroughFace`, `canPlaceItem`, [ItemStack.isSameItemSameTags],
     *  per-slot stack-size limit), so a `true` here means [pushStack] will actually find
     *  room for at least one unit of [stack], and a `false` means it won't.
     *
     *  Item-aware filtering is what makes the dispatch loop terminate when the receive
     *  chest is "full of unrelated items" — the item-agnostic earlier version reported
     *  any partial unrelated slot as "has space" and bounced every dispatch indefinitely. */
    protected fun hasSpaceFor(
        container: Container, side: Direction, stack: ItemStack,
    ): Boolean {
        if (stack.isEmpty) return true
        val slots: IntArray = if (container is WorldlyContainer) container.getSlotsForFace(side)
        else IntArray(container.containerSize) { it }
        val maxStack = container.maxStackSize
        for (slot in slots) {
            if (container is WorldlyContainer &&
                !container.canPlaceItemThroughFace(slot, stack, side)) continue
            val existing = container.getItem(slot)
            if (existing.isEmpty) {
                if (container.canPlaceItem(slot, stack)) return true
            } else if (ItemStack.isSameItemSameTags(existing, stack)) {
                val cap = Math.min(stack.maxStackSize, maxStack)
                if (existing.count < cap) return true
            }
        }
        return false
    }

    // ---------------------------------------------------------------------------------------
    // Protected helpers (used by subclasses + this base)

    /** Resolve the [Container] at [pos] — single-block container BEs directly, plus the
     *  combined [net.minecraft.world.CompoundContainer] for double chests via
     *  [ChestBlock.getContainer]. We do this ourselves rather than calling vanilla's
     *  hopper helper so we don't inherit hopper-related mod side effects. */
    protected fun resolveContainer(level: Level, pos: BlockPos): Container? {
        val be = level.getBlockEntity(pos) as? Container ?: return null
        val state = level.getBlockState(pos)
        val block = state.block
        if (block is ChestBlock) {
            // `true` = ignore cat / blocked-on-top — we're a magical pipe, not a player.
            return ChestBlock.getContainer(block, state, level, pos, true) ?: be
        }
        return be
    }

    /** Position in the accessible-slot list of the first eligible stack at or after [from], or -1.
     *  Eligible = non-empty, takeable through [side], and passing [filter]. */
    protected fun findPullPos(
        container: Container, side: Direction, filter: ItemStack, from: Int,
    ): Int {
        val worldly = container as? WorldlyContainer
        val slots: IntArray? = worldly?.getSlotsForFace(side)
        val count = slots?.size ?: container.containerSize
        for (pos in from until count) {
            val slot = slots?.get(pos) ?: pos
            val stack = container.getItem(slot)
            if (stack.isEmpty) continue
            if (worldly != null && !worldly.canTakeItemThroughFace(slot, stack, side)) continue
            if (matchesFilter(filter, stack)) return pos
        }
        return -1
    }

    /** Look at the first eligible item at or after [from] without modifying [container], as a
     *  1-count copy. Writes the slot-list position to [state] for the matching [pullOneItem]. */
    protected fun peekOneItem(
        container: Container, side: Direction, filter: ItemStack, state: MoverState, from: Int,
    ): ItemStack? {
        val pos = findPullPos(container, side, filter, from)
        if (pos < 0) return null
        state.scanPos = pos
        val slots = (container as? WorldlyContainer)?.getSlotsForFace(side)
        return container.getItem(slots?.get(pos) ?: pos).copy().also { it.count = 1 }
    }

    /** Pull one item from the slot at [state]'s scan position. One per tick: full-stack moves
     *  would empty a chest in a few ticks and make the visual incoherent. Null if that slot
     *  no longer qualifies. */
    protected fun pullOneItem(
        container: Container, side: Direction, filter: ItemStack, state: MoverState,
    ): ItemStack? {
        val pos = findPullPos(container, side, filter, state.scanPos)
        if (pos != state.scanPos) return null
        val slots = (container as? WorldlyContainer)?.getSlotsForFace(side)
        val pulled = container.getItem(slots?.get(pos) ?: pos).split(1)
        container.setChanged()
        return pulled
    }

    /** Push [stack] into [container] through its [side] face, vanilla-hopper merge rules.
     *  Returns the leftover (empty if fully accepted). */
    protected fun pushStack(container: Container, side: Direction, stack: ItemStack): ItemStack {
        if (stack.isEmpty) return stack
        var remaining = stack
        val slots: IntArray = if (container is WorldlyContainer) container.getSlotsForFace(side)
        else IntArray(container.containerSize) { it }
        var changed = false
        for (slot in slots) {
            if (remaining.isEmpty) break
            if (container is WorldlyContainer &&
                !container.canPlaceItemThroughFace(slot, remaining, side)) continue
            val existing = container.getItem(slot)
            if (existing.isEmpty) {
                if (!container.canPlaceItem(slot, remaining)) continue
                container.setItem(slot, remaining.copy())
                remaining = ItemStack.EMPTY
                changed = true
            } else if (ItemStack.isSameItemSameTags(existing, remaining)) {
                val maxStack = Math.min(existing.maxStackSize, container.maxStackSize)
                val canFit = maxStack - existing.count
                val transfer = Math.min(canFit, remaining.count)
                if (transfer > 0) {
                    existing.grow(transfer)
                    remaining.shrink(transfer)
                    container.setItem(slot, existing)
                    changed = true
                }
            }
        }
        if (changed) container.setChanged()
        return remaining
    }

    /** Spawn a player-pickable item entity for [stack] in the air-side of the orb at
     *  [pos]. Uses the orb's current FACING; defaults to DOWN if the block isn't an orb. */
    protected fun dropAt(level: ServerLevel, pos: BlockPos, stack: ItemStack) {
        if (stack.isEmpty) return
        val state = level.getBlockState(pos)
        val facing = if (state.hasProperty(org.shipwrights.enderkinesis.block.OrbOfLinkingBlock.FACING))
            state.getValue(org.shipwrights.enderkinesis.block.OrbOfLinkingBlock.FACING)
        else Direction.DOWN
        val airSide = facing.opposite
        val x = pos.x + 0.5 + airSide.stepX * dropOffsetFromCentre
        val y = pos.y + 0.5 + airSide.stepY * dropOffsetFromCentre
        val z = pos.z + 0.5 + airSide.stepZ * dropOffsetFromCentre
        val drop = ItemEntity(level, x, y, z, stack)
        drop.setDeltaMovement(0.0, 0.0, 0.0)
        // Without the delay a Vacuum orb takes the stack again on the next tick.
        drop.setDefaultPickUpDelay()
        if (level.addFreshEntity(drop) && transferSounds) {
            OrbOfLinkingSounds.play(level, pos, EKSounds.ORB_OF_LINKING_DROP)
        }
    }
}
