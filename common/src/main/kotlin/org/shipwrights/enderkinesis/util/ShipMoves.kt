package org.shipwrights.enderkinesis.util

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.TickEvent
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.chunk.LevelChunk
import org.joml.Matrix3d
import org.joml.Matrix4d
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.block.HeartOfTheWildManager
import org.shipwrights.enderkinesis.body.GreatChainNative
import org.shipwrights.enderkinesis.body.MundaneConcretionMoves
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.blockentity.OrbOfLinkingBlockEntity
import org.shipwrights.enderkinesis.item.ShipCloakingTracker
import org.shipwrights.enderkinesis.item.WyllandTomeManager
import org.shipwrights.enderkinesis.mixin.ShipWelderMoveAccessor
import org.shipwrights.enderkinesis.mixin.ShipWelderPlanAccessor
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import org.valkyrienskies.mod.common.assembly.VSAssemblyEvents
import org.valkyrienskies.mod.common.shipObjectWorld
import java.util.concurrent.ConcurrentHashMap

/**
 * Tells our systems when VS2 moves blocks between ships. Block entities and entities get the
 * move at the end of the level tick, because VS2 places the new blocks after its paste event.
 * Nothing is kept after that, so a holder that is unloaded during a move does not update.
 */
object ShipMoves {
    private val LOG = LogUtils.getLogger()
    private const val TEMP_KEY = "enderkinesis:moved_blocks"
    private const val COPY_ID = "K"

    /** Called at once: a weld deletes the source ship before the end of the tick. */
    private val MANAGERS: List<ShipMoveListener> =
        listOf(WyllandTomeManager, ShipCloakingTracker, MundaneConcretionMoves, GreatChainNative)

    /** World-to-ship assemblies go only to these; the [MANAGERS] keep ship ids only. */
    private val WORLD_MANAGERS: List<WorldAssemblyListener> = listOf(GreatChainNative)

    // Game thread only, cleared at the end of each level tick.
    private val pending = ArrayList<Pair<ServerLevel, ShipBlockMove>>()

    // Server block entities and entities that are ShipMoveListeners. Concurrent: chunk loads may run off the server thread (C2ME).
    private val tracked: MutableSet<ShipMoveListener> = ConcurrentHashMap.newKeySet()

    /** BlockEntityShipMoveTrackMixin / EntityShipMoveTrackMixin: [listener] joined a server level. */
    @JvmStatic
    fun track(listener: ShipMoveListener) {
        tracked.add(listener)
    }

    @JvmStatic
    fun untrack(listener: ShipMoveListener) {
        tracked.remove(listener)
    }

    /** A beforeCopy still waiting for its paste; the VS2 batch fast path never sends one. [fromShipId] is NO_SHIP for the world. */
    private class OpenCopy(val level: ServerLevel, val id: Long, val fromShipId: Long, val center: Vector3dc, val moved: LongOpenHashSet) {
        // VS2 adds the COM offset to a world source's center in place after the copy (ShipAssembler ~:699).
        val centerAt = Vector3d(center)
    }

    // Game thread only, cleared at the end of each level tick.
    private val openCopies = ArrayList<OpenCopy>()
    private var nextCopyId = 0L

    // Game thread only. VS2 calls onRemove for each old block of a move; our partner
    // cascades must not fire then. The tick bound clears it if VS2 throws mid-move.
    private var movingLevel: ServerLevel? = null
    private var movingTick = -1

    fun isMovingBlocks(level: Level): Boolean =
        level === movingLevel && movingLevel?.server?.tickCount == movingTick

    private fun beginMove(level: ServerLevel, positions: Collection<BlockPos>) {
        movingLevel = level
        movingTick = level.server.tickCount
        OrbOfLinkingBlockEntity.releaseJointsBeforeMove(level, positions)
    }

    @JvmStatic
    fun endMove() {
        movingLevel = null
    }

    fun init() {
        // Split, fracture and assembly share tempData between these two events.
        VSAssemblyEvents.beforeCopy.on { event ->
            beginMove(event.level, event.blockPositions)
            val moved = LongOpenHashSet(event.blockPositions.size)
            for (pos in event.blockPositions) moved.add(pos.asLong())
            val id = nextCopyId++
            openCopies.add(OpenCopy(event.level, id, event.shipAssembledFrom?.id ?: NO_SHIP, event.center, moved))
            event.tempData[TEMP_KEY] = CompoundTag().apply { putLong(COPY_ID, id) }
        }
        VSAssemblyEvents.onPasteBeforeBlocksAreLoaded.on { event ->
            endMove()
            val to = event.newShip ?: return@on
            val id = event.tempData[TEMP_KEY]?.getLong(COPY_ID) ?: return@on
            val i = openCopies.indexOfFirst { it.id == id }
            if (i < 0) return@on
            close(event.level, openCopies.removeAt(i), to.id, event.centerPosition.second)
        }
        onServerLevelPostTick(TickEvent.ServerLevelTick(::deliver))
        LifecycleEvent.SERVER_STOPPED.register { tracked.clear() }
    }

    /**
     * Called by ShipAssemblerBatchMoveMixin when VS2 batchAssembleToShips returns. Its fast path (8 blocks or fewer)
     * sends no paste event, so each result takes the open copy whose center is the same object.
     */
    @JvmStatic
    fun onBatchAssembled(level: ServerLevel, results: List<ShipAssembler.AssembleContext>) {
        try {
            for (ctx in results) {
                val i = openCopies.indexOfFirst { it.level === level && it.center === ctx.fromCenter }
                if (i >= 0) close(level, openCopies.removeAt(i), ctx.ship.id, ctx.toCenter)
            }
        } finally {
            endMove()
        }
    }

    /**
     * The new ship starts unturned, so the move is the whole-block shift [toCenter] - the center at the copy, which is
     * (min + max + 1) / 2 of the copied box as in ShipCrew.assemblyOffset.
     */
    private fun close(level: ServerLevel, copy: OpenCopy, toShipId: Long, toCenter: Vector3dc) {
        val c = copy.centerAt
        val shift = Matrix4d().translation(toCenter.x() - c.x, toCenter.y() - c.y, toCenter.z() - c.z)
        if (copy.fromShipId != NO_SHIP) {
            queue(level, copy.fromShipId, toShipId, false, shift, copy.moved)
            return
        }
        val move = ShipBlockMove(NO_SHIP, toShipId, false, shift, copy.moved)
        for (manager in WORLD_MANAGERS) notifyWorld(level, manager, move)
    }

    @Suppress("TooGenericExceptionCaught") // One listener's fault must not stop the others or the VS2 move.
    private fun notifyWorld(level: ServerLevel, listener: WorldAssemblyListener, move: ShipBlockMove) {
        try {
            listener.onWorldBlocksAssembled(level, move)
        } catch (e: Exception) {
            LOG.error("{} failed to follow a world assembly into ship {}", listener, move.toShipId, e)
        }
    }

    /** Moves one block from ship [fromShipId] to ship [toShipId] with [move], which returns null on
     *  success. [transform] maps block centers from the old shipyard frame to the new one. */
    fun moveBlock(level: ServerLevel, fromShipId: Long, toShipId: Long, from: BlockPos, transform: Matrix4d, move: () -> String?): String? {
        beginMove(level, listOf(from))
        val refusal = try {
            move()
        } finally {
            endMove()
        }
        if (refusal == null) queue(level, fromShipId, toShipId, false, transform, LongOpenHashSet(longArrayOf(from.asLong())))
        return refusal
    }

    /** Called by ShipWelderMoveMixin at the start of `ShipWelder.merge`. Never throws (see [onWeld]). */
    @JvmStatic
    @Suppress("TooGenericExceptionCaught") // Runs inside the VS2 weld try: any throw would roll the weld back.
    fun beginWeld(level: ServerLevel, plan: Any) {
        try {
            beginMove(level, plan.weldMoves().map { it.`enderkinesis$getFrom`() })
        } catch (e: Exception) {
            movingLevel = level
            movingTick = level.server.tickCount
            LOG.error("Could not read the VS2 weld plan before the weld", e)
        }
    }

    /**
     * Called by ShipWelderMoveMixin after VS2 moved every block of [source] into [target].
     * [plan] is VS2's private `ShipWelder.Plan`, read by accessor mixins. This runs inside the VS2
     * weld `try`, and an exception there rolls the weld back, so it never throws.
     */
    @JvmStatic
    @Suppress("TooGenericExceptionCaught") // Runs inside the VS2 weld try: any throw would roll the weld back.
    fun onWeld(level: ServerLevel, target: ServerShip, targetPos: BlockPos, targetFace: Direction,
               source: ServerShip, sourcePos: BlockPos, plan: Any) {
        try {
            val axes = ShipWelderBridge.weldAxes(plan)
            val moves = plan.weldMoves()
            val moved = LongOpenHashSet(moves.size)
            for (move in moves) moved.add(move.`enderkinesis$getFrom`().asLong())
            val transform = weldTransform(axes, sourcePos, targetPos.relative(targetFace))
            moves.firstOrNull()?.let { first ->
                val from = first.`enderkinesis$getFrom`()
                val to = first.`enderkinesis$getTo`()
                val mapped = transform.transformPosition(Vector3d(from.x + 0.5, from.y + 0.5, from.z + 0.5))
                if (BlockPos.containing(mapped.x, mapped.y, mapped.z) != to) {
                    LOG.error("Weld transform disagrees with VS2 ($from -> $to); move ignored")
                    return
                }
            }
            queue(level, source.id, target.id, true, transform, moved)
        } catch (e: Exception) {
            LOG.error("Could not read the VS2 weld of ship ${source.id} into ${target.id}", e)
        }
    }

    /** p' = R·(p − (sourceAnchor + ½)) + (destination + ½), as in VS2 `WeldRotation.destination`. */
    private fun weldTransform(axes: List<Direction>, sourceAnchor: BlockPos, destination: BlockPos): Matrix4d {
        val (x, y, z) = axes
        val matrix = Matrix3d(
            x.stepX.toDouble(), x.stepY.toDouble(), x.stepZ.toDouble(),
            y.stepX.toDouble(), y.stepY.toDouble(), y.stepZ.toDouble(),
            z.stepX.toDouble(), z.stepY.toDouble(), z.stepZ.toDouble(),
        )
        return Matrix4d()
            .translation(destination.x + 0.5, destination.y + 0.5, destination.z + 0.5)
            .mul(Matrix4d().set(matrix))
            .translate(-(sourceAnchor.x + 0.5), -(sourceAnchor.y + 0.5), -(sourceAnchor.z + 0.5))
    }

    // VS2's ShipWelder.Plan and Move are private classes; ShipWelderMoveMixin passes the plan as Any.
    private fun Any.weldMoves(): List<ShipWelderMoveAccessor> =
        (this as ShipWelderPlanAccessor).`enderkinesis$getMoves`().map { it as ShipWelderMoveAccessor }

    private fun queue(level: ServerLevel, fromShipId: Long, toShipId: Long, fromShipDeleted: Boolean,
                      transform: Matrix4d, moved: LongOpenHashSet) {
        if (moved.isEmpty() || fromShipId == toShipId) return
        val move = ShipBlockMove(fromShipId, toShipId, fromShipDeleted, transform, moved)
        for (manager in MANAGERS) notify(level, manager, move)
        pending.add(level to move)
    }

    @Suppress("TooGenericExceptionCaught") // One listener's fault must not stop the others or the VS2 move.
    private fun notify(level: ServerLevel, listener: ShipMoveListener, move: ShipBlockMove) {
        try {
            listener.onShipBlocksMoved(level, move)
        } catch (e: Exception) {
            LOG.error("{} failed to follow ship move {} -> {}", listener, move.fromShipId, move.toShipId, e)
        }
    }

    /**
     * VS2 shifted the blocks of jumped ships in y ([moves], one for each ship). Called once, right after the move and before
     * the next tick, so nothing reads the old positions. The saved data in the block entities of [shipIds] still has them.
     * A block entity that is not on a jumped ship keeps its positions. The [MANAGERS] get no call: at a jump they hold
     * nothing of these ships, or drop it by its level.
     */
    @OptIn(GameTickOnly::class)
    fun deliverShifts(source: ServerLevel, destination: ServerLevel, shipIds: LongArray, moves: List<ShipBlockMove>) {
        val blockEntities = ArrayList<ShipMoveListener>()
        for (id in shipIds) {
            destination.shipObjectWorld.allShips.getById(id)?.activeChunksSet?.forEach { x, z ->
                val chunk = destination.getChunk(x, z)
                // getBlockEntity also makes the ones that VS2 copied as saved data only.
                for (pos in chunk.blockEntitiesPos) (chunk.getBlockEntity(pos) as? ShipMoveListener)?.let(blockEntities::add)
            }
        }
        // Riders are still in the source level; their saved data goes along later.
        val entities = tracked.filter { it is Entity && !it.isRemoved && (it.level() === source || it.level() === destination) }
        for (move in moves) {
            for (listener in blockEntities) notify(destination, listener, move)
            for (listener in entities) notify((listener as Entity).level() as ServerLevel, listener, move)
            HeartOfTheWildManager.onShipyardShift(destination.server, move)
        }
    }

    private fun inLevel(listener: ShipMoveListener, level: ServerLevel): Boolean = when (listener) {
        is BlockEntity -> listener.level === level && !listener.isRemoved && inChunk(listener, level)
        is Entity -> listener.level() === level && !listener.isRemoved
        else -> false
    }

    /**
     * Contraption, display and other virtual block entities get setLevel but never join a chunk or get setRemoved, so a
     * loaded chunk that holds another block entity there drops the entry. An unloaded chunk keeps it: with C2ME a real
     * block entity can be tracked before its chunk is visible.
     */
    private fun inChunk(be: BlockEntity, level: ServerLevel): Boolean {
        val pos = be.blockPos
        if (!level.isLoaded(pos)) return false
        if (level.getChunkAt(pos).getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK) === be) return true
        tracked.remove(be as ShipMoveListener)
        return false
    }

    private fun deliver(level: ServerLevel) {
        if (openCopies.isNotEmpty()) openCopies.removeIf { it.level === level }
        if (pending.isEmpty()) return
        val moves = pending.filter { it.first === level }.map { it.second }
        if (moves.isEmpty()) return
        pending.removeIf { it.first === level }
        // A snapshot: a listener may load or remove block entities while it follows the move.
        val listeners = ArrayList<ShipMoveListener>()
        for (listener in tracked) if (inLevel(listener, level)) listeners.add(listener)
        for (move in moves) for (listener in listeners) notify(level, listener, move)
    }
}
