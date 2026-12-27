@file:OptIn(org.valkyrienskies.core.api.util.GameTickOnly::class, org.valkyrienskies.core.api.VsBeta::class)

package org.shipwrights.enderkinesis.construction

import it.unimi.dsi.fastutil.HashCommon
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundSource
import net.minecraft.util.Mth
import net.minecraft.world.Container
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.item.PickaxeItem
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.entity.HopperBlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import net.minecraft.world.level.block.LiquidBlock
import net.minecraft.world.level.block.LevelEvent
import net.minecraft.world.level.gameevent.GameEvent
import org.joml.Vector3dc
import org.joml.Matrix4d
import org.joml.primitives.AABBd
import org.joml.primitives.AABBdc
import org.valkyrienskies.mod.common.util.ShipCollisionQuery
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.spell.SpellPlatform
import org.shipwrights.enderkinesis.util.TICKS_PER_SECOND
import org.shipwrights.enderkinesis.util.pointVelocity
import org.valkyrienskies.mod.common.getShipsIntersecting
import org.shipwrights.enderkinesis.block.ClawhodBlock
import org.shipwrights.enderkinesis.blockentity.ClawhodBlockEntity
import org.shipwrights.enderkinesis.entity.ConstriliarCargoShape
import org.shipwrights.enderkinesis.entity.ConstriliarEntity
import org.shipwrights.enderkinesis.entity.ConstriliarImpactSounds
import org.shipwrights.enderkinesis.entity.ConstriliarOrderArrival
import org.shipwrights.enderkinesis.entity.ConstriliarSurfaceNavigator
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.isBlockInShipyard
import org.valkyrienskies.mod.common.shipObjectWorld
import java.util.ArrayDeque
import java.util.UUID
import java.util.function.Predicate

/**
 * The build worker of one clawhod. Both hands work at once, each on its own trip: from the gem to a supply in
 * reach, to its cells, and back. Each hand reserves cells by its own id. When neither hand has open work in reach,
 * the clawhod asks the walker that carries it to stand at a new work position. Server thread only.
 */
internal class ClawhodWorker(private val be: ClawhodBlockEntity) {

    var jobId: UUID? = null
        private set

    /** Carrier and job lines; each hand has its own note. */
    private val note = ReasonNote()
    private val hands = Array(CLAWHOD_HANDS) { Hand(it) }

    /** The slot of hand [hand]'s working tool (a carried tool does not count), or -1. */
    internal fun workSlotOf(hand: Int): Int = hands[hand].workSlot()

    /** The gem in world space, and a scratch point. */
    private val gem = Vector3d()
    private val target = Vector3d()

    /** The gem's world velocity in blocks per tick, from VS2's body velocity: v + w x r. Zero off a ship. */
    private val gemVel = Vector3d()
    private val gemRel = Vector3d()

    /** Work positions asked for since the last find, so the carrier is not sent back to one that gave nothing. */
    private val tried = LongArray(TRIED_MAX)
    private var triedCount = 0
    private var triedNext = 0
    /**
     * Two floors per column (nearest gem height, lowest) and one wall spot, with their [SPOT_GROUND]..[SPOT_TOP]
     * class and support face ([FLOOR_FACE] for a floor; a wall spot is its body cell, see [spotGemX]).
     */
    private val floors = LongArray(WORK_SPOT_OFFSETS.size / 2 * SPOTS_PER_COLUMN)
    private val floorClasses = ByteArray(floors.size)
    private val floorFaces = ByteArray(floors.size)
    private var floorCount = 0
    private var colNearest = NO_POS
    private var colLowest = NO_POS
    private var colWall = NO_POS
    private var colWallFace = FLOOR_FACE
    private var colCeiling = NO_POS
    /** The last move to a spot failed (CARRIER_STUCK): the next spot is the closest that reaches, not the furthest. */
    private var spotFailed = false
    private val failedSpots = SpotBlacklist(FAILED_SPOTS, FAILED_SPOT_TICKS)
    /** Carrier trips per far cell since the job last progressed; past [FAR_TRIPS_MAX] the cell joins [farGivenUp]. */
    private val farTrips = Long2IntOpenHashMap()
    /** Stock walks per in-reach cell since the job last progressed; they do not count as [farTrips]. */
    private val supplyTrips = Long2IntOpenHashMap()

    /** Retries per given-up far cell since the job last progressed; at [FAR_RETRY_MAX] it logs CELL_UNREACHABLE. */
    private val farRetries = Long2IntOpenHashMap()

    /** Give-ups per far cell for the whole job: progress elsewhere does not reset it (m10 run1 cycled 62 give-ups). */
    private val cellGiveUps = Long2IntOpenHashMap()

    /** The tick the job's progress stamp last changed, as this Clawhod saw it. */
    private var progressAt = 0L
    /** Far cells the hands skip until the job progresses: one far cell that no spot reached starved the rest. */
    private val farGivenUp = LongOpenHashSet()
    private var farStamp = Long.MIN_VALUE
    // A spot search runs in the walk frame: the plan ship's shipyard while the carrier stands on that ship's deck, else
    // the world (VS2 keeps shipyard data in the shipyard). Targets are exact points in it; only the order makes a world point.
    private var walkShip: Ship? = null
    private var walkLift = 0.0
    // The carrier-scaled reach and the walker's stop margin in walk-frame units, and the floor search they allow.
    private var walkReach = CLAWHOD_REACH
    private var walkMargin = WORK_SPOT_MARGIN
    private var walkRings = WORK_SPOT_RINGS
    private var walkAbove = CLAWHOD_REACH.toInt()
    private var walkBelow = CLAWHOD_REACH.toInt() - 1
    /** The walker's position in the walk frame and its order arrival radius in that frame's units. */
    private val walkAt = Vector3d()
    private var walkArrive = ConstriliarOrderArrival.RADIUS

    /** The world scale of the ship that carries this Clawhod (1 off ships), and the reach in world blocks it gives. */
    private var carrierScale = 1.0
    private var reachNow = CLAWHOD_REACH
    private val walkGem = Vector3d()
    private val framePt = Vector3d()
    private val targetPts = DoubleArray(CLAWHOD_HANDS * 3)
    private val supplyPt = DoubleArray(3)
    /** Sampled pending cells of the target's layer: a spot that reaches more of them wins. */
    private val coverPts = DoubleArray((COVER_CAP + OPEN_CAP) * 3)
    private val workableCells = LongArrayList()
    private val openCells = LongArray(OPEN_CAP)
    /** Cells the carrier's body blocks now: a move for far work must not stand the body in them again. */
    private val avoidPts = DoubleArray(CLAWHOD_HANDS * 2 * 3)
    private var avoidCount = 0

    // The bases the carrier's whole body reaches over surfaces from where it stands, flooded at most once per tick. The
    // gate holds only when the flood ended under its cap; a capped flood proves nothing about the bases it did not reach.
    private val routeSeen = LongOpenHashSet()
    private var routeAt = Long.MIN_VALUE
    private var routeResult = WayOut.UNKNOWN
    private var routeGate = false
    private var routeUsed = false
    private val noExit = OutOfPlan { _, _, _ -> false }
    private val surfaceRoom = BodyRoom { x, y, z ->
        x in routeMinX..routeMaxX && z in routeMinZ..routeMaxZ && holdsOnSurface(x, y, z)
    }
    private val solidCell = BodyRoom { x, y, z -> solidAt(x, y, z) }
    // The flood stays in the box round the walker and the target's spot rings, so it can end under its cap.
    private var routeMinX = 0
    private var routeMaxX = 0
    private var routeMinZ = 0
    private var routeMaxZ = 0
    private var routeTarget = NO_POS
    private var routeFrame = -1L
    private var routeStart = NO_POS
    private var routePeers = 0L
    private var routeStamp = Long.MIN_VALUE

    /** An order-free hash of the job peers' carrier block positions. */
    private fun peerBodiesSig(level: ServerLevel): Long {
        var sig = 0L
        for (w in jobPeers) {
            val body = w.carrier(level) ?: continue
            sig += HashCommon.mix(deckCell(body, walkShip))
        }
        return sig
    }
    /** The frame of the flood that runs now: a ship's shipyard, or null for the world, where ship blocks count too. */
    private var roomFrame: Ship? = null
    /** Other walkers' bodies block the flood that runs now: yes for the route check, no for the walls-in flood. */
    private var roomWalkersBlock = false
    private val surfaceCursor = BlockPos.MutableBlockPos()

    /** Floors the last search dropped: other carriers, failed lately, no route, too few footholds to work from. */
    private var takenFloors = 0
    private var failedFloors = 0
    private var routeFloors = 0
    private var beamFloors = 0
    private var enclosedFloors = 0
    private var closedFloors = 0

    // A floor whose surfaces do not join the carrier's: r25 run 5 and r26d dropped the carrier into the closed fore hold.
    private val roomSeen = LongOpenHashSet()
    private val roomQueue = LongArrayFIFOQueue()
    private val closedBases = LongOpenHashSet()
    private var roomFloodsLeft = 0
    private var routeMinY = 0
    private var routeMaxY = 0
    private val joinsCarrier = OutOfPlan { x, y, z -> routeSeen.contains(BlockPos.asLong(x, y, z)) }
    private var hereFloors = 0

    /** Carrier moves sent so far: a hand holds a block for a far cell over at most [HOLD_MOVES] of them. */
    private var movesSent = 0

    /** The hands' state at the last [moveWhileWorking] look, so a spot search runs once per change. */
    private var walkWorkKey = NO_POS

    /** The carrier's whole body, per layer, as its route planner sees it; null with no carrier. */
    private var bodyShape: ConstriliarCargoShape? = null

    /** The carrier of the current floor search, the walkers round it, and why its planner refused floors. */
    private var standWalker: ConstriliarEntity? = null
    private var standOthers: List<Vec3> = emptyList()

    private var zoneCount = 1
    private var zoneIndex = 0
    private var zoneXAxis = true
    private var zoneLo = 0
    private var zoneHi = 0
    private var zoneDryUntil = Long.MIN_VALUE

    /** When the given-up far cells count again, while no far cell is left; [Long.MIN_VALUE] when no wait runs. */
    private var farRetryAt = Long.MIN_VALUE

    /** The carrier whose walk to a supply this Clawhod holds in the job's queue, or null. */
    private var supplyWalker: UUID? = null
    private val standRejects = IntArray(ConstriliarSurfaceNavigator.STAND_NAMES.size)

    /** An item the hands fetch at [stockAt] before the carrier goes on to the cells that need it. */
    private var stockItem: Item? = null
    private var stockAt: BlockPos? = null

    /** What a second empty hand takes at [stockAt]: [stockItem] again, another item the plan needs, or null for none. */
    private var stockSecond: Item? = null
    private var stockFirstCap = Int.MAX_VALUE

    /** The empty hands already filled for the next move; [sendCarrier] clears it. */
    private var filledForMove = false
    /** [movesSent] of the last [fillAtStop] look: one look per carrier stop. */
    private var stopFillMoves = -1

    /** The cell, its item and [movesSent] of the last stock-up for a move, so stock put back unused drops the cell. */
    private var stockFar = NO_POS
    private var stockFarItem: Item? = null
    private var stockMoves = 0

    /** Game tick of the last task taken or carrier order sent. */
    private var lastActiveTick = 0L
    private val pendingItems = Reference2IntOpenHashMap<Item>()
    private val nearItems = Reference2IntOpenHashMap<Item>()

    // The carrier's way out of the plan, flooded once per tick; a pick may test a few cells more.
    private var floodAt = Long.MIN_VALUE
    private var floodResult = WayOut.OUT
    private var floodsLeft = 0
    private var strandChecksLeft = 0
    private val takenNear = PretendSolids(TAKEN_MAX)
    private var floodJob: BuildJob? = null

    /** Other Clawhods of this job that hold a tool, found once per tick: bare hands leave their cuts to them. */
    private val toolPeers = ArrayList<ClawhodWorker>()
    /** Other Clawhods of this job, found once per tick: no block goes into their carriers or claimed spots. */
    private val jobPeers = ArrayList<ClawhodWorker>()
    /** A cell another Clawhod of the job waits on because this carrier holds it; [NO_POS] for none. */
    private var blockedCell = NO_POS

    /** The job's supply epoch this tick: a refused fetch waits until it changes. */
    private var supplyEpochNow = -1
    private var floodExcluded = NO_POS
    private val reachable = LongOpenHashSet()
    private val floodSeen = LongOpenHashSet()
    private val floodQueue = LongArrayFIFOQueue()
    private val roomCursor = BlockPos.MutableBlockPos()
    // A squeeze the carrier stalled in is no way out: else the flood never reports it walled in.
    private val bodyRoom = BodyRoom { x, y, z ->
        floodWalker?.stallBlocks(floodFrame?.id ?: -1L, x, y, z) != true && floodFits(x, y, z)
    }
    /** [bodyFits] of each walls-in flood base with no excluded cell, for one tick, frame, face, body and job progress. */
    private val fitsMemo = Long2IntOpenHashMap()
    private var fitsMemoTick = Long.MIN_VALUE
    private var fitsMemoStamp = 0L
    private var fitsMemoFrame = -1L
    private var fitsMemoFace = Direction.DOWN
    private var fitsMemoK = 1.0
    private var fitsMemoHeight = -1
    private val fitsMemoRadii = IntArray(MAX_BODY_SPAN)
    /** The excluded cell is a ship block seen from a world flood: it counts through [shipsClear], so no memo applies. */
    private var excludedViaShip = false
    private var floodWalker: ConstriliarEntity? = null
    private val outOfPlan = OutOfPlan { x, y, z ->
        val j = floodJob
        j == null || planOut(j, x, y, z)
    }

    /** The floor the carrier was sent to, or [NO_POS]. No hand starts a trip and no new move goes out until it ends. */
    private var moveSpot = NO_POS
    private var moveCheckAt = 0L
    private var moveFails = 0
    /** Move checks in a row with the carrier in one place; the walker can stand still on a route and never fail it. */
    private var moveStill = 0
    /** [deckPoint] of the carrier at the last move check; NaN for none. A world point never stands still on a moving ship. */
    private val moveLast = Vector3d(Double.NaN)
    /** Move checks in a row with the carrier inside [MOVE_HOVER_SQ] of the anchor: a body that jitters on a dropped
     *  route passes the still test every check (r22 run1: 570 s on one deck cell). */
    private var moveHover = 0
    private val moveAnchor = Vector3d(Double.NaN)
    private val deckPt = Vector3d()

    private var carrierShip = NO_SHIP
    private var carrierId: UUID? = null

    /** The carrier fell away from the plan: no claims and no work until something holds it again. */
    private var carrierFell = false
    private val scratch = BlockPos.MutableBlockPos()
    private val handCell = BlockPos.MutableBlockPos()

    private enum class Stage { HOME, FETCH, CELL, UNLOAD, RETURN, HANDOFF, LOOSE }

    private val level: ServerLevel get() = be.level as ServerLevel

    private inline fun say(job: BuildJob?, why: Enum<*>, arg: Int = 0, detail: () -> String) =
        note.report(job, jobId, be.workerId, "CARRIER", why, arg, detail)

    private inline fun say(h: Hand, job: BuildJob?, why: Enum<*>, arg: Int = 0, detail: () -> String) =
        h.note.report(job, jobId, h.workerId, "HAND${h.index}:${h.stage.name}", why, arg, detail)

    /** Joins [job]; a clawhod works on one job at a time. */
    fun join(job: BuildJob) {
        if (jobId == job.id) return
        jobId?.let { old ->
            BuildJobs.get(level).job(old)?.let {
                releaseAll(it)
                it.removeMember(be.workerId)
            }
        }
        stopMine()
        breakLink("the Clawhod joined a job")
        val halted = forgetJob(level)
        jobId = job.id
        job.addMember(be.workerId)
        lastActiveTick = level.gameTime
        note.clear()
        be.setChanged()
        say(job, ClawhodWhy.JOINED) { "joined the build ${job.summary()}$halted" }
    }

    /** Leaves the job: its cells go back, and the hands that are out fly home. The hands keep their items. */
    fun stop(level: ServerLevel, why: String) {
        val id = jobId ?: return
        val job = BuildJobs.get(level).job(id)
        job?.let {
            releaseAll(it)
            it.removeMember(be.workerId)
        }
        val halted = forgetJob(level)
        say(job, ClawhodWhy.LEFT) { "$why$halted" }
        jobId = null
        be.setChanged()
        for (h in hands) flyHome(h)
    }

    /**
     * Drops what the last job left in this worker: the far cells and supplies of the picks, a stock-up and a
     * carrier walk. Without this a new job sent the carrier back to the old site. Returns a log note, or "".
     */
    private fun forgetJob(level: ServerLevel): String {
        endStock()
        endWant()
        relayBackoff = NO_SIG
        for (h in hands) {
            h.dropWork()
            h.pick.clearFar()
            h.farSince = Long.MAX_VALUE
            h.resetIdle()
            h.refusal.clear()
            h.unloadDue = false
        }
        triedCount = 0
        spotFailed = false
        failedSpots.clear()
        farTrips.clear()
        supplyTrips.clear()
        farGivenUp.clear()
        farRetries.clear()
        cellGiveUps.clear()
        farRetryAt = Long.MIN_VALUE
        farStamp = Long.MIN_VALUE
        tourFailed.clear()
        tourOffStamp = Long.MIN_VALUE
        idleMoves.reset()
        stockFar = NO_POS
        stockFarItem = null
        blockedCell = NO_POS
        val spot = moveSpot
        if (spot == NO_POS) return ""
        moveSpot = NO_POS
        val walker = carrier(level)
        if (walker == null || walker.moveClaim != be.workerId || walker.orderSettled()) return ""
        haltCarrier(walker)
        return "; the carrier stops its walk to ${BlockPos.of(spot).toShortString()}"
    }

    /** True while the carrier is lost to a fall (see [carrierLost]); its claims go back in the first such tick. */
    private fun carrierFalls(job: BuildJob): Boolean {
        val falling = carrier(level)?.isFallingFree() == true
        val was = carrierFell
        carrierFell = carrierLost(falling, was, falling && gemLeftPlan(job))
        if (carrierFell && !was) letGo(job)
        // The fall is no idle time, and the reach is new.
        if (was && !carrierFell) {
            lastActiveTick = level.gameTime
            freshSearch()
        }
        return carrierFell
    }

    private fun gemLeftPlan(job: BuildJob): Boolean {
        val ship = job.planShip(level)
        framePt.set(gem)
        ship?.worldToShip?.transformPosition(framePt)
        return outOfPlanReach(framePt, job.planBox(), reachNow / (ship?.transform?.shipToWorldScaling?.x() ?: 1.0))
    }

    /** Gives back all that other carriers wait for. The job link stays, so the Clawhod works on once its carrier stands. */
    private fun letGo(job: BuildJob) {
        releaseAll(job)
        endSupplyWalk(job)
        breakLink("its carrier fell")
        endWant()
        closeBrigade()
        leavePost()
        // The walker keeps its go-to order: a stop order here would hold a point in the air.
        moveSpot = NO_POS
        blockedCell = NO_POS
        tour.clear()
        tourContext = Long.MIN_VALUE
        for (h in hands) {
            flyHome(h)
            h.dropWork()
            h.pick.clearFar()
            h.farSince = Long.MAX_VALUE
        }
        freshSearch()
        say(job, ClawhodWhy.CARRIER_FELL) {
            "the carrier fell out of the plan's reach; its cells, supply turn and work spot are free until it stands"
        }
    }

    /** Orders [walker] to stay where it stands: a world point would leave the spot on a deck that moves. */
    private fun haltCarrier(walker: ConstriliarEntity) {
        val deck = level.shipObjectWorld.loadedShips.getById(walker.deckShipId())
            ?: return walker.commandMoveTo(walker.position())
        deck.worldToShip.transformPosition(framePt.set(walker.x, walker.y, walker.z))
        walker.commandMoveToShipPoint(deck.id, framePt, walker.position())
    }

    /** The block entity unloads or moves: the cells go back, the job stays for when it comes back. */
    fun unload(level: ServerLevel) {
        jobId?.let { BuildJobs.get(level).job(it)?.let(::releaseAll) }
        breakLink("the Clawhod unloaded")
        relayReturn = null
        endWant()
        BuildJobs.get(level).relays.remove(be.workerId, this)
        for (h in hands) {
            closeLid(h)
            endPunch(level, h)
            h.dropWork()
            h.stage = Stage.HOME
        }
    }

    /**
     * The user's rule: a hand that takes from or puts into an inventory opens it first, as a player would, and acts
     * once the lid is up. True when the hand may act now.
     */
    private fun lidReady(h: Hand, inventory: BlockPos? = h.supply): Boolean {
        val at = inventory ?: return true
        if (h.openAt == at) return true
        closeLid(h)
        val lids = BuildJobs.get(level).relays.lids
        if (!level.isLoaded(at) || !lids.animates(level, at)) return true
        lids.open(level, at, minerActor(level))
        h.openAt = at
        h.arriveAt = level.gameTime + LID_OPEN_TICKS
        return false
    }

    /** The hand leaves the inventory it opened: the last hand out closes it. */
    private fun closeLid(h: Hand) {
        val at = h.openAt ?: return
        h.openAt = null
        BuildJobs.get(level).relays.lids.close(level, at, minerActor(level))
    }

    private fun releaseAll(job: BuildJob) {
        for (h in hands) job.releaseAll(h.workerId)
        carrierId?.let(job::releaseAll)
        endStock()
    }

    fun tick(level: ServerLevel) {
        for (h in hands) h.syncCarried()
        tickWork(level)
        for (h in hands) h.syncCarried()
    }

    private fun tickWork(level: ServerLevel) {
        val id = jobId
        BuildJobs.get(level).relays.touch(be.workerId, this)
        if (id == null) {
            refreshGem(level)
            scanLoose(level)
            for (h in hands) if (h.stage == Stage.RETURN && level.gameTime >= h.arriveAt) h.stage = Stage.HOME
            tickRelay(level)
            // A miner's own load going up a chain does not stop the tool hand.
            if (relay?.own == false || relayReturn != null) return
            if (level.hasNeighborSignal(be.blockPos)) {
                tickMine(level)
            } else {
                stopMine()
                tickIdleLoose(level)
            }
            return
        }
        refreshGem(level)
        scanLoose(level)
        // The user's rule: a link runs only while idle, so own work ends it.
        if (relay != null && hands.any { !it.relaying && it.tasks.isNotEmpty() }) breakLink("own work came first")
        tickRelay(level)
        val job = BuildJobs.get(level).job(id)
        if (relayWant != null && level.gameTime % IDLE_RETRY_TICKS == 0L) settleRelay(job)
        if (brigadeItem != null && relayWant == null && level.gameTime % IDLE_RETRY_TICKS == 0L) checkBrigade(job)
        if (job == null) {
            val halted = forgetJob(level)
            say(null, ClawhodWhy.JOB_GONE) { "job finished or cancelled; the hands keep their items$halted" }
            jobId = null
            be.setChanged()
            for (h in hands) flyHome(h)
            carrierFell = false
            return
        }
        if (carrierFalls(job)) return
        // The user's rule: it builds while it moves. Picks use the gem where it will be when the hand gets there; a
        // cell that left the reach when the hand gets there goes back to the job.
        if (moveSpot != NO_POS) checkMove(level, job)
        if (moveSpot == NO_POS) endSupplyWalk(job)
        // Stand spots are claimed per carrier, so clawhods that ride one body never crowd each other out.
        if (moveSpot == NO_POS && level.gameTime % IDLE_RETRY_TICKS == 0L) claimStandingFloor(job)
        floodJob = job
        floodsLeft = FLOODS_PER_TICK
        strandChecksLeft = STRAND_CHECKS_PER_TICK
        supplyEpochNow = job.supplyEpoch
        stepExits(level, job)
        if (tour.planning) stepTour(level, job)
        toolPeers.clear()
        jobPeers.clear()
        for (w in BuildJobs.get(level).relays.peersOf(id, level.gameTime)) {
            if (w === this) continue
            jobPeers.add(w)
            if (w.holdsTool()) toolPeers.add(w)
        }
        tickPost(level, job)
        updateZone(job)
        for (h in hands) {
            when {
                h.relaying -> Unit
                // A courier takes no work of its own: a cell move would take its carrier off the errand.
                h.stage == Stage.HOME -> if (relay?.walks != true && postFor == null) startTrip(level, job, h)
                level.gameTime >= h.arriveAt -> arrive(level, job, h)
            }
        }
        reportIdleStall(job)
    }

    /**
     * Every [IDLE_STALL_TICKS] with no task taken, no task held and no carrier order sent: one line with the state
     * that holds the work. Carrier lines print only on a change, so such a stall once left the log silent for 180 s.
     */
    private fun reportIdleStall(job: BuildJob) {
        val now = level.gameTime
        val idle = now - lastActiveTick
        if (idle <= 0L || idle % IDLE_STALL_TICKS != 0L || hands.any { it.tasks.isNotEmpty() }) return
        say(job, ClawhodWhy.IDLE_STALL, (idle / IDLE_STALL_TICKS).toInt()) {
            val handsNote = hands.joinToString("; ") {
                "hand ${it.index} ${it.stage.name} noWork=${it.noWork} searched=${it.pick.searchedAll} far=${it.pick.farCell != NO_POS} " +
                    "held=${it.heldCount()} unloadDue=${it.unloadDue} idleIn=${maxOf(0L, it.idleUntil - now)} " +
                    "chain=${it.cutChain} ends=${it.pick.passEndsSeen} looks=${it.pick.looks}"
            }
            "no task and no carrier order for ${idle / TICKS_PER_SECOND} s: $handsNote; gem moves=${gemMoves(job)} " +
                "speed=${"%.3f".format(gemVelIn(job.planShip(level)).length())} b/t (world ${"%.3f".format(gemVel.length())}); move=${moveSpot != NO_POS}; tour planning=${tour.planning} " +
                "stops=${tour.stopCount}; stock=${stockItem?.let(BuildLog::itemName)}"
        }
    }

    /**
     * Ends the move to [moveSpot] when the walker arrives, when it fails on two checks in a row (the route search
     * proved it trapped, or no route is left), or when it stays in one place for [MOVE_STILL_CHECKS] checks (or
     * within [MOVE_HOVER_SQ] for [MOVE_HOVER_CHECKS]); that spot is then skipped. No new move goes out before it ends.
     */
    private fun checkMove(level: ServerLevel, job: BuildJob) {
        val walker = carrier(level)
        // Another clawhod (or the player) sent the carrier elsewhere: this move is over.
        if (walker == null || walker.orderSettled() || walker.moveClaim != be.workerId) {
            if (walker != null && walker.orderSettled()) spotFailed = false
            moveSpot = NO_POS
            freshSearch()
            return
        }
        if (level.gameTime < moveCheckAt) return
        moveCheckAt = level.gameTime + IDLE_RETRY_TICKS
        deckPoint(walker, walkFrame(job, walker), deckPt)
        val still = deckPt.distanceSquared(moveLast) < MOVE_STILL_SQ
        moveLast.set(deckPt)
        moveStill = if (still) moveStill + 1 else 0
        if (deckPt.distanceSquared(moveAnchor) < MOVE_HOVER_SQ) {
            moveHover++
        } else {
            moveHover = 0
            moveAnchor.set(deckPt)
        }
        val hovers = moveHover >= MOVE_HOVER_CHECKS
        val stalled = moveStill >= MOVE_STILL_CHECKS || hovers
        if (!stalled && !walker.orderFailed()) {
            moveFails = 0
            return
        }
        if (!stalled && ++moveFails < MOVE_FAIL_CHECKS) return
        val spot = moveSpot
        val why = when {
            hovers -> "it stays in one place"
            stalled -> "it stands still"
            else -> "trapped or no route"
        }
        say(job, ClawhodWhy.CARRIER_STUCK, BlockPos.getX(spot) xor BlockPos.getZ(spot)) {
            "the carrier cannot reach ${BlockPos.of(spot).toShortString()} ($why); the next spot is tried [${walker.routeState()}]"
        }
        moveSpot = NO_POS
        spotFailed = true
        failedSpots.add(spot, level.gameTime)
        freshSearch()
    }

    /**
     * The gem moved: both hands search again before the next move. Old pass ends and far cells once sent the carrier
     * on in the tick it arrived, for a cell that the new spot reached.
     */
    private fun freshSearch() {
        for (h in hands) {
            h.resetIdle()
            h.pick.restartSearch()
        }
    }

    @Suppress("ReturnCount") // One return per pick outcome reads clearer than nested branches.
    private fun startTrip(level: ServerLevel, job: BuildJob, h: Hand) {
        if (!job.isReady || job.outOfPicks()) return
        // A supply changed (a tool may be back): the rest pass ends, so the next pass looks for the right tool.
        if (h.passes.restPass && h.restEpoch != job.supplyEpoch) h.passes.startPass()
        if (stockUp(job, h)) return
        refreshFarGiveUp(job)
        if (level.gameTime < h.idleUntil && h.idleEpoch == job.supplyEpoch) return
        if (startLoose(h, idle = false)) return
        val p = h.pick
        val moving = gemMoves(job)
        // On a moving gem each look has a new reach: pass ends from the last look prove nothing.
        if (moving && h.noWork) p.restartMoving()
        shareStock(job, h)
        if (job.pick(level, job.actor(level), h, p)) return takeWork(job, h)
        if (!p.searchedAll) return
        if (!h.hasCargo()) callBackGivenUp(job, h)
        if (passSwap(level, job, h)) return
        if (fillAtStop(level, job, h)) return
        // A move changes the reach: the hand keeps its block until the carrier settles, or it arrives empty-handed.
        if (h.hasCargo() && moveSpot == NO_POS) {
            val keepsKit = !h.unloadDue && holdsKitExtra(job, h)
            // The user's rule: a hand with nowhere to place its block puts it away and grabs one a cell in reach needs.
            if (!keepsKit && swapFor(level, job, h)) return startUnload(level, job, h)
            val waitsSupport = !keepsKit && !h.unloadDue && !holdsForFarCell(h) && keepsForSupport(job, h)
            // Blocks for a cell that is only out of reach stay in the hand while the carrier takes them there.
            if (!keepsKit && !waitsSupport &&
                (h.unloadDue || !holdsForFarCell(h) || remnantBack(level, job, h) || !keepsForFar(job, h))
            ) {
                dropUnusedStock(job, h)
                noteUnusedStock(h)
                return startUnload(level, job, h)
            }
        }
        h.idleUntil = level.gameTime + if (moving) MOVE_RETRY_TICKS else IDLE_RETRY_TICKS
        h.idleEpoch = job.supplyEpoch
        h.noWork = true
        if (p.farCell != NO_POS && h.farSince == Long.MAX_VALUE) h.farSince = level.gameTime
        if (moveSpot != NO_POS) return
        // Normal moves wait for both hands; a far-cell hand may move the carrier on while the other keeps working.
        if (hands.any { !it.noWork || it.stage != Stage.HOME }) {
            moveWhileWorking(level, job, h)
            return
        }
        if (carrierTrapped(level, job)) return
        breakLiveLock(job)
        // An unload-only walk places nothing: while another hand holds blocks for a far cell, that cell goes first.
        val farHold = othersHoldForFar(null)
        if (!farHold && unloadWalk(level, job)) return
        // Far work first: that move also takes the body off the cells it blocks. A step-aside alone builds nothing.
        val older = oldestFarHand(farHold)
        // The user's rule: a chain of idle Clawhods brings the item, and the carrier stays.
        if (older != null && requestRelay(level, job, older)) return
        // A courier or a brigade is on its way: a tour stop or a cell move would take the carrier off its spot.
        if (older != null && waitsForHelp()) return
        if (tourMove(level, job)) return
        if (older != null && askMove(level, job, older)) return
        if (farHold && unloadWalk(level, job)) return
        if (entityBlocks(level, job)) return
        if (carrierInWay(level, job)) return
        if (stepOutForOthers(level, job)) return
        if (older == null && zoneRunsDry(job)) return
        if (older == null && retryGivenUp(job)) return
        if (older == null) reportIdle(level, job, h)
    }

    /**
     * Zone split: carrier n of k takes the n-th slab of the plan box along its longer side, so the carriers of one job
     * walk apart. Carriers rank by Clawhod id; the slabs change when a carrier joins or leaves.
     */
    private fun updateZone(job: BuildJob) {
        var count = 1
        var rank = 0
        if (carrierId != null) {
            for (i in jobPeers.indices) {
                val peer = jobPeers[i]
                if (peer.carrierId == null || peer.carrierFell) continue
                count++
                if (peer.id < id) rank++
            }
        }
        if (count == zoneCount && rank == zoneIndex) return
        zoneCount = count
        zoneIndex = rank
        if (count <= 1) return
        val box = job.planBox()
        zoneXAxis = box.xSpan >= box.zSpan
        val min = if (zoneXAxis) box.minX() else box.minZ()
        val span = if (zoneXAxis) box.xSpan else box.zSpan
        zoneLo = zoneSlabStart(min, span, rank, count)
        zoneHi = zoneSlabStart(min, span, rank + 1, count) - 1
        say(job, ClawhodWhy.ZONE, rank) {
            "zone ${rank + 1} of $count: ${if (zoneXAxis) "x" else "z"} $zoneLo..$zoneHi; far cells outside it wait while it has work"
        }
    }

    /** A far cell outside this carrier's zone, while the zone has far work. */
    private fun outsideZone(packed: Long): Boolean {
        if (zoneCount <= 1 || level.gameTime < zoneDryUntil) return false
        val c = if (zoneXAxis) BlockPos.getX(packed) else BlockPos.getZ(packed)
        return c < zoneLo || c > zoneHi
    }

    /** Every pass found no far cell in the zone: far cells anywhere count for [ZONE_DRY_TICKS]. True when it starts. */
    private fun zoneRunsDry(job: BuildJob): Boolean {
        if (zoneCount <= 1 || level.gameTime < zoneDryUntil) return false
        zoneDryUntil = level.gameTime + ZONE_DRY_TICKS
        for (h in hands) {
            h.pick.restartSearch()
            h.resetIdle()
        }
        say(job, ClawhodWhy.ZONE_DRY, zoneIndex) {
            "no far cell left in zone ${zoneIndex + 1} of $zoneCount; far cells anywhere count for ${ZONE_DRY_TICKS / TICKS_PER_SECOND} s"
        }
        return true
    }

    /**
     * No far cell anywhere, and only given-up cells left: no progress can clear them, so after [FAR_RETRY_TICKS] of
     * this the hands try them again (m1 run3: three carriers idle for 14 min on 17 given-up and waiting cells).
     */
    private fun retryGivenUp(job: BuildJob): Boolean {
        if (farGivenUp.isEmpty()) return false
        val now = level.gameTime
        if (farRetryAt == Long.MIN_VALUE) farRetryAt = now + FAR_RETRY_TICKS
        if (now < farRetryAt) return false
        farRetryAt = Long.MIN_VALUE
        val cells = farGivenUp.size
        val it = farGivenUp.iterator()
        while (it.hasNext()) {
            val cell = it.nextLong()
            if (farRetries.addTo(cell, 1) + 1 < FAR_RETRY_MAX) continue
            farRetries.remove(cell)
            say(job, ClawhodWhy.CELL_UNREACHABLE, BlockPos.getX(cell) xor BlockPos.getZ(cell)) {
                "cell ${BlockPos.of(cell).toShortString()} stayed out of reach through $FAR_RETRY_MAX retries with no job progress; " +
                    "it stays open and the hands try it again"
            }
        }
        farGivenUp.clear()
        farTrips.clear()
        supplyTrips.clear()
        for (h in hands) {
            h.pick.restartSearch()
            h.resetIdle()
        }
        say(job, ClawhodWhy.FAR_RETRY, cells) { "no far cell left but $cells given up with no job progress; the hands try them again" }
        return true
    }

    /** The hand that waits longest on a far cell, but one with an unload due while another holds for far work. */
    private fun oldestFarHand(farHold: Boolean): Hand? {
        var best: Hand? = null
        for (h in hands) {
            if (h.pick.farCell == NO_POS || farHold && h.unloadDue) continue
            if (best == null || h.farSince < best.farSince) best = h
        }
        return best
    }

    /**
     * An entity stands in a cell the hands want: logs which one, once per change. When it is the carrier itself,
     * the carrier steps to a floor that keeps the cell in reach (furthest first). True when the carrier was sent.
     */
    private fun entityBlocks(level: ServerLevel, job: BuildJob): Boolean {
        val h = hands.firstOrNull { it.pick.reportTally().has(WhyNot.ENTITY_IN_CELL) } ?: return false
        val cell = h.pick.reportTally().firstPosOf(WhyNot.ENTITY_IN_CELL)
        val blocker = level.getEntities(null as Entity?, AABB(cell)) { it.blocksBuilding && !it.isSpectator }.firstOrNull()
            ?: return false
        val walker = carrier(level)
        val own = walker != null && (blocker === walker || blocker.uuid == walker.uuid)
        say(job, ClawhodWhy.ENTITY_BLOCKS, blocker.id) {
            val who = when {
                own -> "its own carrier"
                blocker is Player -> "the player ${blocker.gameProfile.name}"
                else -> "a ${BuiltInRegistries.ENTITY_TYPE.getKey(blocker.type)}"
            }
            "cell ${cell.toShortString()} waits: $who stands in it"
        }
        if (!own) {
            // MineColonies: no builder stands in its own build. A job peer's idle carrier steps out for this cell.
            val peer = jobPeers.firstOrNull { it.carrier(level) === blocker } ?: return false
            if (peer.hands.any { it.tasks.isNotEmpty() } || peer.relay != null || peer.postFor != null) return false
            return peer.stepAside(level, job, cell, null)
        }
        return stepAside(level, job, cell, h)
    }

    /** Sends this Clawhod's carrier out of [cell] to a floor that still reaches it. True when the step is handled. */
    private fun stepAside(level: ServerLevel, job: BuildJob, cell: BlockPos, h: Hand?): Boolean {
        val ready = readyCarrier(level, job, "the carrier stands in cell ${cell.toShortString()}") ?: return true
        clearFor(ready, job)
        remember(BlockPos.offset(walkerBase(ready), 0, -1, 0))
        val other = hands.firstOrNull { it !== h && it.pick.farCell != NO_POS }?.pick?.farCell ?: NO_POS
        val spot = findSpot(level, job, cell.asLong(), NO_POS, other, cell.y)
        if (spot == NO_POS) {
            say(job, ClawhodWhy.NO_WORK_POSITION) { "no floor for the carrier to step aside to from cell ${cell.toShortString()}${rejectNote()}" }
            return true
        }
        sendCarrier(ready, spot)
        say(job, ClawhodWhy.CARRIER_STEP_ASIDE, BlockPos.getX(spot) xor BlockPos.getZ(spot)) {
            "the carrier steps aside to ${BlockPos.of(spot).toShortString()} out of cell ${cell.toShortString()}${spotNote(job, spot)}"
        }
        return true
    }

    /**
     * Tool passes in a build job, as in mining (the user's rule): a tool hand with no cut left for its tool swaps
     * at a supply in reach to a tool for a cut that is left; with none, the rest pass breaks the rest, with a
     * pickaxe from a supply when there is one. True when the hand flew.
     */
    private fun passSwap(level: ServerLevel, job: BuildJob, h: Hand): Boolean {
        val tool = h.tool()
        if (tool.isEmpty || h.passes.otherCount == 0 || h.passes.restPass) return false
        val actor = job.actor(level)
        val usable = { pos: BlockPos -> reaches(pos.asLong()) && mayEdit(level, actor, pos) }
        val skip = { pos: BlockPos, item: Item -> h.refuses(item) || job.toolStockLeft(level, pos, item, h.workerId) <= 0 }
        val next = h.passes.firstFor { bestToolIn(level, job.supplies, it, matchOnly = true, usable = usable, skip = skip) }
        if (next != null) {
            h.passes.startPass()
            say(h, job, ClawhodWhy.TOOL_PASS, BuildLog.itemId(next.item)) {
                "no cut in reach is for its ${BuildLog.itemName(tool.item)}; swaps to a ${BuildLog.itemName(next.item)} at ${next.pos.toShortString()}"
            }
            return toolTrip(job, h, next)
        }
        if (walkForTool(level, job, h, actor, skip)) return true
        val sample = h.passes.other(0)
        h.passes.startRest()
        h.restEpoch = job.supplyEpoch
        val pick = if (sample != null && tool.item !is PickaxeItem) {
            bestToolIn(level, job.supplies, sample, matchOnly = false, usable = usable, skip = skip)?.takeIf { it.item is PickaxeItem }
        } else {
            null
        }
        say(h, job, ClawhodWhy.REST_PASS) {
            "no supply in reach has a tool for the cuts left; the rest pass breaks them" +
                if (pick != null) " with a pickaxe from ${pick.pos.toShortString()}" else ""
        }
        h.resetIdle()
        return pick != null && toolTrip(job, h, pick)
    }

    /**
     * The user's rule: the right tool for the cuts left is only in a job supply out of reach, so the carrier walks
     * there (a tool fetch, not a relay); the hand swaps on the next pass. True while that walk runs or was sent.
     */
    private fun walkForTool(level: ServerLevel, job: BuildJob, h: Hand, actor: ServerPlayer, skip: (BlockPos, Item) -> Boolean): Boolean {
        if (moveSpot != NO_POS) return waitForWalk(level, job, h)
        val walker = carrier(level) ?: return false
        val far = h.passes.firstFor { bestToolIn(level, job.supplies, it, matchOnly = true, usable = { pos -> mayEdit(level, actor, pos) }, skip = skip) }
            ?: return false
        // The walker walks for another Clawhod on its body: wait for it rather than fall back to the pickaxe.
        if (carrierWalks(walker)) return waitForWalk(level, job, h)
        return askMoveToSupply(level, job, far.pos, "take a ${BuildLog.itemName(far.item)}") && waitForWalk(level, job, h)
    }

    /** The hand waits at home, as an idle hand does, while the carrier walks. Returns true. */
    private fun waitForWalk(level: ServerLevel, job: BuildJob, h: Hand): Boolean {
        h.idleUntil = level.gameTime + IDLE_RETRY_TICKS
        h.idleEpoch = job.supplyEpoch
        return true
    }

    /** Sends [h] to fetch the tool at [source]; its tool goes back there. Returns true. */
    private fun toolTrip(job: BuildJob, h: Hand, source: ToolSource): Boolean {
        h.dropWork()
        h.supply = source.pos
        h.fetchItem = source.item
        h.fetchCount = 1
        job.claimFetch(h.workerId, source.pos, source.item, 1)
        h.pos.set(gem)
        h.stage = Stage.FETCH
        fly(h, source.pos)
        return true
    }

    private fun takeWork(job: BuildJob, h: Hand) {
        busyEpoch++
        relayBackoff = NO_SIG
        h.passes.clearOthers()
        val p = h.pick
        h.note.clear()
        h.farSince = Long.MAX_VALUE
        for (other in hands) other.noWork = false
        triedCount = 0
        tasksSinceMove += p.tasks.size
        lastActiveTick = level.gameTime
        h.unloadDue = false
        h.fetchMove = -1
        h.lastWorkMove = movesSent
        h.supportHolding = false
        h.unusedStock = null
        h.tasks.addAll(p.tasks)
        h.supply = p.supply
        h.fetchItem = p.fetchItem
        h.fetchCount = p.fetchCount
        h.extraSupply = p.extraSupply
        h.extraItem = p.extraItem
        h.extraCount = p.extraCount
        h.kitLeg = p.kitLeg
        h.cutChain = false
        // A chained cut flies on from the cell it just cut.
        if (h.stage == Stage.HOME) h.pos.set(gem)
        say(h, job, ClawhodWhy.WORK_TAKEN, h.tasks.size) {
            val first = h.tasks.peekFirst()
            "took ${h.tasks.size} ${first?.kind} task(s) from ${first?.pos?.toShortString()}; " +
                "fetch=${h.fetchItem?.let { BuildLog.itemName(it) }} x${h.fetchCount}"
        }
        val from = h.supply
        if (from != null) {
            h.fetchItem?.let { job.claimFetch(h.workerId, from, it, h.fetchCount) }
            h.stage = Stage.FETCH
            fly(h, from)
        } else {
            goToTask(h)
        }
    }

    private fun arrive(level: ServerLevel, job: BuildJob, h: Hand) {
        when (h.stage) {
            Stage.FETCH -> if (lidReady(h)) fetch(level, job, h)
            Stage.CELL -> work(level, job, h)
            Stage.UNLOAD -> if (lidReady(h)) unloadAt(level, job, h)
            Stage.RETURN -> h.stage = Stage.HOME
            Stage.LOOSE -> looseArrive(h, idle = false)
            Stage.HOME, Stage.HANDOFF -> Unit
        }
    }

    @Suppress("ReturnCount") // One return per fetch outcome reads clearer than nested branches.
    private fun fetch(level: ServerLevel, job: BuildJob, h: Hand) {
        job.releaseFetch(h.workerId)
        val from = h.supply ?: return goToTask(h)
        val item = h.fetchItem ?: return goToTask(h)
        if (!reaches(from.asLong())) {
            say(h, job, ClawhodWhy.NO_SUPPLY_IN_REACH) { "supply ${from.toShortString()} left the reach before the fetch; tasks dropped" }
            // A stock fetch that never took a block may try again in the same stock-up.
            if (h.tasks.isEmpty() && item === h.stockedItem) {
                h.stocked = false
                h.stockedItem = null
            }
            return dropAndReturn(job, h)
        }
        val container = HopperBlockEntity.getContainerAt(level, from)
        // The user's rule: every take runs the block permission check, as every break and place does.
        if (container != null && !mayEdit(level, job.actor(level), from)) {
            say(h, job, ClawhodWhy.SUPPLY_REFUSED, BuildLog.itemId(item)) {
                "supply ${from.toShortString()} refused: ${BuildLog.permission(level, job.actor(level), from, null, null)}; its cells wait"
            }
            h.refusal.refuse(item, job.supplyEpoch, h.heldBlock(), h.heldCount())
            return dropAndReturn(job, h)
        }
        if (isToolItem(item)) return fetchJobTool(level, job, h, item, from, container)
        // Before depositOthers: the hand keeps the pot or cake that this extra goes into.
        if (h.kitLeg) return fetchKitExtra(level, job, h, item, from, container)
        if (container != null) depositOthers(h, container, item)
        if (item == Items.BUCKET) {
            val free = h.slots.any { it.isEmpty }
            if (container == null || !free || !container.takeItems(Items.BUCKET, 1)) return missAll(level, job, h, item, from)
            pickupInsert(h.slots, ItemStack(Items.BUCKET), 1)
            be.handsChanged()
            return goToTask(h)
        }
        val stock = container?.countOf(item) ?: 0
        val firstCost = h.tasks.peekFirst()?.cost?.count ?: 1
        if (container != null && stock < firstCost) {
            // Another hand took the stock since this one set out: its cells go back, and it picks again.
            say(h, job, ClawhodWhy.SUPPLY_EMPTIED, BuildLog.itemId(item)) {
                "supply ${from.toShortString()} has $stock ${BuildLog.itemName(item)} left, under the $firstCost needed; picks again"
            }
            h.resetIdle()
            return dropAndReturn(job, h)
        }
        val want = minOf(h.fetchCount, stock)
        val taken = if (want > 0) h.hold(ItemStack(item, want)) else 0
        if (taken <= 0 || container == null || !container.takeItems(item, taken)) {
            if (taken > 0) h.takeMany(taken)
            if (stock == 0) return missAll(level, job, h, item, from)
            say(h, job, ClawhodWhy.FETCH_REFUSED, BuildLog.itemId(item)) {
                "supply ${from.toShortString()} has $stock ${BuildLog.itemName(item)} but the hand took $taken " +
                    "(holds ${h.heldBlock()} x${h.heldCount()}, slot room ${h.capacity(Block.byItem(item))}); " +
                    "its cells wait until the supplies or the hand change"
            }
            h.refusal.refuse(item, job.supplyEpoch, h.heldBlock(), h.heldCount())
            if (item == stockItem && hands.all { it.stocked || it.refuses(item) }) endStock()
            return dropAndReturn(job, h)
        }
        if (h.tasks.isEmpty()) h.fetchMove = movesSent
        trimToHeld(job, h, h.heldCount())
        if (h.extraItem != null) startKitLeg(job, h) else goToTask(h)
    }

    /** Sends [h], which holds the base of a two-item cell, to the supply of the extra. */
    private fun startKitLeg(job: BuildJob, h: Hand) {
        val from = h.extraSupply
        val item = h.extraItem
        h.extraSupply = null
        h.extraItem = null
        if (from == null || item == null || h.tasks.isEmpty()) return goToTask(h)
        h.supply = from
        h.fetchItem = item
        h.fetchCount = h.extraCount
        h.extraCount = 0
        h.kitLeg = true
        job.claimFetch(h.workerId, from, item, h.fetchCount)
        h.stage = Stage.FETCH
        fly(h, from)
    }

    /** Takes the extra of a two-item cell into a free slot, as a bucket goes in: the base block stays held. */
    private fun fetchKitExtra(level: ServerLevel, job: BuildJob, h: Hand, item: Item, from: BlockPos, container: Container?) {
        h.kitLeg = false
        val need = h.fetchCount
        val stock = container?.countOf(item) ?: 0
        if (stock == 0) return missAll(level, job, h, item, from)
        if (stock < need) {
            say(h, job, ClawhodWhy.SUPPLY_EMPTIED, BuildLog.itemId(item)) {
                "supply ${from.toShortString()} has $stock ${BuildLog.itemName(item)} left, under the $need needed; picks again"
            }
            h.resetIdle()
            return dropAndReturn(job, h)
        }
        // Into the hand first, then out of the supply, so a failed take leaves nothing to drop.
        val put = if (container != null && h.hasRoomFor(item, need)) pickupInsert(h.slots, ItemStack(item, need), need) else 0
        if (put < need || container == null || !container.takeItems(item, need)) {
            if (put > 0) h.take(item, put)
            say(h, job, ClawhodWhy.FETCH_REFUSED, BuildLog.itemId(item)) {
                "the hand has no slot for $need ${BuildLog.itemName(item)} beside ${h.heldBlock()}; its cell waits"
            }
            h.refusal.refuse(item, job.supplyEpoch, h.heldBlock(), h.heldCount())
            return dropAndReturn(job, h)
        }
        be.handsChanged()
        goToTask(h)
    }

    /** A job hand whose tool broke takes the [item] tool the pick chose. */
    private fun fetchJobTool(level: ServerLevel, job: BuildJob, h: Hand, item: Item, from: BlockPos, container: Container?) {
        if (container == null || container.countOf(item) == 0) return missAll(level, job, h, item, from)
        val first = h.tool().isEmpty
        val why = takeToolInto(h, container, item)
        if (why != null) {
            say(h, job, ClawhodWhy.FETCH_REFUSED, BuildLog.itemId(item)) { "tool ${BuildLog.itemName(item)} at ${from.toShortString()} not taken: $why" }
            h.refusal.refuse(item, job.supplyEpoch, h.heldBlock(), h.heldCount())
            return dropAndReturn(job, h)
        }
        if (first) h.passes.startPass()
        say(h, job, ClawhodWhy.TOOL_FETCH, BuildLog.itemId(item)) { "takes a ${BuildLog.itemName(item)} from ${from.toShortString()}" }
        goToTask(h)
    }

    /**
     * Takes one [item] tool from [container] into a free slot of [h]; a tool the hand held goes back first.
     * Returns null, or why it took none.
     */
    private fun takeToolInto(h: Hand, container: Container, item: Item): String? {
        val slots = h.slots
        val old = h.workSlot()
        if (old >= 0) {
            val rest = HopperBlockEntity.addItem(null, container, slots[old], null)
            slots[old] = rest
            if (!rest.isEmpty) {
                be.handsChanged()
                return "no room in the chest for the tool it holds"
            }
        }
        val free = slots.indexOfFirst { it.isEmpty }
        if (free < 0) return "no free slot in the hand"
        val tool = container.takeTool(item)
        if (tool.isEmpty) return "the chest has no ${BuildLog.itemName(item)} now"
        slots[free] = tool
        h.setCarried(free, false)
        be.handsChanged()
        return null
    }

    /** Puts what the hand holds other than [keep] and its tool in [container] before a fetch, so the slots are free. */
    private fun depositOthers(h: Hand, container: Container, keep: Item) {
        val slots = h.slots
        var changed = false
        for (i in slots.indices) {
            val stack = slots[i]
            if (!h.isCargo(i) || stack.`is`(keep) && !stack.hasTag()) continue
            slots[i] = HopperBlockEntity.addItem(null, container, stack, null)
            changed = true
        }
        if (changed) be.handsChanged()
    }

    private fun work(level: ServerLevel, job: BuildJob, h: Hand) {
        val t = h.tasks.peekFirst() ?: return if (h.cutChain) chainWork(level, job, h) else flyHome(h)
        // A placed block ends the reservation while the hand still plays its clip: that is no lost cell.
        if (!h.placeDone && !job.isReservedBy(t.cell, h.workerId)) {
            say(h, job, ClawhodWhy.RESERVATION_LOST) { "cell ${t.pos.toShortString()} no longer reserved for this hand; next task" }
            return nextTask(h)
        }
        if (!h.placeDone && !reaches(t.pos.asLong())) {
            say(h, job, ClawhodWhy.TASK_OUT_OF_REACH) { "${t.kind} cell ${t.pos.toShortString()} left the reach (the carrier moved); released" }
            job.release(t.cell, h.workerId)
            return nextTask(h)
        }
        val actor = job.actor(level)
        when (t.kind) {
            TaskKind.PLACE, TaskKind.FIX -> if (!placeDwell(level, job, h, t)) return
            TaskKind.SCOOP -> scoop(level, job, h, t)
            TaskKind.CUT -> {
                if (h.punchCell != t.cell && !cutFits(level, actor, t, h.tool())) return cutWaits(level, job, h, t)
                if (!punch(level, h, t, h.tool())) return
                when (job.cut(level, actor, h, t)) {
                    CutResult.NOT_NOW -> return waitHere(h)
                    CutResult.CUT -> {
                        h.pick.lastCut = t.state.block
                        looseAt = 0L
                    }
                    CutResult.UNLOAD -> return cutUnload(level, job, h, t)
                    CutResult.DROPPED -> Unit
                }
            }
        }
        if (h.tasks.size == 1 && stockItem == null && chainsOn(t.kind, !h.tool().isEmpty, h.heldCount())) {
            h.clearPlace()
            h.tasks.pollFirst()
            h.cutChain = true
            return chainWork(level, job, h)
        }
        nextTask(h)
    }

    /**
     * The user's rule: the tool hand goes from cut to cut, and home only to swap tools or when it has no next block.
     * A hand with blocks left goes from place to place the same way: the trip home and out cost more than the place.
     * A search that is not done yet goes on next tick while the hand waits at the cell.
     */
    private fun chainWork(level: ServerLevel, job: BuildJob, h: Hand) {
        val p = h.pick
        if (job.isReady && stockItem == null) {
            if (job.outOfPicks()) return waitHere(h)
            if (job.pick(level, job.actor(level), h, p)) return takeWork(job, h)
            if (!p.searchedAll) return waitHere(h)
        }
        flyHome(h)
    }

    /**
     * PLACE and FIX keep the hand at the cell for the client's "place" clip: the block goes in at the press
     * ([placeWait]) and the hand leaves when the clip ends ([placeHold]). True when the task is done.
     */
    private fun placeDwell(level: ServerLevel, job: BuildJob, h: Hand, t: BuildTask): Boolean {
        val now = level.gameTime
        if (h.placeSince == NO_TICK) h.placeSince = now
        if (!h.placeDone) {
            val wait = placeWait(now - h.placeSince)
            if (wait > 0) {
                h.arriveAt = now + wait
                return false
            }
            val actor = job.actor(level)
            // A walker may walk into a cell after the pick reserved it; a block put there lifts its body onto the build.
            if (t.kind == TaskKind.PLACE && walkerHolds(job, t.pos)) {
                say(h, job, ClawhodWhy.CARRIER_IN_WAY, t.pos.hashCode()) {
                    "a walker's body or stand spot holds cell ${t.pos.toShortString()} now; the cell goes back to the job"
                }
                job.release(t.cell, h.workerId)
                return true
            }
            pocketAtPlace(level, job, h, t)?.let { return it }
            if (t.kind == TaskKind.PLACE) {
                if (job.place(level, actor, h, t) == PlaceResult.NOT_NOW) {
                    waitHere(h)
                    return false
                }
            } else {
                job.fix(level, actor, h, t)
            }
            h.placeDone = true
            h.placedSinceSwap = true
        }
        val hold = placeHold(now - h.placeSince)
        if (hold > 0) {
            h.arriveAt = now + hold
            return false
        }
        return true
    }

    private fun cutUnload(level: ServerLevel, job: BuildJob, h: Hand, t: BuildTask) {
        say(h, job, ClawhodWhy.CUT_UNLOAD) {
            "yield of ${t.pos.toShortString()} does not fit with what the hand holds (${h.heldBlock()} x${h.heldCount()}); unloads first"
        }
        h.tasks.pollFirst()
        job.release(t.cell, h.workerId)
        h.releaseTasks(job)
        startUnload(level, job, h)
    }

    /** The cap on floating drops, as in mining, over both hands. */
    private fun cutFits(level: ServerLevel, actor: ServerPlayer, t: BuildTask, tool: ItemStack): Boolean {
        val state = level.getBlockState(t.pos)
        if (state.isAir) return true
        return looseFits(Block.getDrops(state, level, t.pos, level.getBlockEntity(t.pos), actor, tool), null)
    }

    /** Too much floats in reach: a hand with items unloads, an empty one goes home to collect. */
    private fun cutWaits(level: ServerLevel, job: BuildJob, h: Hand, t: BuildTask) {
        if (h.hasCargo()) return cutUnload(level, job, h, t)
        say(h, job, ClawhodWhy.CUT_UNLOAD) {
            "the floating drops in reach and the drops of ${t.pos.toShortString()} do not fit in the hands; collects first"
        }
        h.tasks.pollFirst()
        job.release(t.cell, h.workerId)
        h.releaseTasks(job)
        // A tool hand cannot collect: it waits for the free hand, as an idle hand does.
        if (!h.tool().isEmpty) {
            h.idleUntil = level.gameTime + IDLE_RETRY_TICKS
            h.idleEpoch = job.supplyEpoch
        }
        flyHome(h)
    }

    private fun scoop(level: ServerLevel, job: BuildJob, h: Hand, t: BuildTask) {
        val slots = h.slots
        val i = slots.indexOfFirst { it.`is`(Items.BUCKET) }
        // The filled bucket needs the emptied slot or a free one, or it would have to drop.
        if (i < 0 || (slots[i].count > 1 && slots.none { it.isEmpty })) {
            job.release(t.cell, h.workerId)
            return
        }
        val bucket = slots[i].split(1)
        if (slots[i].isEmpty) slots[i] = ItemStack.EMPTY
        val filled = job.scoop(level, job.actor(level), h, t, bucket)
        for (stack in h.holdPickups(listOf(filled))) Block.popResource(level, t.pos, stack)
    }

    /**
     * The user's rule: a hand breaks a block as a player with [tool] (empty: a bare hand) would, punch by punch, with
     * the vanilla cracks and hit sounds. True once the block is ready to break (or is gone, so the cut sees that).
     */
    private fun punch(level: ServerLevel, h: Hand, t: BuildTask, tool: ItemStack = ItemStack.EMPTY): Boolean {
        val pos = t.pos
        if (!level.isLoaded(pos)) return true
        val state = level.getBlockState(pos)
        if (state.isAir) return endPunch(level, h)
        if (h.punchCell != t.cell || h.punchState !== state) {
            endPunch(level, h)
            h.punchCell = t.cell
            h.punchState = state
            h.punchPos = pos
            h.punchTicks = 0
            h.punchSent = -1
            h.punchTotal = breakTicksWith(level, pos, state, tool)
            be.setHandTarget(h.index, pos.asLong(), punch = true)
        }
        if (h.punchTotal < 0) return endPunch(level, h)
        if (h.punchTicks % PUNCH_TICKS == 0) {
            val sound = state.soundType
            level.playSound(null, pos, sound.hitSound, SoundSource.BLOCKS, (sound.volume + 1f) / HIT_VOLUME_DIVISOR, sound.pitch * HIT_PITCH)
        }
        h.punchTicks++
        if (h.punchTicks >= h.punchTotal) return endPunch(level, h)
        val stage = punchStage(h.punchTicks, h.punchTotal)
        if (stage != h.punchSent) {
            h.punchSent = stage
            level.destroyBlockProgress(breakerId(h), pos, stage)
        }
        waitHere(h)
        return false
    }

    /** Clears the cracks of a punch in progress. Returns true. */
    private fun endPunch(level: ServerLevel, h: Hand): Boolean {
        val pos = h.punchPos
        if (pos != null && h.punchSent >= 0) level.destroyBlockProgress(breakerId(h), pos, -1)
        h.punchPos = null
        h.punchCell = NO_POS
        h.punchState = null
        h.punchSent = -1
        return true
    }

    // Negative, so it never matches a player's entity id: the server sends the cracks to every player.
    private fun breakerId(h: Hand): Int = -1 - ((be.workerId.hashCode() and Int.MAX_VALUE) % BREAKER_IDS) * CLAWHOD_HANDS - h.index

    private fun waitHere(h: Hand) {
        h.arriveAt = level.gameTime + 1
    }

    /** Takes the hand to a supply in reach to empty it; with none, asks the carrier to go near one. */
    private fun startUnload(level: ServerLevel, job: BuildJob, h: Hand) {
        val to = unloadTarget(level, job, h)
        if (to == null) {
            flyHome(h)
            h.idleUntil = level.gameTime + IDLE_RETRY_TICKS
            h.idleEpoch = job.supplyEpoch
            say(h, job, ClawhodWhy.NO_SUPPLY_IN_REACH) { "the hand must unload but no linked supply is in reach" }
            h.noWork = true
            // Round 10: HOLD_FOR_FAR came back at the next look, so the unload walk never went out.
            h.unloadDue = true
            // Leftovers walk the carrier away from the other hand's work only when that work outlasts a supply trip.
            val othersWork = hands.any { it !== h && (!it.noWork || it.stage != Stage.HOME) }
            if (moveSpot != NO_POS || othersHoldForFar(h) || (othersWork && !othersWorkFullStock(h))) return
            askMoveToSupply(level, job, nearestSupply(level, job, null), "unload")
            return
        }
        if (h.stage == Stage.HOME) h.pos.set(gem)
        h.unloadDue = false
        h.supportHolding = false
        h.pick.lastCut = null
        h.supply = to
        h.stage = Stage.UNLOAD
        say(h, job, ClawhodWhy.UNLOAD) { "unloads at ${to.toShortString()}" }
        fly(h, to)
    }

    /** A supply in reach with room for the hand's first stack, one that holds it first; null when none has room. */
    private fun unloadTarget(level: ServerLevel, job: BuildJob, h: Hand): BlockPos? {
        val first = h.firstCargo() ?: return null
        var roomy: BlockPos? = null
        for (pos in job.supplies) {
            if (!level.isLoaded(pos) || !reaches(pos.asLong())) continue
            val container = HopperBlockEntity.getContainerAt(level, pos) ?: continue
            if (container.roomFor(first) > 0) {
                if (container.holdsSame(first)) return pos
                if (roomy == null) roomy = pos
            }
        }
        return roomy
    }

    // The user's rule: carried items never drop. What no supply in reach takes (full, or the carrier walked the
    // supply away) stays in the hand, and startUnload tries another supply or waits and asks the carrier to move.
    private fun unloadAt(level: ServerLevel, job: BuildJob, h: Hand) {
        val at = h.supply ?: return flyHome(h)
        val slots = h.slots
        var kept: ItemStack? = null
        for (i in slots.indices) {
            if (!h.isCargo(i)) continue
            slots[i] = depositInReach(job, slots[i])
            if (!slots[i].isEmpty && kept == null) kept = slots[i]
        }
        be.handsChanged()
        val left = kept ?: return flyHome(h)
        say(h, job, ClawhodWhy.SUPPLY_FULL, BuildLog.itemId(left.item)) {
            "${left.count} ${BuildLog.itemName(left.item)} fit in no supply in reach of ${at.toShortString()}; the hand keeps them"
        }
        startUnload(level, job, h)
    }

    private fun missAll(level: ServerLevel, job: BuildJob, h: Hand, item: Item, from: BlockPos) {
        if (item == stockItem) endStock()
        say(h, job, ClawhodWhy.FETCH_MISSED, BuildLog.itemId(item)) {
            "fetch of ${BuildLog.itemName(item)} at ${from.toShortString()} failed; ${BuildLog.supplyReport(level, job.supplies, item)}"
        }
        for (t in h.tasks) job.missed(t.cell, h.workerId, item)
        h.clearPlace()
        h.tasks.clear()
        flyHome(h)
    }

    /** Releases the batch tail that the held count cannot pay for. */
    private fun trimToHeld(job: BuildJob, h: Hand, held: Int) {
        var paid = 0
        val it = h.tasks.iterator()
        while (it.hasNext()) {
            val t = it.next()
            val cost = t.cost?.count ?: 0
            if (paid + cost <= held) {
                paid += cost
                continue
            }
            job.release(t.cell, h.workerId)
            it.remove()
        }
    }

    private fun dropAndReturn(job: BuildJob, h: Hand) {
        h.releaseTasks(job)
        flyHome(h)
    }

    private fun nextTask(h: Hand) {
        h.clearPlace()
        h.tasks.pollFirst()
        goToTask(h)
    }

    private fun goToTask(h: Hand) {
        val t = h.tasks.peekFirst() ?: return flyHome(h)
        h.stage = Stage.CELL
        fly(h, t.pos)
    }

    private fun fly(h: Hand, to: BlockPos, looseId: Int = ClawhodBlockEntity.NO_LOOSE) {
        closeLid(h)
        endPunch(level, h)
        if (!worldCentre(to, target)) target.set(h.pos)
        h.arriveAt = level.gameTime + flightTicks(h.pos.distance(target))
        h.pos.set(target)
        h.at = to.asLong()
        be.setHandTarget(h.index, to.asLong(), looseId = looseId)
    }

    private fun flyHome(h: Hand) {
        closeLid(h)
        h.looseItem = null
        h.mineTask = null
        h.cutChain = false
        if (h.stage == Stage.HOME || h.stage == Stage.RETURN) return
        endPunch(level, h)
        h.stage = Stage.RETURN
        h.supply = null
        h.arriveAt = level.gameTime + flightTicks(h.pos.distance(gem))
        h.pos.set(gem)
        h.at = NO_POS
        be.setHandTarget(h.index, NO_POS)
    }

    private fun refreshGem(level: ServerLevel) {
        val p = be.blockPos
        val facing = be.blockState.getValue(ClawhodBlock.FACING)
        gem.setClawhodGem(p, facing)
        val ship = level.getShipManagingPos(p)
        ship?.shipToWorld?.transformPosition(gem)
        // VS2 gives m/s; the gem velocity is in blocks a tick.
        if (ship == null) gemVel.zero() else ship.pointVelocity(gem, gemVel).mul(1.0 / TICKS_PER_SECOND)
        mineFacing.setClawhodFacingWorld(facing, ship?.shipToWorld)
        // The reach is measured in the scale of the ship that carries the Clawhod (the walker's body).
        // VS2 scaling is uniform, so one axis gives it.
        carrierScale = ship?.transform?.shipToWorldScaling?.x() ?: 1.0
        reachNow = CLAWHOD_REACH * carrierScale
        // A home hand is at the gem; else a trip times its flight from the world origin (after a load) or a stale gem.
        for (h in hands) refreshHandEnd(h)
    }

    /** Moves [h]'s leg end with its frame: the gem with this ship, a ship cell with that ship. World cells stay. */
    private fun refreshHandEnd(h: Hand) {
        if (h.stage == Stage.HOME || h.stage == Stage.RETURN || h.at == NO_POS) {
            h.pos.set(gem)
            return
        }
        val item = h.looseItem
        // A deck carries the item on from the world cell it lay in when the hand set out.
        if (item != null && item.isAlive && jobShip() != null) {
            h.pos.set(item.x, item.y, item.z)
            return
        }
        handCell.set(h.at)
        if (!level.isBlockInShipyard(handCell) || worldCentre(handCell, h.pos)) return
        // VS deletes a ship when its last block breaks: the hand keeps its last world point, and a hand with no task goes home.
        if (h.tasks.isEmpty() && !h.relaying) flyHome(h)
    }

    /**
     * World centre of the block at [pos]; a supply may sit on a ship. False, and [out] unchanged, when [pos] is in the
     * shipyard but its ship is gone: the raw shipyard point is millions of blocks out.
     */
    private fun worldCentre(pos: BlockPos, out: Vector3d): Boolean {
        val ship = if (level.isBlockInShipyard(pos)) level.getShipManagingPos(pos) ?: return false else null
        out.set(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
        ship?.shipToWorld?.transformPosition(out)
        return true
    }

    private fun reaches(packed: Long): Boolean {
        scratch.set(packed)
        if (!level.isBlockInShipyard(scratch)) return withinReach(gem.x, gem.y, gem.z, scratch.x, scratch.y, scratch.z, reachNow)
        return worldCentre(scratch, target) && target.distanceSquared(gem) <= reachNow * reachNow
    }

    /** The gem's velocity against [frame] (null: the world), in [gemRel]: the cells of a moving ship move with it. */
    private fun gemVelIn(frame: Ship?): Vector3dc =
        if (frame == null) gemVel
        else gemRel.setDeckVelocity(gem, gemVel, frame.velocity, frame.angularVelocity, frame.transform.positionInWorld)

    private fun moves(v: Vector3dc): Boolean = v.lengthSquared() > MOVING_GEM_SPEED * MOVING_GEM_SPEED

    /** The gem moves against the plan: a carrier that stands on the deck of a moving plan ship does not. */
    private fun gemMoves(job: BuildJob): Boolean = moves(gemVelIn(job.planShip(level)))

    /**
     * [reaches] for a pick by [h]. The user's rule: the hands work while the carrier walks, so on a moving gem the
     * cell must be in reach where the gem will be when the hand gets there and through its place clip. An empty
     * hand fetches first, and each task the pick already took comes before this one.
     */
    private fun reachesFor(h: Hand, packed: Long): Boolean {
        scratch.set(packed)
        val frame = if (level.isBlockInShipyard(scratch)) level.getShipManagingPos(scratch) ?: return false else null
        val v = gemVelIn(frame)
        if (!moves(v)) return reaches(packed)
        target.set(scratch.x + HALF, scratch.y + HALF, scratch.z + HALF)
        frame?.shipToWorld?.transformPosition(target)
        var arrive = flightTicks(h.pos.distance(target)) + h.pick.tasks.size * PLACE_CLIP_TICKS.toInt()
        if (h.heldBlock() == null) arrive += flightTicks(reachNow) + LID_OPEN_TICKS.toInt()
        return reachesWhileMoving(
            gem.x, gem.y, gem.z, v.x(), v.y(), v.z(), target.x, target.y, target.z, arrive, PLACE_CLIP_TICKS.toInt(), reachNow,
        )
    }

    private fun reportIdle(level: ServerLevel, job: BuildJob, h: Hand) {
        val tally = h.pick.reportTally()
        val top = tally.top()
        when {
            job.active.isEmpty() -> say(job, ClawhodWhy.NO_ACTIVE_SECTION) {
                "no section in work: all done, chunks not loaded or held back by CLEAR order ${job.summary()}"
            }
            top == null -> say(job, ClawhodWhy.NOTHING_OPEN) { "every cell is done or waits for another phase ${job.summary()}" }
            else -> say(job, top, BuildLog.itemId(tally.missingItem)) { idleDetail(level, job, h, tally, top) }
        }
    }

    // ---- the carrier

    /**
     * The walker whose body carries this clawhod, on any block of that body: the ship managing the clawhod's cell,
     * then the walker tracked for that ship. Found again only when the clawhod is on another ship.
     */
    private fun carrier(level: ServerLevel): ConstriliarEntity? {
        val shipId = level.getShipManagingPos(be.blockPos)?.id
        if (shipId == null) {
            carrierShip = NO_SHIP
            carrierId = null
            return null
        }
        if (shipId != carrierShip) {
            carrierShip = shipId
            carrierId = (ConstriliarImpactSounds.walkerOf(level.dimensionId, shipId) ?: level.carrierAt(be.blockPos).entity)?.uuid
        }
        return carrierId?.let { level.getEntity(it) as? ConstriliarEntity }
    }

    /** The walker that can move now, or null after a log line that says why not. */
    private fun readyCarrier(level: ServerLevel, job: BuildJob, why: String): ConstriliarEntity? {
        val walker = carrier(level)
        when {
            walker == null -> {
                carrierShip = NO_SHIP
                say(job, ClawhodWhy.NO_REACHABLE_WORK) { "$why, and no walker carries this clawhod: it works only in its own reach" }
            }
            walker.isSitting() -> say(job, ClawhodWhy.CARRIER_SITTING) { "$why, but the carrier sits" }
            // This clawhod's own order that it gave up on (CARRIER_STUCK) does not hold the carrier.
            // An order the walker failed for good (out of reach for its whole body) no longer holds it either.
            walker.orderSettled() || walker.orderFailed() || walker.moveClaim == be.workerId && moveSpot == NO_POS -> return walker
            walker.moveClaim != null && walker.moveClaim != be.workerId ->
                say(job, ClawhodWhy.CARRIER_BUSY) { "$why; the carrier walks for another clawhod on its body, so this one waits" }
            else -> say(job, ClawhodWhy.CARRIER_MOVING) { "$why; the carrier is still on its way" }
        }
        return null
    }

    /**
     * [hand] has the older out-of-reach cell; the spot must reach it, and should reach the other hand's too. False
     * only when no floor was found, so a step-aside may go out instead.
     */
    private fun askMove(level: ServerLevel, job: BuildJob, hand: Hand): Boolean {
        // The carrier stays for a courier on its way; each look here would count a far trip that was never walked.
        if (waitsForHelp()) return true
        val p = hand.pick
        val far = p.farCell
        val walker = readyCarrier(level, job, "nothing open in reach; next cell ${BlockPos.of(far).toShortString()}") ?: return true
        val need = neededItem(p)
        // Counted only with a carrier: a clawhod with none makes no trip. m23 run1: a cell in reach that lacked only
        // stock was given up on far trips made earlier, so the one carrier that reached it never walked for stock.
        val supplyTrip = need != null && reaches(far) && supplyTrips.addTo(far, 1) < FAR_TRIPS_MAX
        if (!supplyTrip && giveUpFar(job, far, hand)) {
            p.clearFar()
            hand.farSince = Long.MAX_VALUE
            return false
        }
        clearFor(walker, job)
        noteInWay()
        val other = hands.firstOrNull { it !== hand && it.pick.farCell != NO_POS }?.pick?.farCell ?: NO_POS
        val supplyPos = p.farSupply ?: need?.let { nearestSupply(level, job, it) }
        val spot = findSpot(level, job, far, supplyKeyOf(supplyPos), other, BlockPos.getY(far))
        if (need != null && spot != NO_POS && !anySupplyHas(level, job, need)) callBackStock(job, need, far)
        val farCost = if (p.farBuild) p.farState?.planCost() as? PlanCost.Items else null
        return moveForCell(
            level, job, walker, MoveAim(far, other, need, supplyPos, farCost, "hand ${hand.index}'s cell"), spot, spotFace(spot),
        )
    }

    /**
     * A cell in reach of [h] waits on an item no supply has, and a peer hand holds it for that very cell, which the peer
     * gave up as out of its reach: that hand unloads. m26 run4 lost 1200+ ticks on the last block this way. Only a given-up
     * cell counts: m27 called back on every NO_SUPPLY and stalled a run with working stock walking to and fro.
     */
    private fun callBackGivenUp(job: BuildJob, h: Hand) {
        val tally = h.pick.reportTally()
        if (!tally.has(WhyNot.NO_SUPPLY)) return
        val item = tally.missingItem ?: return
        val cell = tally.firstPackedOf(WhyNot.NO_SUPPLY)
        for (i in jobPeers.indices) {
            val peer = jobPeers[i]
            if (peer.relay != null || peer.postFor != null || !peer.farGivenUp.contains(cell)) continue
            for (o in peer.hands) {
                if (o.unloadDue || o.relaying || o.tasks.isNotEmpty() || o.stage != Stage.HOME) continue
                if (o.heldBlock()?.asItem() !== item) continue
                o.unloadDue = true
                o.holdBlock = null
                o.resetIdle()
                say(job, ClawhodWhy.STOCK_CALLED_BACK, BuildLog.itemId(item)) {
                    "Clawhod ${BuildLog.short(peer.be.workerId)} hand ${o.index} gave up ${BlockPos.of(cell).toShortString()} and puts its " +
                        "${o.heldCount()} ${BuildLog.itemName(item)} back; this carrier reaches the cell"
                }
            }
        }
    }

    /**
     * This carrier has a spot for [far] but no supply has [item]: idle peer hands that hold it go to unload, so the stock
     * comes back. m24 run1/run5: plans with an exact stock lost 6000+ ticks to one carrier that held it for cells it could not reach.
     */
    private fun callBackStock(job: BuildJob, item: Item, far: Long) {
        for (i in jobPeers.indices) {
            val peer = jobPeers[i]
            // m25 run5: a courier's load for another carrier was called back on its way; it brought nothing.
            if (peer.relay != null || peer.postFor != null) continue
            for (h in peer.hands) {
                if (h.unloadDue || h.relaying || h.tasks.isNotEmpty() || h.stage != Stage.HOME) continue
                if (h.heldBlock()?.asItem() !== item) continue
                // m31 run2: two carriers with spots for the last block took it from each other for 2400 ticks. A peer
                // that still tries this cell keeps it; one that gave the cell up does not.
                if (h.pick.farCell == far && !peer.farGivenUp.contains(far)) continue
                h.unloadDue = true
                h.holdBlock = null
                h.resetIdle()
                say(job, ClawhodWhy.STOCK_CALLED_BACK, BuildLog.itemId(item)) {
                    "Clawhod ${BuildLog.short(peer.be.workerId)} hand ${h.index} puts its ${h.heldCount()} ${BuildLog.itemName(item)} " +
                        "back: this carrier has a spot for ${BlockPos.of(far).toShortString()} and no supply has the item"
                }
            }
        }
    }

    /**
     * [h] holds blocks for its far cell while another hand works: the carrier goes on to a spot that reaches the far
     * cell and every task of the working hands, so they place on the walk. One look per change of their tasks.
     */
    @Suppress("ReturnCount") // One return per precondition reads clearer than nested branches.
    private fun moveWhileWorking(level: ServerLevel, job: BuildJob, h: Hand) {
        val far = h.pick.farCell
        if (far == NO_POS || h.unloadDue || stockItem != null || !h.hasCargo() || !holdsForFarCell(h)) return
        var key = movesSent * WALK_WORK_PRIME + far
        var other = NO_POS
        for (o in hands) {
            if (o === h) continue
            if (!worksOnTheWalk(o)) return
            val first = o.tasks.peekFirst()
            if (other == NO_POS) other = first.pos.asLong()
            key = key * WALK_WORK_PRIME + first.cell + o.tasks.size
        }
        if (key == walkWorkKey) return
        walkWorkKey = key
        val walker = carrier(level) ?: return
        if (!walker.orderSettled() && !walker.orderFailed() && !(walker.moveClaim == be.workerId && moveSpot == NO_POS)) return
        clearFor(walker, job)
        noteInWay()
        val spot = findSpot(level, job, far, NO_POS, other, BlockPos.getY(far))
        if (spot == NO_POS) return
        val face = spotFace(spot)
        for (o in hands) {
            if (o === h) continue
            for (t in o.tasks) if (!spotReaches(spot, t.pos.asLong(), face)) return
        }
        // Counted only for a move that goes out, as in askMove.
        val givenUp = giveUpFar(job, far, h)
        h.pick.clearFar()
        h.farSince = Long.MAX_VALUE
        if (givenUp) return
        sendCarrier(walker, spot, face)
        h.pick.restartSearch()
        say(job, ClawhodWhy.ASK_MOVE, BlockPos.getX(spot) xor BlockPos.getZ(spot)) {
            "carrier walks to ${BlockPos.of(spot).toShortString()} for hand ${h.index}'s cell ${BlockPos.of(far).toShortString()} " +
                "while the other hand works on the walk" + spotNote(job, spot, face)
        }
    }

    /** [o] has placements queued and no fetch: they stay in reach of the new spot, so it works on during the walk. */
    private fun worksOnTheWalk(o: Hand): Boolean =
        o.tasks.isNotEmpty() && o.supply == null && !o.unloadDue && (o.stage == Stage.HOME || o.stage == Stage.CELL) &&
            o.tasks.all { it.kind == TaskKind.PLACE }

    /** What a cell move serves: the [far] cell, the other hand's cell, the item the hands lack and its supply. */
    private class MoveAim(
        val far: Long, val other: Long, val need: Item?, val supplyPos: BlockPos?, val farCost: PlanCost.Items?, val label: String,
    )

    /** A supply on the carrier's own ship rides along: it is always in reach and never needs a walk. */
    private fun supplyKeyOf(supplyPos: BlockPos?): Long = supplyPos?.takeUnless(::onCarrierShip)?.asLong() ?: NO_POS

    /**
     * Sends the carrier to [firstSpot] (support [firstFace]; [NO_POS] for none) for [aim]: first to the supply when the hands lack
     * the item and the spot does not reach it, or a climb when no spot was found. False only when no floor was found.
     */
    @Suppress("ReturnCount") // One return per move outcome reads clearer than nested branches.
    private fun moveForCell(level: ServerLevel, job: BuildJob, walker: ConstriliarEntity, aim: MoveAim, firstSpot: Long, firstFace: Int): Boolean {
        val far = aim.far
        val need = aim.need
        val supplyPos = aim.supplyPos
        val supplyKey = supplyKeyOf(supplyPos)
        var spot = firstSpot
        var face = firstFace
        var why = ClawhodWhy.ASK_MOVE
        // The hands lack the item and the cell's spot does not reach its supply: they fill up at the supply first,
        // then the carrier goes on to the cell. A cell spot alone left them empty-handed at the cell for ever.
        var supplyWalk: BlockPos? = null
        // m30 run5/6: a carrier with no floor for the cell took all 16 ring stairs, climbed, and never reached it while a
        // peer with a spot waited empty. With peers on the job, only a carrier that has a spot stocks first.
        val mayStockFirst = spot != NO_POS || zoneCount <= 1
        if (need != null && supplyPos != null && mayStockFirst && mustStockFirst(need, supplyKey, spot, face)) {
            if (!reaches(supplyKey) && helpFromPeers(level, job, walker, need, supplyPos, far)) return true
            if (!reaches(supplyKey) && queuesForSupply(job, walker, supplyPos)) return true
            prepareStock(level, job, aim, need, supplyPos)
            if (reaches(supplyKey)) {
                stockHere(job, far, need, supplyPos)
                return true
            }
            spot = findSpot(level, job, supplyKey, NO_POS)
            face = spotFace(spot)
            why = ClawhodWhy.ASK_MOVE_SUPPLY
            supplyWalk = supplyPos
        }
        if (why == ClawhodWhy.ASK_MOVE && spot != NO_POS && fillEmptyHands(level, job, aim.farCost, far, spot, face)) return true
        if (spot == NO_POS) {
            // The user's rule: the carrier climbs to get close enough. Go to the nearest higher or nearer floor
            // toward the cell; the search runs again from there when the carrier settles.
            spot = climbSpot(level, job, far)
            face = spotFace(spot)
            why = ClawhodWhy.ASK_CLIMB
        }
        val sent = sendForCell(job, walker, aim, spot, face, why)
        if (sent && supplyWalk != null && moveSpot != NO_POS) startSupplyWalk(job, walker, supplyWalk)
        return sent
    }

    /** Another carrier of the job walks up to a chest near [to]: this one stays where it is. True while it waits. */
    private fun queuesForSupply(job: BuildJob, walker: ConstriliarEntity, to: BlockPos): Boolean {
        val holder = job.supplyWalkHolder(walker.uuid, to, level.gameTime) ?: return false
        say(job, ClawhodWhy.SUPPLY_QUEUE, to.x xor to.z) {
            "carrier ${BuildLog.short(holder)} walks up to the supplies by ${to.toShortString()}; this one waits its turn"
        }
        return true
    }

    private fun startSupplyWalk(job: BuildJob, walker: ConstriliarEntity, to: BlockPos) {
        job.startSupplyWalk(walker.uuid, to, level.gameTime)
        supplyWalker = walker.uuid
    }

    private fun endSupplyWalk(job: BuildJob) {
        val walker = supplyWalker ?: return
        job.endSupplyWalk(walker)
        supplyWalker = null
    }

    private fun mustStockFirst(need: Item, supplyKey: Long, spot: Long, face: Int): Boolean =
        supplyKey != NO_POS && Block.byItem(need) != Blocks.AIR && (spot == NO_POS || !spotReaches(spot, supplyKey, face))

    private fun prepareStock(level: ServerLevel, job: BuildJob, aim: MoveAim, need: Item, supplyPos: BlockPos) {
        beginStock()
        stockItem = need
        stockAt = supplyPos
        val kitExtra = kitSecond(aim.farCost, need)
        // stockUp caps the second hand by these counts.
        if (kitExtra != null) job.pendingItemsAnyKind(pendingItems)
        stockSecond = kitExtra ?: secondStock(level, job, need, supplyPos, aim.far)
        // The base hand keeps a free slot for the extra it takes over at the cell.
        val farCost = aim.farCost
        stockFirstCap = if (farCost != null && farCost.extra != null && need === farCost.item) farCost.item.maxStackSize else Int.MAX_VALUE
    }

    private fun stockHere(job: BuildJob, far: Long, need: Item, supplyPos: BlockPos) {
        for (h in hands) h.resetIdle()
        stockFar = far
        stockFarItem = need
        stockMoves = movesSent
        say(job, ClawhodWhy.STOCK_UP, BuildLog.itemId(need)) {
            "no spot for cell ${BlockPos.of(far).toShortString()} reaches supply ${supplyPos.toShortString()}; " +
                "the hands fill up with ${BuildLog.itemName(need)} here first"
        }
        avoidCount = 0
    }

    private fun sendForCell(job: BuildJob, walker: ConstriliarEntity, aim: MoveAim, spot: Long, face: Int, why: ClawhodWhy): Boolean {
        val far = aim.far
        val need = aim.need
        val supplyPos = aim.supplyPos
        avoidCount = 0
        for (h in hands) {
            h.pick.clearFar()
            h.farSince = Long.MAX_VALUE
        }
        if (spot == NO_POS) {
            remember(far)
            say(job, ClawhodWhy.NO_WORK_POSITION) {
                "no floor near ${BlockPos.of(far).toShortString()} that the carrier can stand on or climb to${rejectNote()}"
            }
            return false
        }
        sendCarrier(walker, spot, face)
        // Pass ends from the old reach must not prove "nothing open" while the gem moves.
        for (h in hands) h.pick.restartSearch()
        val other = aim.other
        val both = other == NO_POS || spotReaches(spot, other, face)
        say(job, why, BlockPos.getX(spot) xor BlockPos.getZ(spot)) {
            "carrier walks to ${BlockPos.of(spot).toShortString()} for ${aim.label} ${BlockPos.of(far).toShortString()}" +
                (if (both) "" else "; no floor reaches the other hand's cell ${BlockPos.of(other).toShortString()} too, so the older one goes first") +
                (supplyPos?.let { "; supply ${it.toShortString()} for ${need?.let(BuildLog::itemName)}" } ?: "") +
                spotNote(job, spot, face)
        }
        return true
    }

    /** A cell of the job was done or the world in its cells changed: a far cell given up may have a spot now. */
    private fun refreshFarGiveUp(job: BuildJob) {
        val stamp = job.progressStamp()
        if (stamp == farStamp) return
        farStamp = stamp
        progressAt = level.gameTime
        farTrips.clear()
        supplyTrips.clear()
        farGivenUp.clear()
        farRetries.clear()
        farRetryAt = Long.MIN_VALUE
    }

    /** Counts one more trip for far cell [far]. True when the trips made it no nearer and the hands go on to later cells. */
    private fun giveUpFar(job: BuildJob, far: Long, hand: Hand): Boolean {
        if (farTrips.addTo(far, 1) < FAR_TRIPS_MAX) return false
        // m1 run3: a hand kept the last ladder for a cell it gave up, and no other carrier could get one. With other
        // carriers on the job, the blocks go back to a supply, so one that reaches the cell can take them.
        if (zoneCount > 1 && hand.hasCargo() && holdsForFarCell(hand)) hand.unloadDue = true
        markFarGivenUp(far)
        say(job, ClawhodWhy.FAR_GIVEN_UP, BlockPos.getX(far) xor BlockPos.getZ(far)) {
            "$FAR_TRIPS_MAX carrier trips left cell ${BlockPos.of(far).toShortString()} out of reach; the hands go for later cells " +
                "until the job makes progress"
        }
        // m23 run1: a skip marked the cell done, so its section counted complete with 16 cells unbuilt. It stays open.
        val stalled = level.gameTime - progressAt >= CELL_STALL_TICKS
        if (cellGiveUps.addTo(far, 1) + 1 >= CELL_GIVE_UPS_MAX && stalled) {
            cellGiveUps.remove(far)
            say(job, ClawhodWhy.CELL_UNREACHABLE, BlockPos.getX(far) xor BlockPos.getZ(far)) {
                "cell ${BlockPos.of(far).toShortString()} was given up $CELL_GIVE_UPS_MAX times in this job and the job made no " +
                "progress for ${CELL_STALL_TICKS / TICKS_PER_SECOND} s; it stays open and the hands try it again"
            }
        }
        return true
    }

    private fun markFarGivenUp(far: Long) {
        if (farGivenUp.size >= FAR_GIVEN_UP_MAX) farGivenUp.clear()
        farGivenUp.add(far)
    }

    /**
     * The last [LIVE_LOCK_ORDERS] carrier orders gave no task and left the body in place: the tour stays off until
     * the job progresses, the hands skip their far cells, and hands with blocks put them away at a supply.
     */
    private fun breakLiveLock(job: BuildJob) {
        if (!idleMoves.tripped) return
        val orders = idleMoves.count
        idleMoves.reset()
        tourOffStamp = job.progressStamp()
        if (tourStopCell != NO_POS) failTourCell(tourStopCell)
        val sb = StringBuilder()
        for (h in hands) {
            val far = h.pick.farCell
            if (far != NO_POS) {
                markFarGivenUp(far)
                sb.append(" hand ${h.index} skips ${BlockPos.of(far).toShortString()};")
            }
            h.pick.clearFar()
            h.farSince = Long.MAX_VALUE
            if (h.hasCargo()) h.unloadDue = true
        }
        say(job, ClawhodWhy.LIVE_LOCK, orders) {
            "$orders carrier orders in a row gave no task and no move; the tour stops until the job progresses;$sb " +
                "hands with blocks unload"
        }
    }

    /** A hand must unload and no supply is in reach: the carrier walks to one before any tour or cell move. */
    private fun unloadWalk(level: ServerLevel, job: BuildJob): Boolean {
        if (hands.none { it.unloadDue && it.hasCargo() }) return false
        return askMoveToSupply(level, job, nearestSupply(level, job, null), "unload")
    }

    /** The floor whose gem comes nearest out-of-reach cell [far], by at least [CLIMB_MIN_GAIN], or [NO_POS]. */
    private fun climbSpot(level: ServerLevel, job: BuildJob, far: Long): Long {
        framePoint(far, targetPts, 0)
        val n = collectFloors(level, job, route = true)
        return closerWorkSpot(
            floors, n, walkLift, targetPts[0], targetPts[1], targetPts[2], walkGem.x, walkGem.y, walkGem.z, tried, triedCount, floorFaces,
        )
    }

    /** The cells the carrier's body blocks now, as points in the walk frame: the new spot must not stand in them. */
    private fun noteInWay() {
        avoidCount = 0
        for (h in hands) {
            val tally = h.pick.reportTally()
            if (tally.has(WhyNot.CARRIER_IN_WAY)) framePoint(tally.firstPosOf(WhyNot.CARRIER_IN_WAY).asLong(), avoidPts, avoidCount++ * 3)
            if (tally.has(WhyNot.ENTITY_IN_CELL)) framePoint(tally.firstPosOf(WhyNot.ENTITY_IN_CELL).asLong(), avoidPts, avoidCount++ * 3)
        }
    }

    /** [pos] is a block on the ship that carries this Clawhod: it moves with the gem. */
    private fun onCarrierShip(pos: BlockPos): Boolean =
        level.isBlockInShipyard(pos) && level.getShipManagingPos(pos)?.id == carrierShip

    /** Sends the carrier to a floor that reaches the supply [to], so a hand can [purpose] there. True when it walks. */
    private fun askMoveToSupply(level: ServerLevel, job: BuildJob, to: BlockPos?, purpose: String): Boolean {
        if (to == null) return false
        carrier(level)
        if (onCarrierShip(to)) return false
        val walker = readyCarrier(level, job, "the hands must $purpose") ?: return false
        if (queuesForSupply(job, walker, to)) return true
        clearFor(walker, job)
        val spot = findSpot(level, job, to.asLong(), NO_POS)
        if (spot == NO_POS) {
            say(job, ClawhodWhy.NO_WORK_POSITION) { "no floor near supply ${to.toShortString()} that the carrier can stand on${rejectNote()}" }
            return false
        }
        sendCarrier(walker, spot)
        startSupplyWalk(job, walker, to)
        say(job, ClawhodWhy.ASK_MOVE_SUPPLY, BlockPos.getX(spot) xor BlockPos.getZ(spot)) {
            "carrier walks to ${BlockPos.of(spot).toShortString()} to $purpose at ${to.toShortString()}${spotNote(job, spot)}"
        }
        return true
    }

    // ---- the walls-in map of the finished plan (user decision 2026-11-24)

    private val exits = FutureExits()
    private val exitRadii = IntArray(ConstriliarCargoShape.MAX_HEIGHT)
    private var exitsCheckAt = Long.MIN_VALUE
    private var exitsJob: BuildJob? = null
    private val exitCursor = BlockPos.MutableBlockPos()
    private val futureSolid = FutureSolid { x, y, z ->
        val job = exitsJob
        job != null && (planCellAt(job, x, y, z) || solidNow(x, y, z))
    }
    private val futureOut = OutOfPlan { x, y, z ->
        val job = exitsJob
        job == null || planLayerOut(y, job.inFootprint(x, z), job.planTopY, if (job.planShip(level) != null) job.planBottomY else GROUND_PLAN_BOTTOM)
    }

    /** Builds the walls-in map in bounded steps; starts it again when the plan frame, the CLEAR phase or the body changes. */
    private fun stepExits(level: ServerLevel, job: BuildJob) {
        if (!job.isReady) return
        if (level.gameTime >= exitsCheckAt) {
            exitsCheckAt = level.gameTime + EXITS_CHECK_TICKS
            val shape = carrier(level)?.navShape()
            if (shape != null) {
                val key = exitsKeyOf(job, shape)
                if (key != exits.key) startExits(job, shape, key)
            }
        }
        if (!exits.building) return
        exitsJob = job
        exits.step(EXITS_BUDGET, futureSolid, futureOut)
        exitsJob = null
    }

    private fun exitsKeyOf(job: BuildJob, shape: ConstriliarCargoShape): Long {
        var key = job.id.mostSignificantBits xor job.id.leastSignificantBits
        key = key * TOUR_PRIME + (if (job.clearing) 1 else 0)
        key = key * TOUR_PRIME + (job.planShip(level)?.id ?: -1L)
        key = key * TOUR_PRIME + shape.height
        for (l in 0 until shape.height) key = key * TOUR_PRIME + shape.radiusAt(l)
        return key
    }

    private fun startExits(job: BuildJob, shape: ConstriliarCargoShape, key: Long) {
        val height = minOf(shape.height, exitRadii.size)
        if (height < 1) return exits.clear()
        var widest = 0
        for (l in 0 until height) {
            exitRadii[l] = shape.radiusAt(l)
            widest = maxOf(widest, exitRadii[l])
        }
        val box = job.planBox()
        val pad = widest + EXITS_PAD
        exits.start(
            key, box.minX() - pad, box.minY() - 1, box.minZ() - pad,
            box.xSpan + 2 * pad, box.ySpan + height + 2, box.zSpan + 2 * pad, exitRadii, height,
        )
    }

    private fun planCellAt(job: BuildJob, x: Int, y: Int, z: Int): Boolean =
        y in job.planBottomY..job.planTopY && job.inFootprint(x, z) && job.planWantsBlockAt(level, x, y, z)

    private fun solidNow(x: Int, y: Int, z: Int): Boolean {
        exitCursor.set(x, y, z)
        return level.isLoaded(exitCursor) && !level.getBlockState(exitCursor).getCollisionShape(level, exitCursor).isEmpty
    }

    /** The map is built for this walk frame (the plan's own) and an unscaled body. */
    private fun exitsApply(job: BuildJob): Boolean =
        exits.ready && Math.abs(bodyK - 1.0) < SCALE_EPS && (walkShip?.id ?: -1L) == (job.planShip(level)?.id ?: -1L)

    /**
     * User decision 2026-11-24: the carrier stands anywhere on its build but where the finished plan walls in walk-frame
     * body [base]. A wall or ceiling body lies on its side: one free neighbour base is enough there.
     */
    private fun wayOutOnceBuilt(job: BuildJob, base: Long, face: Int): Boolean {
        if (!exitsApply(job)) return true
        val x = BlockPos.getX(base)
        val y = BlockPos.getY(base)
        val z = BlockPos.getZ(base)
        if (exits.keepsWayOut(x, y, z)) return true
        if (face == FLOOR_FACE) return false
        for (d in ALL_FACES) if (exits.keepsWayOut(x + d.stepX, y + d.stepY, z + d.stepZ)) return true
        return false
    }

    // ---- the tour: the user's rule (2026-11-24) is a planned tour of spots that covers the open cells, in phase
    // order, planned again from each new spot. It replaced the walk to one hand's far cell, which ping-ponged.

    private val tour = CarrierTour()
    private val tourSpots = TourSpots(floors.size)
    private val tourSource = TourSpotSource { x, y, z, out -> spotsNear(x, y, z, out) }
    private var tourContext = Long.MIN_VALUE
    private val tourFrom = Vector3d()
    private val tourHeld = arrayOfNulls<Item>(CLAWHOD_HANDS)
    private val tourItemCounts = Reference2IntOpenHashMap<Item>()
    private val tourScratch = IntArray(BuildJob.MAX_ACTIVE * PLAN_SECTION_CELLS)
    private val tourPt = DoubleArray(3)
    private val sectionFronts = ByteArray(BuildJob.MAX_ACTIVE)
    private val frontProbe = BlockPos.MutableBlockPos()

    /** Cells the carrier left open at a spot, by pos: after [TOUR_LEFT_MAX] such leaves no stop goes back for them. */
    private val tourLeft = Long2IntOpenHashMap()

    /** The anchor cell of the tour stop the carrier was last sent to, or [NO_POS]; and the tasks taken since that move. */
    private var tourStopCell = NO_POS
    private var tasksSinceMove = 0

    /**
     * Stop cells where the hands took no task, out of the tour until the job progresses. Not [tourLeft]: a dry tour
     * clears that, and in round 10 the one failed cell came back at once, 172 times.
     */
    private val tourFailed = LongOpenHashSet()
    private var tourFailedStamp = Long.MIN_VALUE

    /** The job's progress stamp when the live-lock guard turned the tour off; it stays off until the stamp changes. */
    private var tourOffStamp = Long.MIN_VALUE
    private val idleMoves = IdleMoveGuard(LIVE_LOCK_ORDERS, LIVE_LOCK_STILL_SQ)

    /**
     * Sends the carrier to the next stop of the tour. True when it sent the carrier, or the plan is not done yet;
     * false lets the far-cell move go out (CLEAR work, a tool hand, or nothing the tour can cover).
     */
    @Suppress("ReturnCount") // One return per tour outcome reads clearer than nested branches.
    private fun tourMove(level: ServerLevel, job: BuildJob): Boolean {
        if (job.clearing || hands.any { !it.tool().isEmpty }) return false
        val stamp = job.progressStamp()
        if (stamp != tourFailedStamp) {
            tourFailedStamp = stamp
            tourFailed.clear()
        }
        if (stamp == tourOffStamp) return false
        val walker = carrier(level) ?: return false
        clearFor(walker, job)
        val context = tourContextOf()
        if (context != tourContext || deckPoint(walker, walkShip, deckPt).distanceSquared(tourFrom) > TOUR_DRIFT_SQ) {
            deckPoint(walker, walkShip, tourFrom)
            return startTour(level, job, context)
        }
        if (tour.planning) return true
        val k = nextTourStop(job)
        if (k < 0) return false
        val ready = readyCarrier(level, job, "nothing open in reach; the tour goes on") ?: return true
        val c = tourAnchor(job, k)
        // An older plan's stop the carrier stands on now: its cells are out of the real reach, so plan again.
        if (tour.stopFaces[k].toInt() == FLOOR_FACE && floorOrderArrived(tour.stopSpots[k], walkAt.x, walkAt.y, walkAt.z, walkArrive)) {
            failTourCell(tour.cellPos[c])
            tourContext = Long.MIN_VALUE
            return true
        }
        noteInWay()
        val state = tourCellState(job, c)
        val need = tourNeed(job, k)
        val aim = MoveAim(
            tour.cellPos[c], NO_POS, need, need?.let { nearestSupply(level, job, it) }, state?.planCost() as? PlanCost.Items,
            "tour stop ${k + 1}/${tour.stopCount} (${tour.stopCells[k]} cells) at cell",
        )
        val sent = moveForCell(level, job, ready, aim, tour.stopSpots[k], tour.stopFaces[k].toInt())
        if (moveSpot != NO_POS) noteLeftBehind(job)
        if (moveSpot == tour.stopSpots[k]) tourStopCell = tour.cellPos[c]
        return sent
    }

    /**
     * The plan holds until the next move, in one walk frame, while the hands hold the same blocks. The walker's base
     * cell is no key: an idle gait sways across a cell edge, and the plan began again for ever.
     */
    private fun tourContextOf(): Long {
        var key = movesSent * TOUR_PRIME + (walkShip?.id ?: -1L)
        for (h in hands) key = key * TOUR_PRIME + (h.heldBlock()?.let { System.identityHashCode(it).toLong() } ?: 0L)
        return key
    }

    /** Fills the tour's cells and starts its plan; true while it plans, false when it has no cell to plan for. */
    private fun startTour(level: ServerLevel, job: BuildJob, context: Long): Boolean {
        tourContext = context
        tour.clear()
        fillTourCells(level, job)
        // Every open cell was left behind too often: the count starts again, so the last cells are never skipped for good.
        if (tour.cellCount == 0 && !tourLeft.isEmpty()) {
            tourLeft.clear()
            fillTourCells(level, job)
        }
        if (tour.cellCount == 0) {
            tour.markEmpty()
            return false
        }
        tour.begin(walkGem.x, walkGem.y, walkGem.z, walkReach, walkMargin)
        return true
    }

    /** One bounded plan step while the carrier stands; a move or a lost carrier drops the plan. */
    private fun stepTour(level: ServerLevel, job: BuildJob) {
        val walker = carrier(level)
        if (walker == null || moveSpot != NO_POS) {
            tour.clear()
            tourContext = Long.MIN_VALUE
            return
        }
        clearFor(walker, job)
        noteInWay()
        val done = tour.step(tourSource, tourSpots)
        avoidCount = 0
        if (!done) return
        // The move check runs at once, not after the idle wait.
        for (h in hands) h.idleUntil = 0L
        say(job, ClawhodWhy.TOUR_PLANNED, tour.stopCount) {
            val first = if (tour.stopCount == 0) "" else "; first stop ${BlockPos.of(tour.stopSpots[0]).toShortString()} covers ${tour.stopCells[0]}"
            "tour of ${tour.stopCount} stop(s) over ${tour.cellCount} open front cell(s), ${tour.dropped} with no spot$first"
        }
    }

    /** [TourSpotSource] over [collectFloors]: the spots round a walk-frame point with their gem points. */
    private fun spotsNear(x: Double, y: Double, z: Double, out: TourSpots): Int {
        val job = floodJob ?: return 0
        targetPts[0] = x
        targetPts[1] = y
        targetPts[2] = z
        val n = minOf(collectFloors(level, job, route = true), out.capacity)
        for (i in 0 until n) {
            val f = floors[i]
            val face = floorFaces[i].toInt()
            out.spots[i] = f
            out.faces[i] = floorFaces[i]
            out.ranks[i] = spotRank(floorClasses[i])
            out.gems[i * 3] = spotGemX(f, face, walkLift)
            out.gems[i * 3 + 1] = spotGemY(f, face, walkLift)
            out.gems[i * 3 + 2] = spotGemZ(f, face, walkLift)
        }
        return n
    }

    /**
     * The tour's cells: open cells of each section's current phase that hold on a block now (the build front), of a
     * block the hands hold, else of the item the most of them need; spread evenly up to [TOUR_CELLS].
     */
    private fun fillTourCells(level: ServerLevel, job: BuildJob) {
        computeSectionFronts(job)
        tourItemCounts.clear()
        var n = 0
        for (si in job.active.indices) {
            val s = job.active[si]
            for (c in s.positions.indices) {
                if (!tourCell(level, s, si, c)) continue
                val cost = s.states[c].planCost() as? PlanCost.Items ?: continue
                tourItemCounts.addTo(cost.item, 1)
                tourScratch[n++] = (si shl TOUR_CELL_BITS) or c
            }
        }
        var held = 0
        for (h in hands) {
            // A hand with an unload due found no cell for its block: a stop for that block builds nothing.
            val item = if (h.unloadDue) null else h.heldBlock()?.asItem()
            tourHeld[h.index] = item
            if (item != null) held++
        }
        val want = if (held == 0) mostNeededItem(level, job) else null
        var m = 0
        for (k in 0 until n) {
            val item = tourItemOf(job, tourScratch[k]) ?: continue
            val keep = if (held > 0) tourHeld.any { it === item } else item === want
            if (keep) tourScratch[m++] = tourScratch[k]
        }
        if (m == 0) return
        val stride = (m + TOUR_CELLS - 1) / TOUR_CELLS
        for (k in 0 until m step stride) {
            val s = job.active[tourScratch[k] ushr TOUR_CELL_BITS]
            val c = tourScratch[k] and TOUR_CELL_MASK
            framePoint(s.positions[c], tourPt, 0)
            if (!tour.addCell(tourPt[0], tourPt[1], tourPt[2], tourKey(s.kinds[c]), s.positions[c], cellKey(s.index, s.local[c]))) return
        }
    }

    private fun tourItemOf(job: BuildJob, packed: Int): Item? {
        val s = job.active[packed ushr TOUR_CELL_BITS]
        return (s.states[packed and TOUR_CELL_MASK].planCost() as? PlanCost.Items)?.item
    }

    /** The item the most front cells take that a supply has, or null. Bounded by the item kinds counted. */
    private fun mostNeededItem(level: ServerLevel, job: BuildJob): Item? {
        repeat(tourItemCounts.size) {
            val item = topTourItem() ?: return null
            if (Block.byItem(item) != Blocks.AIR && nearestSupply(level, job, item) != null) return item
            tourItemCounts.removeInt(item)
        }
        return null
    }

    /**
     * Each section's current phase ([CellKind]): the lowest kind of its open cells; MineColonies builds them in turn.
     * A stall-blocked cell counts only while the tour may go to it, so a cell that waits for support holds no phase.
     */
    private fun computeSectionFronts(job: BuildJob) {
        sectionFronts.fill(Byte.MAX_VALUE)
        for (si in job.active.indices) {
            val s = job.active[si]
            for (c in s.positions.indices) {
                val kind = s.kinds[c]
                if (kind == CellKind.SKIP || kind >= sectionFronts[si] || !openCell(s, c)) continue
                if (s.status(c) == CellStatus.BLOCKED && !tourMayVisit(level, s.positions[c])) continue
                sectionFronts[si] = kind
            }
        }
    }

    // r24: tours skipped stall-blocked cells, which a pass still takes; late in a run they saw 1-5 of ~80 open cells.
    private fun openCell(s: BuildSection, c: Int): Boolean =
        !s.isDone(c) && !s.hardBlocked(c) && s.status(c) != CellStatus.MISSING

    /** Cell [c] of active section [s] (slot [si]) is open, in its section's phase, and holds on a block now. */
    private fun tourCell(level: ServerLevel, s: BuildSection, si: Int, c: Int): Boolean =
        openInPhase(s, si, c) && tourMayVisit(level, s.positions[c])

    private fun tourMayVisit(level: ServerLevel, pos: Long): Boolean =
        tourLeft.get(pos) < TOUR_LEFT_MAX && !tourFailed.contains(pos) && onFront(level, pos)

    /** Cell [c] of active section [s] (slot [si]) is open and in its section's phase ([computeSectionFronts]). */
    private fun openInPhase(s: BuildSection, si: Int, c: Int): Boolean {
        val kind = s.kinds[c]
        return kind != CellKind.SKIP && kind == sectionFronts[si] && openCell(s, c)
    }

    /** The build front: a cell next to no block now waits for a cell before it, and a stop for it builds nothing. */
    private fun onFront(level: ServerLevel, pos: Long): Boolean {
        for (d in ALL_FACES) {
            frontProbe.set(BlockPos.getX(pos) + d.stepX, BlockPos.getY(pos) + d.stepY, BlockPos.getZ(pos) + d.stepZ)
            if (level.isLoaded(frontProbe) && !level.getBlockState(frontProbe).getCollisionShape(level, frontProbe).isEmpty) return true
        }
        return false
    }

    /** The first stop of the tour that has not failed lately and still covers an open cell, or -1. */
    private fun nextTourStop(job: BuildJob): Int {
        for (k in 0 until tour.stopCount) {
            if (failedSpots.blocks(tour.stopSpots[k], level.gameTime)) continue
            if (tourAnchor(job, k) >= 0) return k
        }
        return -1
    }

    /** The first open cell stop [k] covers, as a tour cell index, or -1. */
    private fun tourAnchor(job: BuildJob, k: Int): Int {
        for (c in 0 until tour.cellCount) if (tour.coverBy[c] == k && tourCellState(job, c) != null) return c
        return -1
    }

    /** The plan state of tour cell [c] while it is open, or null. */
    private fun tourCellState(job: BuildJob, c: Int): BlockState? {
        if (c < 0) return null
        return job.withLocal(tour.cellIds[c]) { s, l ->
            val cell = s.cellAt(l)
            if (cell < 0 || s.isDone(cell) || s.hardBlocked(cell)) null else s.states[cell]
        }
    }

    /** Null when a hand holds a block an open cell of stop [k] takes; else the item the most of them take. */
    private fun tourNeed(job: BuildJob, k: Int): Item? {
        tourItemCounts.clear()
        for (c in 0 until tour.cellCount) {
            if (tour.coverBy[c] != k) continue
            val cost = tourCellState(job, c)?.planCost() as? PlanCost.Items ?: continue
            if (hands.any { it.heldBlock()?.asItem() === cost.item }) return null
            tourItemCounts.addTo(cost.item, 1)
        }
        return topTourItem()
    }

    /** The item with the highest count in [tourItemCounts], or null when it is empty. */
    private fun topTourItem(): Item? {
        var best: Item? = null
        var bestCount = 0
        for (e in tourItemCounts.reference2IntEntrySet()) {
            if (e.intValue > bestCount) {
                best = e.key
                bestCount = e.intValue
            }
        }
        return best
    }

    /**
     * The carrier leaves a tour stop where the hands took no task: its anchor cell leaves the tour at once. Before
     * this the same stop (a cell with no support yet) was planned 4 times, each with a supply walk between.
     */
    private fun dropFailedStop() {
        if (tourStopCell != NO_POS && tasksSinceMove == 0) failTourCell(tourStopCell)
        tourStopCell = NO_POS
        tasksSinceMove = 0
    }

    private fun failTourCell(pos: Long) {
        if (tourFailed.size >= TOUR_LEFT_CAP) tourFailed.clear()
        tourFailed.add(pos)
    }

    /** The cells the hands had their turn at here and left open: counted, so the tour does not come back for ever. */
    private fun noteLeftBehind(job: BuildJob) {
        if (tourLeft.size >= TOUR_LEFT_CAP) tourLeft.clear()
        for (c in 0 until tour.cellCount) {
            if (tour.coverBy[c] == TOUR_HERE && tourCellState(job, c) != null) tourLeft.addTo(tour.cellPos[c], 1)
        }
    }

    /**
     * Sends the carrier to [spot] in the walk frame: the top of a floor, or the wall face beside a wall spot's body
     * cell. On the plan ship's deck the order holds the shipyard point and follows the ship; the world point is made
     * only there, exact.
     */
    private fun sendCarrier(walker: ConstriliarEntity, spot: Long, faceId: Int = spotFace(spot)) {
        deckPoint(walker, walkShip, deckPt)
        idleMoves.record(deckPt.x, deckPt.y, deckPt.z, tasksSinceMove)
        dropFailedStop()
        movesSent++
        lastActiveTick = level.gameTime
        filledForMove = false
        remember(spot)
        jobId?.let { BuildJobs.get(level).job(it) }?.claimStandSpot(
            walker.uuid, spot, (bodyShape?.radius ?: 0) * carrierScale, faceId, (bodyShape?.height ?: 2) * carrierScale,
        )
        moveSpot = spot
        moveFails = 0
        moveStill = 0
        moveLast.set(Double.NaN)
        moveHover = 0
        moveAnchor.set(Double.NaN)
        moveCheckAt = level.gameTime + IDLE_RETRY_TICKS
        val face = Direction.from3DDataValue(faceId)
        if (faceId == FLOOR_FACE) {
            framePt.set(BlockPos.getX(spot) + HALF, BlockPos.getY(spot) + 1.0, BlockPos.getZ(spot) + HALF)
        } else {
            framePt.set(
                BlockPos.getX(spot) + HALF + face.stepX * HALF, BlockPos.getY(spot) + HALF + face.stepY * HALF,
                BlockPos.getZ(spot) + HALF + face.stepZ * HALF,
            )
        }
        val orderFace = if (faceId == FLOOR_FACE) null else face.opposite
        val ship = walkShip
        if (ship == null) {
            walker.commandMoveTo(Vec3(framePt.x, framePt.y, framePt.z), orderFace)
        } else {
            ship.shipToWorld.transformPosition(framePt, target)
            walker.commandMoveToShipPoint(ship.id, framePt, Vec3(target.x, target.y, target.z), orderFace)
        }
        // After the order: a new order clears the claim, so another clawhod or the player ends this move.
        walker.moveClaim = be.workerId
    }

    private fun remember(spot: Long) {
        tried[triedNext] = spot
        triedNext = (triedNext + 1) % TRIED_MAX
        if (triedCount < TRIED_MAX) triedCount++
    }

    /** The item the far cell needs from a supply, or null when it is CLEAR work or a hand holds enough. */
    private fun neededItem(p: WorkerPick): Item? {
        val cost = p.farState?.planCost() as? PlanCost.Items
        if (!p.farBuild || cost == null) return p.farItem
        val block = clawhodBlockOf(cost.stack()) ?: return null
        val extra = cost.extra
        if (hands.none { handCount(it.slots, block) >= cost.count }) return cost.item
        // A two-item cell: the other hand carries the extra (kit stock-up), as the base hand keeps one type.
        if (extra != null && hands.none { handCount(it.slots, extra) >= cost.extraCount }) return extra
        return null
    }

    /** The loaded supply nearest the gem that has [item] (any supply when [item] is null). */
    private fun nearestSupply(level: ServerLevel, job: BuildJob, item: Item?): BlockPos? {
        var best: BlockPos? = null
        var bestDist = Double.MAX_VALUE
        for (pos in job.supplies) {
            if (!level.isLoaded(pos)) continue
            val container = HopperBlockEntity.getContainerAt(level, pos) ?: continue
            if (item != null && container.countOf(item) == 0) continue
            if (!worldCentre(pos, target)) continue
            val d = target.distanceSquared(gem)
            if (d < bestDist) {
                best = pos
                bestDist = d
            }
        }
        return best
    }

    /**
     * Floors round [target], a block of the world or of any ship; [second] ([NO_POS] for none) is the other hand's
     * cell, a bonus to reach too. Every target becomes an exact point in the walk frame. With a plan-frame
     * [coverLayer], pending cells of that layer vote. [route] false skips the route gate: a walled-in carrier must
     * climb or jump out to a floor no flood reaches.
     */
    @Suppress("LongParameterList") // Each flag is one caller's case.
    private fun findSpot(
        level: ServerLevel, job: BuildJob, target: Long, supply: Long, second: Long = NO_POS,
        coverLayer: Int = NO_LAYER, route: Boolean = true,
    ): Long {
        framePoint(target, targetPts, 0)
        var count = 1
        if (second != NO_POS) framePoint(second, targetPts, 3 * count++)
        val n = collectFloors(level, job, route)
        val supplyAt = if (supply == NO_POS) null else supplyPt.also { framePoint(supply, it, 0) }
        var covered = if (coverLayer != NO_LAYER) collectWorkable(level, job, target, coverLayer) else 0
        // A mast cell once moved the carrier for itself alone: the column it opens above votes for one spot for all.
        if (coverLayer != NO_LAYER) {
            val opened = job.opensAfter(level, target, openCells)
            for (i in 0 until opened) framePoint(openCells[i], coverPts, 3 * covered++)
        }
        // The user's rule as the last tie-break: the furthest floor that reaches; after one of those failed, the closest.
        val spot = chooseWorkSpot(
            floors, floorClasses, n, walkLift, targetPts, count, supplyAt, coverPts, covered, tried, triedCount,
            furthest = !spotFailed, reach = walkReach, margin = walkMargin, faces = floorFaces,
        )
        // r25 run 5: the route flood shut every floor while the planner walked; the carrier stood 6 min with no order.
        if (spot != NO_POS || !route || !routeGate || routeFloors == 0) return spot
        val shut = routeSeen.size
        val retry = findSpot(level, job, target, supply, second, coverLayer, route = false)
        if (retry != NO_POS) {
            say(job, ClawhodWhy.ROUTE_GATE_OPEN, BlockPos.getX(retry) xor BlockPos.getZ(retry)) {
                "the route flood ($shut bases) shut every floor near ${BlockPos.of(target).toShortString()}; the walker's planner " +
                    "tries ${BlockPos.of(retry).toShortString()} itself"
            }
        }
        return retry
    }

    /**
     * Up to [COVER_CAP] cells round plan cell [target] that a hand can place now, spread evenly, as walk-frame points;
     * returns the count. Only cells no higher than layer [y] vote, so one move serves many placements, lowest first.
     */
    private fun collectWorkable(level: ServerLevel, job: BuildJob, target: Long, y: Int): Int {
        computeSectionFronts(job)
        workableCells.clear()
        for (si in job.active.indices) {
            val s = job.active[si]
            for (c in s.positions.indices) if (workableNear(level, s, si, c, target, y)) workableCells.add((si.toLong() shl 32) or c.toLong())
        }
        val workable = workableCells.size
        if (workable == 0) return 0
        val stride = (workable + COVER_CAP - 1) / COVER_CAP
        var n = 0
        for (k in 0 until workable step stride) {
            if (n == COVER_CAP) break
            val packed = workableCells.getLong(k)
            framePoint(job.active[(packed ushr 32).toInt()].positions[packed.toInt()], coverPts, 3 * n++)
        }
        return n
    }

    // Box and layer tests first: the front test reads blocks.
    private fun workableNear(level: ServerLevel, s: BuildSection, si: Int, c: Int, target: Long, y: Int): Boolean {
        val pos = s.positions[c]
        return votesFor(pos, target, y, COVER_BOX) && openInPhase(s, si, c) && onFront(level, pos)
    }

    /** The plan cell under walk-frame block ([x], [y], [z]): the same block when the walk frame is the plan's own. */
    private fun planCellOf(job: BuildJob, x: Int, y: Int, z: Int): Long =
        if (walkShip != null) BlockPos.asLong(x, y, z) else job.toPlanFrame(level, x, y, z)

    /** Past the plan's footprint, or on its top layer: no wall of the plan can close round a carrier there. */
    private fun outsidePlan(job: BuildJob, floor: Long): Boolean {
        val f = planCellOf(job, BlockPos.getX(floor), BlockPos.getY(floor), BlockPos.getZ(floor))
        return BlockPos.getY(f) >= job.planTopY || !job.inFootprint(BlockPos.getX(f), BlockPos.getZ(f))
    }

    private fun spotClass(job: BuildJob, floor: Long): Byte = when {
        outsidePlan(job, floor) -> SPOT_OUTSIDE
        planWants(job, BlockPos.getX(floor), BlockPos.getY(floor), BlockPos.getZ(floor)) -> SPOT_TOP
        else -> SPOT_GROUND
    }

    /** The class of [spot] and the route flood behind the choice, for the move lines. */
    private fun spotNote(job: BuildJob, spot: Long, face: Int = spotFace(spot)): String {
        val route = when {
            !routeUsed -> "no route gate"
            routeGate -> "route flood ${routeSeen.size} bases"
            else -> "route flood capped at ${routeSeen.size} bases, no gate"
        }
        val frame = walkShip?.let { "; on ship ${it.id}" } ?: ""
        val wall = when (face) {
            FLOOR_FACE -> ""
            CEILING_FACE -> "; under a ceiling"
            else -> "; on the ${Direction.from3DDataValue(face).serializedName} wall"
        }
        return " [${SPOT_CLASS_NAMES[spotClass(job, spot).toInt()]} spot$wall; $route$frame]"
    }

    /** A gem planned on walk-frame spot [spot] reaches [packed], a block of the world or of any ship. */
    private fun spotReaches(spot: Long, packed: Long, face: Int = spotFace(spot)): Boolean {
        toFrame(walkShip, packed, framePt)
        return plannedReachTo(
            spotGemX(spot, face, walkLift), spotGemY(spot, face, walkLift), spotGemZ(spot, face, walkLift),
            framePt.x, framePt.y, framePt.z, walkReach, walkMargin,
        )
    }

    /** The support face of [spot] in the last spot search, or [FLOOR_FACE] when the search did not hold it. */
    private fun spotFace(spot: Long): Int {
        for (i in 0 until floorCount) if (floors[i] == spot) return floorFaces[i].toInt()
        return FLOOR_FACE
    }

    /**
     * Up to two walk-frame floors, one wall spot and one ceiling spot per [WORK_SPOT_OFFSETS] column round the first
     * target point into [floors], with their classes and faces; returns the count. Bounded: 48 columns of at most 16
     * cells plus the plan height, and five faces per wall cell.
     */
    private fun collectFloors(level: ServerLevel, job: BuildJob, route: Boolean): Int {
        val tx = Mth.floor(targetPts[0])
        val ty = Mth.floor(targetPts[1])
        val tz = Mth.floor(targetPts[2])
        var n = 0
        takenFloors = 0
        failedFloors = 0
        routeFloors = 0
        beamFloors = 0
        enclosedFloors = 0
        closedFloors = 0
        closedBases.clear()
        roomFloodsLeft = ROOM_FLOODS
        hereFloors = 0
        standRejects.fill(0)
        val walker = standWalker
        gatherSurfaceShips(job, walker, tx, ty, tz)
        routeUsed = route && walker != null
        routeGate = walker != null && routeUsed && routeFlood(walker, job, tx, ty, tz) == WayOut.SHUT
        val reach = bodyShape?.radius ?: 0
        for (i in 0 until walkRings * WORK_SPOT_RING_VALUES step 2) {
            val cx = tx + WORK_SPOT_OFFSETS[i]
            val cz = tz + WORK_SPOT_OFFSETS[i + 1]
            scanColumn(level, job, cx, ty, cz, targetPts[1])
            if (keepsFloor(job, colNearest, reach)) n = addSpot(job, n, colNearest, FLOOR_FACE)
            if (colLowest != colNearest && keepsFloor(job, colLowest, reach)) n = addSpot(job, n, colLowest, FLOOR_FACE)
            scanWall(level, job, cx, ty, cz)
            if (keepsFloor(job, colWall, reach, colWallFace)) n = addSpot(job, n, colWall, colWallFace)
            if (keepsFloor(job, colCeiling, reach, CEILING_FACE)) n = addSpot(job, n, colCeiling, CEILING_FACE)
        }
        floorCount = n
        if (n == 0 && takenFloors > 0) {
            say(job, ClawhodWhy.SPOT_TAKEN, takenFloors) {
                "$takenFloors floor(s) near ${BlockPos.asLong(tx, ty, tz).let(BlockPos::of).toShortString()} are taken by other carriers of the job " +
                    "(this body r=${bodyShape?.radius ?: 0} h=${bodyShape?.height ?: 2} scale=${"%.2f".format(carrierScale)}; ${job.standClaimCount()} claims)"
            }
        }
        return n
    }

    private fun addSpot(job: BuildJob, n: Int, spot: Long, face: Int): Int {
        floors[n] = spot
        // User decision 2026-11-24: with the walls-in map the carrier may stand on its build as on the ground.
        floorClasses[n] = if (exitsApply(job)) SPOT_GROUND else spotClass(job, spot)
        floorFaces[n] = face.toByte()
        return n + 1
    }

    private fun keepsFloor(job: BuildJob, floor: Long, reach: Int, face: Int = FLOOR_FACE): Boolean {
        if (floor == NO_POS) return false
        // Another carrier of this job stands on or walks to a floor too near: the carriers spread out.
        if (!job.standSpotFree(level, carrierId ?: be.workerId, floor, reach * carrierScale, face, (bodyShape?.height ?: 2) * carrierScale)) {
            takenFloors++
            return false
        }
        if (failedSpots.blocks(floor, level.gameTime)) {
            failedFloors++
            return false
        }
        // Round 10: the planned gem reached a cell the real gem did not, and the order to this spot arrived at once 171 times.
        if (face == FLOOR_FACE && standWalker != null && floorOrderArrived(floor, walkAt.x, walkAt.y, walkAt.z, walkArrive)) {
            hereFloors++
            return false
        }
        val base = if (face == FLOOR_FACE) BlockPos.offset(floor, 0, 1, 0) else floor
        if (!wayOutOnceBuilt(job, base, face)) {
            enclosedFloors++
            return false
        }
        if (routeGate && !routeSeen.contains(base)) {
            routeFloors++
            return false
        }
        if (inClosedRoom(base)) {
            closedFloors++
            return false
        }
        for (i in 0 until avoidCount) {
            val x = avoidPts[i * 3]
            val y = avoidPts[i * 3 + 1]
            val z = avoidPts[i * 3 + 2]
            if (if (face == FLOOR_FACE) pointInBody(floor, bodyShape, x, y, z) else pointInWallBody(floor, face, bodyShape, x, y, z)) return false
        }
        return true
    }

    /** A body of [shape] on wall spot [cell] (support [face], cells [k] blocks wide) holds the point ([px], [py], [pz]). */
    @Suppress("LongParameterList") // A spot, its face, a shape, a point and the cell size.
    private fun pointInWallBody(
        cell: Long, face: Int, shape: ConstriliarCargoShape?, px: Double, py: Double, pz: Double, k: Double = bodyK,
    ): Boolean {
        val dir = Direction.from3DDataValue(face)
        for (layer in 0 until (shape?.height ?: 2)) {
            val r = maxOf(shape?.radiusAt(layer) ?: 0, 0)
            // Too wide to bound: count the point as held, as a refused spot is the safe side.
            if (!bodyLayer(BlockPos.getX(cell), BlockPos.getY(cell), BlockPos.getZ(cell), layer, r, k, dir)) return true
            if (px in bx0..bx1 && py in by0..by1 && pz in bz0..bz1) return true
        }
        return false
    }

    /**
     * A body of [shape] standing on [floor] holds the point ([px], [py], [pz]) of the floor's own frame. Body cells
     * are [k] frame blocks wide: the walker ship's scale through the frame's.
     */
    private fun pointInBody(floor: Long, shape: ConstriliarCargoShape?, px: Double, py: Double, pz: Double, k: Double = bodyK): Boolean {
        val rel = (py - BlockPos.getY(floor) - 1) / k
        if (rel < 0.0) return false
        val layer = Math.floor(rel).toInt()
        if (layer >= (shape?.height ?: 2)) return false
        val r = (maxOf(shape?.radiusAt(layer) ?: 0, 0) + HALF) * k
        return Math.abs(px - (BlockPos.getX(floor) + HALF)) <= r && Math.abs(pz - (BlockPos.getZ(floor) + HALF)) <= r
    }

    /** The size of one body cell in the frame tested now: the carrier's scale through that frame's. */
    private var bodyK = 1.0

    // One body layer over a base, in the frame tested now: its whole cells and its exact box. Scale 1 keeps whole cells.
    private var lx0 = 0
    private var lx1 = 0
    private var ly0 = 0
    private var ly1 = 0
    private var lz0 = 0
    private var lz1 = 0
    private var bx0 = 0.0
    private var bx1 = 0.0
    private var by0 = 0.0
    private var by1 = 0.0
    private var bz0 = 0.0
    private var bz1 = 0.0

    /**
     * Sets the cells ([lx0]..) and box ([bx0]..) of body layer [layer], radius [r], out from base ([x], [y], [z]) on
     * support [face], for body cells [k] blocks wide. False when the layer spans more than [MAX_BODY_SPAN] cells on an
     * axis: the search stays bounded.
     */
    @Suppress("LongParameterList") // A base cell, a layer, its radius, the cell size and the face.
    private fun bodyLayer(x: Int, y: Int, z: Int, layer: Int, r: Int, k: Double, face: Direction = Direction.DOWN): Boolean {
        if (face == Direction.DOWN && Math.abs(k - 1.0) < SCALE_EPS) {
            lx0 = x - r
            lx1 = x + r
            ly0 = y + layer
            ly1 = ly0
            lz0 = z - r
            lz1 = z + r
            bx0 = lx0.toDouble()
            bx1 = lx1 + 1.0
            by0 = ly0.toDouble()
            by1 = ly0 + 1.0
            bz0 = lz0.toDouble()
            bz1 = lz1 + 1.0
            return true
        }
        bodyBox(x, y, z, face, layer, layer + 1, (r + HALF) * k, k, layerBox)
        bx0 = layerBox[0]
        by0 = layerBox[1]
        bz0 = layerBox[2]
        bx1 = layerBox[3]
        by1 = layerBox[4]
        bz1 = layerBox[5]
        lx0 = Mth.floor(bx0 + SCALE_EPS)
        lx1 = Mth.ceil(bx1 - SCALE_EPS) - 1
        ly0 = Mth.floor(by0 + SCALE_EPS)
        ly1 = Mth.ceil(by1 - SCALE_EPS) - 1
        lz0 = Mth.floor(bz0 + SCALE_EPS)
        lz1 = Mth.ceil(bz1 - SCALE_EPS) - 1
        return lx1 - lx0 < MAX_BODY_SPAN && ly1 - ly0 < MAX_BODY_SPAN && lz1 - lz0 < MAX_BODY_SPAN
    }

    private val layerBox = DoubleArray(BOX_VALUES)

    /**
     * Floods the bases [walker]'s whole body reaches over surfaces (no open air) into [routeSeen], in the walk frame,
     * inside the box round the walker and the target column ([tx], [ty], [tz]); once per tick, frame and target.
     */
    private fun routeFlood(walker: ConstriliarEntity, job: BuildJob, tx: Int, ty: Int, tz: Int): WayOut {
        val key = BlockPos.asLong(tx, ty, tz)
        val frameId = walkShip?.id ?: -1L
        val start = walkerBase(walker)
        // m19 spark: 4.8 s of floods redone each tick on an unchanged scene. Walker bodies count here, so any peer
        // moving a block, job progress or ROUTE_REUSE_TICKS floods again.
        val peers = peerBodiesSig(level)
        val stamp = job.progressStamp()
        if (routeTarget == key && routeFrame == frameId && routeStart == start && routePeers == peers && routeStamp == stamp &&
            level.gameTime - routeAt < ROUTE_REUSE_TICKS
        ) {
            return routeResult
        }
        routeAt = level.gameTime
        routeTarget = key
        routeFrame = frameId
        routeStart = start
        routePeers = peers
        routeStamp = stamp
        val x = BlockPos.getX(start)
        val y = BlockPos.getY(start)
        val z = BlockPos.getZ(start)
        val pad = walkRings + ROUTE_PAD
        routeMinX = minOf(x, tx) - pad
        routeMaxX = maxOf(x, tx) + pad
        routeMinZ = minOf(z, tz) - pad
        routeMaxZ = maxOf(z, tz) + pad
        val minY = minOf(y, frameBaseY(job, walkShip)) - walkBelow - 1
        val maxY = maxOf(y, frameTopY(job, walkShip)) + walkAbove + 1
        routeMinY = minY
        routeMaxY = maxY
        roomFrame = walkShip
        roomWalkersBlock = true
        routeResult = wayOut(x, y, z, minY, maxY, surfaceRoom, noExit, floodQueue, routeSeen, FLOOD_CAP, solidCell)
        return routeResult
    }

    /**
     * Base [base] lies in a room of surfaces that does not join the carrier's own: the walker gets there only by a drop
     * and cannot climb back. Only past a capped route flood (a shut one is the gate); [ROOM_FLOODS] floods per search.
     */
    private fun inClosedRoom(base: Long): Boolean {
        if (!routeUsed || routeGate || routeSeen.contains(base)) return false
        if (closedBases.contains(base)) return true
        if (roomFloodsLeft <= 0) return false
        roomFloodsLeft--
        val x = BlockPos.getX(base)
        val y = BlockPos.getY(base)
        val z = BlockPos.getZ(base)
        if (y < routeMinY || y > routeMaxY) return false
        val result = wayOut(x, y, z, routeMinY, routeMaxY, surfaceRoom, joinsCarrier, roomQueue, roomSeen, FLOOD_CAP, solidCell)
        if (result != WayOut.SHUT) return false
        closedBases.addAll(roomSeen)
        return true
    }

    /** The walker's body base cell in the walk frame. Its position sits on the support, so the base is off it along up. */
    private fun walkerBase(walker: ConstriliarEntity): Long {
        val up = walker.serverUp()
        framePt.set(walker.x + up.x * HALF, walker.y + up.y * HALF, walker.z + up.z * HALF)
        walkShip?.worldToShip?.transformPosition(framePt)
        return BlockPos.asLong(Mth.floor(framePt.x), Mth.floor(framePt.y), Mth.floor(framePt.z))
    }

    /** The plan's lowest and highest layer in [frame]: the plan's own frame, or the world through its ship. */
    private fun frameBaseY(job: BuildJob, frame: Ship?): Int = if (frame != null) job.anchor.pos.y else job.worldBaseY(level)
    private fun frameTopY(job: BuildJob, frame: Ship?): Int = if (frame != null) job.planTopY else job.worldTopY(level)

    /**
     * A body base at ([x], [y], [z]) holds on a solid block beside it, laid out on that face by the walker's own fit
     * test, so this gate and the walker's planner agree. Ships and other walkers count on top, as for a floor.
     */
    private fun holdsOnSurface(x: Int, y: Int, z: Int): Boolean {
        val walker = standWalker ?: return bodyFits(x, y, z) && onSurface(x, y, z)
        for (face in ALL_FACES) {
            if (!solidAt(x + face.stepX, y + face.stepY, z + face.stepZ)) continue
            if (walker.bodyFitsOn(surfaceCursor.set(x, y, z), face, surfaceShips) && shipsClearOn(x, y, z, face)) return true
        }
        return false
    }

    /** No ship or other walker is in the room of a body on base ([x], [y], [z]) laid out on [face]. */
    private fun shipsClearOn(x: Int, y: Int, z: Int, face: Direction): Boolean {
        val shape = bodyShape
        for (layer in 0 until (shape?.height ?: 2)) {
            if (!bodyLayer(x, y, z, layer, maxOf(shape?.radiusAt(layer) ?: 0, 0), bodyK, face)) return false
            if (!shipsClear(bx0, by0, bz0, bx1, by1, bz1, walkersBlock = true, frame = walkShip)) return false
        }
        return true
    }

    /** A body base at ([x], [y], [z]) touches a solid block to stand or climb on: below, beside, or over the body. */
    private fun onSurface(x: Int, y: Int, z: Int): Boolean =
        solidAt(x, y - 1, z) || solidAt(x + 1, y, z) || solidAt(x - 1, y, z) || solidAt(x, y, z + 1) || solidAt(x, y, z - 1) ||
            solidAt(x, y + Mth.ceil((bodyShape?.height ?: 2) * bodyK - SCALE_EPS), z)

    private fun solidAt(x: Int, y: Int, z: Int): Boolean {
        surfaceCursor.set(x, y, z)
        if (!level.isLoaded(surfaceCursor)) return false
        return !level.getBlockState(surfaceCursor).getCollisionShape(level, surfaceCursor).isEmpty || shipBlockAt(x, y, z) != null
    }

    /**
     * Takes into [surfaceShips] the ships (not walkers, not the carrier) round [walker] and the target column ([tx],
     * [ty], [tz]) in a world-frame search: the walker's planner climbs their hulls, so the search must see them too.
     */
    private fun gatherSurfaceShips(job: BuildJob, walker: ConstriliarEntity?, tx: Int, ty: Int, tz: Int) {
        surfaceShips.clear()
        if (walkShip != null) return
        val pad = (walkRings + ROUTE_PAD + 1).toDouble()
        val wx = walker?.x ?: tx.toDouble()
        val wy = walker?.y ?: ty.toDouble()
        val wz = walker?.z ?: tz.toDouble()
        val base = frameBaseY(job, null)
        val top = frameTopY(job, null)
        val minY = minOf(wy, ty.toDouble(), base.toDouble()) - walkBelow - (top - base) - 3.0
        val maxY = maxOf(wy, ty.toDouble(), top.toDouble()) + walkAbove + 3.0
        surfaceBox.setMin(minOf(wx, tx.toDouble()) - pad, minY, minOf(wz, tz.toDouble()) - pad)
        surfaceBox.setMax(maxOf(wx, tx.toDouble()) + pad + 1.0, maxY, maxOf(wz, tz.toDouble()) + pad + 1.0)
        val dim = level.dimensionId
        for (ship in level.shipObjectWorld.loadedShips.getIntersecting(surfaceBox, dim)) {
            if (ship.id == carrierShip || ConstriliarImpactSounds.walkerOf(dim, ship.id) != null) continue
            surfaceShips.add(ship)
        }
    }

    /**
     * The colliding block of a [surfaceShips] ship at the centre of world cell ([x], [y], [z]), as the walker's planner
     * reads ship cells, with its shipyard pos left in [surfaceShipPos]; null when none.
     */
    private fun shipBlockAt(x: Int, y: Int, z: Int): BlockState? {
        for (i in surfaceShips.indices) {
            val ship = surfaceShips[i]
            val bounds = ship.shipAABB ?: continue
            ship.worldToShip.transformPosition(surfacePt.set(x + HALF, y + HALF, z + HALF))
            surfaceShipPos.set(Mth.floor(surfacePt.x), Mth.floor(surfacePt.y), Mth.floor(surfacePt.z))
            if (surfaceShipPos.x < bounds.minX() || surfaceShipPos.x > bounds.maxX() || surfaceShipPos.y < bounds.minY() ||
                surfaceShipPos.y > bounds.maxY() || surfaceShipPos.z < bounds.minZ() || surfaceShipPos.z > bounds.maxZ()
            ) {
                continue
            }
            if (!level.isLoaded(surfaceShipPos)) continue
            val state = level.getBlockState(surfaceShipPos)
            if (!state.getCollisionShape(level, surfaceShipPos).isEmpty) return state
        }
        return null
    }

    /** A [surfaceShips] block fills world cell ([x], [y], [z]) and its [side] face holds a body. */
    private fun shipFaceSturdy(x: Int, y: Int, z: Int, side: Direction): Boolean =
        shipBlockAt(x, y, z)?.isFaceSturdy(level, surfaceShipPos, side) == true

    /** Block ([x], [y], [z]) of the walk frame, or a [surfaceShips] block there, has a sturdy [side] face. */
    private fun sturdyFace(x: Int, y: Int, z: Int, side: Direction): Boolean {
        scratch.set(x, y, z)
        if (!level.isLoaded(scratch)) return false
        return level.getBlockState(scratch).isFaceSturdy(level, scratch, side) || shipFaceSturdy(x, y, z, side)
    }

    /**
     * Sets [colWall] and [colWallFace] to the wall spot of walk-frame column ([x], [z]), from [y] + [walkAbove] down to
     * [y] - [walkBelow], whose gem comes nearest the first target point; [NO_POS] when none. Bounded: the band times
     * four faces.
     */
    private fun scanWall(level: ServerLevel, job: BuildJob, x: Int, y: Int, z: Int) {
        colWall = NO_POS
        colWallFace = FLOOR_FACE
        colCeiling = NO_POS
        var best = Double.MAX_VALUE
        var bestCeiling = Double.MAX_VALUE
        for (wy in y + walkAbove downTo y - walkBelow) {
            val cell = BlockPos.asLong(x, wy, z)
            for (face in HORIZONTAL_FACES) {
                val d = spotGemDistSq(cell, face.get3DDataValue())
                if (d >= best || !wallStandable(level, job, x, wy, z, face)) continue
                colWall = cell
                colWallFace = face.get3DDataValue()
                best = d
            }
            // Under a ceiling: the carrier hangs beneath a bowsprit or a crow's nest to place the cells under it.
            val d = spotGemDistSq(cell, CEILING_FACE)
            if (d < bestCeiling && wallStandable(level, job, x, wy, z, Direction.UP)) {
                colCeiling = cell
                bestCeiling = d
            }
        }
    }

    private fun spotGemDistSq(cell: Long, face: Int): Double {
        val dx = spotGemX(cell, face, walkLift) - targetPts[0]
        val dy = spotGemY(cell, face, walkLift) - targetPts[1]
        val dz = spotGemZ(cell, face, walkLift) - targetPts[2]
        return dx * dx + dy * dy + dz * dz
    }

    /**
     * The body can hold on the wall beside cell ([x], [y], [z]) on support [face]: a sturdy wall face, room laid out
     * from it with no plan cell, ship or walker in it, no floor under the cell (a floor spot holds that cell), and
     * the walker's own goal rules on that face.
     */
    @Suppress("ReturnCount") // One early exit per rule.
    private fun wallStandable(level: ServerLevel, job: BuildJob, x: Int, y: Int, z: Int, face: Direction): Boolean {
        if (!freeCell(level, job, x, y, z) || solidAt(x, y - 1, z)) return false
        val sx = x + face.stepX
        val sy = y + face.stepY
        val sz = z + face.stepZ
        if (!sturdyFace(sx, sy, sz, face.opposite)) return false
        val shape = bodyShape
        for (layer in 0 until (shape?.height ?: 2)) {
            if (!bodyLayer(x, y, z, layer, maxOf(shape?.radiusAt(layer) ?: 0, 0), bodyK, face)) return false
            for (cx in lx0..lx1) {
                for (cy in ly0..ly1) {
                    for (cz in lz0..lz1) if (!freeCell(level, job, cx, cy, cz)) return false
                }
            }
            if (!shipsClear(bx0, by0, bz0, bx1, by1, bz1, walkersBlock = true, frame = walkShip)) return false
        }
        val walker = standWalker ?: return true
        val reject = walker.standReject(scratch.set(sx, sy, sz), standOthers, face)
        if (reject != ConstriliarSurfaceNavigator.STAND_OK) {
            standRejects[reject]++
            return false
        }
        if (walker.lastGoalHoldsWork()) return true
        beamFloors++
        return false
    }

    // World-frame ship surfaces: empty while the walk frame is a ship's shipyard, where its blocks are read directly.
    private val surfaceShips = ArrayList<Ship>()
    private val surfaceBox = AABBd()
    private val surfacePt = Vector3d()
    private val surfaceShipPos = BlockPos.MutableBlockPos()

    /**
     * Sets [colNearest] to the walk-frame floor from [y] + [walkAbove] down to [y] - [walkBelow] that puts the
     * gem nearest the target height [targetY], and [colLowest] to the lowest floor down to the plan's base, so the
     * ground stays a choice under high cells. Either is [NO_POS] when the column has none.
     */
    private fun scanColumn(level: ServerLevel, job: BuildJob, x: Int, y: Int, z: Int, targetY: Double) {
        colNearest = NO_POS
        colLowest = NO_POS
        var bestGap = Double.MAX_VALUE
        val base = frameBaseY(job, walkShip)
        val bottom = maxOf(minOf(y - walkBelow, base - 1), y - walkBelow - (frameTopY(job, walkShip) - base + 1) - 2)
        for (fy in y + walkAbove downTo bottom) {
            if (!standable(level, job, x, fy, z)) continue
            val floor = BlockPos.asLong(x, fy, z)
            colLowest = floor
            if (fy < y - walkBelow) continue
            val gap = Math.abs(fy + 1.0 + walkLift - targetY)
            if (gap < bestGap) {
                colNearest = floor
                bestGap = gap
            }
        }
    }

    /**
     * A loaded sturdy top with room above for the walker's whole body, layer by layer as its route planner
     * wants it ([ConstriliarCargoShape.radiusAt]), all left empty by the plan. In the world frame no ship block may
     * be in that room either, by VS2's own overlap test.
     */
    private fun standable(level: ServerLevel, job: BuildJob, x: Int, y: Int, z: Int): Boolean {
        scratch.set(x, y, z)
        if (!level.isLoaded(scratch)) return false
        if (!level.getBlockState(scratch).isFaceSturdy(level, scratch, Direction.UP) && !shipFaceSturdy(x, y, z, Direction.UP)) return false
        val shape = bodyShape
        val height = shape?.height ?: 2
        for (layer in 0 until height) {
            if (!bodyLayer(x, y + 1, z, layer, maxOf(shape?.radiusAt(layer) ?: 0, 0), bodyK)) return false
            for (cx in lx0..lx1) {
                for (cy in ly0..ly1) {
                    for (cz in lz0..lz1) if (!freeCell(level, job, cx, cy, cz)) return false
                }
            }
            if (!shipsClear(bx0, by0, bz0, bx1, by1, bz1, walkersBlock = true, frame = walkShip)) return false
        }
        // m10 run1: the hover rides the body part of a block up; under a ceiling one layer above the body, the Clawhod on
        // top hit it at every stop (427 bumps) and placed nothing.
        if (!bodyLayer(x, y + 1, z, height, maxOf(shape?.radiusAt(height - 1) ?: 0, 0), bodyK)) return false
        for (cx in lx0..lx1) for (cy in ly0..ly1) for (cz in lz0..lz1) if (!freeCell(level, job, cx, cy, cz)) return false
        // The walker's planner must take it as a goal too, or the carrier walks to the nearest node it does take
        // and never arrives.
        val walker = standWalker ?: return true
        val reject = walker.standReject(scratch.set(x, y, z), standOthers)
        if (reject != ConstriliarSurfaceNavigator.STAND_OK) {
            standRejects[reject]++
            return false
        }
        // Fewer than 3 quadrants with a foot or a grip hold the walker to cross, not to park through a work cycle.
        if (walker.lastGoalHoldsWork()) return true
        beamFloors++
        return false
    }

    private fun planWants(job: BuildJob, x: Int, y: Int, z: Int): Boolean {
        val f = planCellOf(job, x, y, z)
        return job.planWantsBlockAt(level, BlockPos.getX(f), BlockPos.getY(f), BlockPos.getZ(f))
    }

    private fun freeCell(level: ServerLevel, job: BuildJob, x: Int, y: Int, z: Int): Boolean {
        scratch.set(x, y, z)
        return level.isLoaded(scratch) && level.getBlockState(scratch).getCollisionShape(level, scratch).isEmpty &&
            !planWants(job, x, y, z)
    }

    /**
     * Takes the walker's whole body shape, the walkers round it, and the walk frame for the next floor search: the
     * plan ship's shipyard while the walker stands on any face of it, else the world. The gem and the lift go into it.
     */
    private fun clearFor(walker: ConstriliarEntity, job: BuildJob) {
        bodyShape = walker.navShape()
        standWalker = walker
        standOthers = walker.otherWalkersNear(walker.position())
        walkShip = walkFrame(job, walker)
        walkGem.set(gem)
        walkShip?.worldToShip?.transformPosition(walkGem)
        framePt.set(walker.x, walker.y, walker.z)
        walkShip?.worldToShip?.transformPosition(framePt)
        walkLift = walkGem.y - framePt.y
        val frameScale = walkShip?.transform?.shipToWorldScaling?.x() ?: 1.0
        bodyK = carrierScale / frameScale
        walkReach = reachNow / frameScale
        // The walker stops within its arrival radius in world blocks, whatever frame the spot is in.
        walkMargin = WORK_SPOT_MARGIN / frameScale
        walkRings = workSpotRings(walkReach, walkMargin)
        walkAbove = Math.ceil(walkReach).toInt().coerceIn(1, MAX_FLOOR_BAND)
        walkBelow = walkAbove - 1
        walkAt.set(framePt)
        walkArrive = ConstriliarOrderArrival.RADIUS / frameScale
    }

    /** The plan's ship when [walker] stands on any face of it, else null for the world. */
    private fun walkFrame(job: BuildJob, walker: ConstriliarEntity): Ship? {
        val ship = job.planShip(level) ?: return null
        if (walkFrameAt != level.gameTime || walkFrameWalker != walker.uuid) {
            walkFrameAt = level.gameTime
            walkFrameWalker = walker.uuid
            walkFrameOn = walker.standsOnShip(ship.id)
        }
        return if (walkFrameOn) ship else null
    }

    /** The ship that carries this Clawhod's plan, or null for a world job or none. */
    private fun jobShip(): Ship? = jobId?.let { BuildJobs.get(level).job(it) }?.planShip(level)

    /** Where [walker] stands in [frame] (null: the world), in world block sizes: a moving or turning deck keeps it still. */
    private fun deckPoint(walker: ConstriliarEntity, frame: Ship?, out: Vector3d): Vector3d =
        out.set(walker.x, walker.y, walker.z).toDeck(frame?.worldToShip, frame?.transform?.shipToWorldScaling?.x() ?: 1.0)

    /** The cell of [frame] (null: the world) that [walker] stands in. */
    private fun deckCell(walker: ConstriliarEntity, frame: Ship?): Long {
        if (frame == null) return walker.blockPosition().asLong()
        frame.worldToShip.transformPosition(deckPt.set(walker.x, walker.y, walker.z))
        return BlockPos.asLong(Mth.floor(deckPt.x), Mth.floor(deckPt.y), Mth.floor(deckPt.z))
    }

    private var walkFrameAt = Long.MIN_VALUE
    private var walkFrameWalker: UUID? = null
    private var walkFrameOn = false

    /** The centre of level block [packed] (the world, or any ship's shipyard) as a point in [frame] (null: world). */
    private fun toFrame(frame: Ship?, packed: Long, out: Vector3d): Vector3d {
        val x = BlockPos.getX(packed)
        val y = BlockPos.getY(packed)
        val z = BlockPos.getZ(packed)
        out.set(x + HALF, y + HALF, z + HALF)
        if (level.isBlockInShipyard(x, y, z)) {
            val ship = level.getShipManagingPos(out)
            if (ship != null && ship.id == frame?.id) return out
            ship?.shipToWorld?.transformPosition(out)
        }
        frame?.worldToShip?.transformPosition(out)
        return out
    }

    /** Writes the walk-frame point of level block [packed] into [out] at [at]. */
    private fun framePoint(packed: Long, out: DoubleArray, at: Int) {
        toFrame(walkShip, packed, framePt)
        out[at] = framePt.x
        out[at + 1] = framePt.y
        out[at + 2] = framePt.z
    }

    /** Why floors of the last search failed the walker's own goal rules, by [ConstriliarSurfaceNavigator] code. */
    private fun rejectNote(): String {
        val sb = StringBuilder()
        for (i in 1 until standRejects.size) {
            if (standRejects[i] == 0) continue
            if (sb.isNotEmpty()) sb.append(", ")
            sb.append(ConstriliarSurfaceNavigator.STAND_NAMES[i]).append(" x").append(standRejects[i])
        }
        noteCount(sb, "too few footholds", beamFloors)
        noteCount(sb, "failed lately", failedFloors)
        noteCount(sb, "no route from the carrier", routeFloors)
        noteCount(sb, "walled in once built", enclosedFloors)
        noteCount(sb, "in a room the carrier cannot climb back from", closedFloors)
        noteCount(sb, "the carrier is there now", hereFloors)
        return if (sb.isEmpty()) "" else "; floors refused: $sb"
    }

    private fun noteCount(sb: StringBuilder, name: String, count: Int) {
        if (count == 0) return
        if (sb.isNotEmpty()) sb.append(", ")
        sb.append(name).append(" x").append(count)
    }

    // ---- redstone mining: no plan and no job. The user's rules: only a powered Clawhod with a tool mines, in reach
    // on the facing side, the world and every ship but its own; always the closest block first, whatever tool it needs.

    private var mining = false
    private var mineCursor = MineCursor(MINE_RADIUS)
    private var mineCursorRadius = MINE_RADIUS

    /** Restarts the sweep at the centre, with the mining radius in the carrier's scale through [frameScale]. */
    private fun restartMine(x: Int, y: Int, z: Int, frameScale: Double) {
        val r = Math.ceil(MINE_RADIUS * carrierScale / frameScale).toInt().coerceIn(1, MINE_RADIUS_CAP)
        // A new cursor only when the scale changes: its shell offsets are built once per radius.
        if (r != mineCursorRadius) {
            mineCursor = MineCursor(r)
            mineCursorRadius = r
        }
        mineCursor.restart(x, y, z)
    }
    private val mineChests = ArrayList<BlockPos>()
    private var mineFrame = FRAME_WORLD
    private var mineShip = NO_SHIP
    private var mineShips: List<Ship> = emptyList()

    /** The next sweep's frame: 0 the world, k the ship mineShips[k - 1]. One cycle sweeps them all. */
    private var sweepNext = 0

    /** Blocks this cycle found for the pass tool, over all its frames. */
    private var cycleHits = 0
    private val mineFacing = Vector3d()
    private val mineCentre = Vector3d()
    private val mineNote = ReasonNote()
    private var miner: ServerPlayer? = null

    /**
     * Chests (packed) where a tool swap failed; skipped, so a per-block swap does not fly there again. Cleared when a
     * refused chest changes ([BuildJobs.mineChestEpoch]) and at each new cycle.
     */
    private val mineSwapRefused = HashSet<Long>()
    private var mineSwapEpoch = 0

    /** Clears [mineSwapRefused] once a refused chest changed, as it may now have room or the tool. */
    private fun syncSwapRefused(jobs: BuildJobs) {
        if (jobs.mineChestEpoch == mineSwapEpoch) return
        mineSwapEpoch = jobs.mineChestEpoch
        mineSwapRefused.clear()
    }

    /** The tool broke while mining: a new one may come from a chest. With no tool at all, nothing is mined. */
    private var toolBroke = false

    private inline fun mineSay(why: MineWhy, arg: Int = 0, detail: () -> String) {
        if (mineNote.changed(why, arg)) MineLog.line(be.workerId, why, detail())
    }

    private fun minerActor(level: ServerLevel): ServerPlayer =
        miner?.takeIf { it.level() === level } ?: SpellPlatform.fakePlayer(level, MINER_PROFILE).also { miner = it }

    private fun tickMine(level: ServerLevel) {
        if (!mining) {
            mining = true
            mineNote.clear()
            sweepNext = 0
            firstMine = true
            quietSweeps = false
            mineBlocked = false
            mineSwapRefused.clear()
            startSweep(level)
            mineSay(MineWhy.STARTED) {
                val ships = if (level.getShipManagingPos(be.blockPos) != null) "other ships" else "ships"
                "redstone signal: mines the world and $ships in reach on the facing side, never its own ship"
            }
        }
        if (level.gameTime % IDLE_RETRY_TICKS == 0L || mineChests.isEmpty()) collectChests(level, mineChests)
        for (h in hands) if (!h.relaying && h.stage != Stage.HOME && level.gameTime >= h.arriveAt) mineArrive(level, h)
        val toolHand = hands.firstOrNull { !it.tool().isEmpty }
        if (toolHand == null) {
            if (hands.any { it.stage != Stage.HOME }) return
            if (!toolBroke) {
                mineSay(MineWhy.NO_TOOL) {
                    val contents = hands.joinToString(" | ") { h -> h.slots.joinToString { "${it.count} ${BuildLog.itemName(it.item)}" } }
                    "no tool in a hand; a Clawhod mines only with a tool (hands: $contents)"
                }
                return
            }
            return mineNext(level)
        }
        // The user's rule: the hand without the tool carries the drops, while the tool hand goes on mining.
        val carrier = hands.firstOrNull { it !== toolHand }
        if (carrier != null && carrier.stage == Stage.HOME && !carrier.relaying) carrierStep(level, carrier)
        if ((toolHand.stage == Stage.HOME || toolHand.cutChain) && !toolHand.relaying) mineNext(level)
    }

    /** The carrier could not take the floating drops and the next block's: it unloads even with free room. */
    private var mineBlocked = false

    /** True until this start mined its first block, for one log line. */
    private var firstMine = true

    /** Empty sweeps log until MINED_OUT; then they are quiet until a block is mined again. */
    private var quietSweeps = false

    /** The carrier hand collects loose items in reach, then takes a full load to a chest or up a chain. */
    private fun carrierStep(level: ServerLevel, carrier: Hand) {
        if (looseScanned && startLoose(carrier, idle = false)) return
        if (!carrier.hasCargo()) return
        val full = carrier.slots.none { it.isEmpty } || looseWaits(carrier)
        if (full || mineBlocked || quietSweeps) mineUnload(level, minerActor(level), carrier)
    }

    private fun stopMine() {
        if (!mining) return
        mining = false
        toolBroke = false
        for (h in hands) {
            h.mineTask = null
            h.fetchItem = null
            if (h.stage != Stage.HOME) flyHome(h)
        }
        MineLog.line(be.workerId, MineWhy.STOPPED, "the redstone signal ended, or the Clawhod joined a job")
    }

    /**
     * A new sweep of one frame (the user's rule): the world first, then each ship in reach but the one this Clawhod
     * sits on.
     */
    private fun startSweep(level: ServerLevel) {
        val own = level.getShipManagingPos(be.blockPos)
        val ship = if (sweepNext == 0) null else mineShips.getOrNull(sweepNext - 1)
        if (ship == null) {
            mineSwapRefused.clear()
            cycleHits = 0
            mineShips = level.getShipsIntersecting(AABB(gem.x, gem.y, gem.z, gem.x, gem.y, gem.z).inflate(reachNow))
                .filter { it.id != own?.id }
            sweepNext = 1
            mineFrame = FRAME_WORLD
            mineShip = NO_SHIP
            recentreMine()
            return
        }
        sweepNext++
        mineFrame = FRAME_SHIP
        mineShip = ship.id
        recentreMine()
    }

    /** Looks again from the gem out, in the sweep's frame; the gem moves with the ship that carries the Clawhod. */
    private fun recentreMine() {
        if (mineFrame == FRAME_WORLD) {
            restartMine(Mth.floor(gem.x), Mth.floor(gem.y), Mth.floor(gem.z), 1.0)
            return
        }
        val ship = mineShips.firstOrNull { it.id == mineShip }
        if (ship == null) {
            mineCursor.rewind()
            return
        }
        mineCentre.set(gem)
        ship.worldToShip.transformPosition(mineCentre)
        restartMine(Mth.floor(mineCentre.x), Mth.floor(mineCentre.y), Mth.floor(mineCentre.z), ship.transform.shipToWorldScaling.x())
    }

    private fun mineNext(level: ServerLevel) {
        val actor = minerActor(level)
        val scan = mineCursor.nextMinable(MINE_SCAN_PER_TICK) { x, y, z ->
            scratch.set(x, y, z)
            // The user's rule: two Clawhods never go for the same block; the sweep moves on.
            mineable(level, actor, scratch) && !breaksElsewhere(scratch.asLong())
        }
        when (scan) {
            MineScan.FOUND -> startMine(level, actor, scratch.immutable(), level.getBlockState(scratch))
            MineScan.ENDED -> endSweep(level)
            MineScan.BUDGET -> Unit
        }
    }

    /** At the end of a cycle that found nothing in any frame: mined out. */
    private fun endSweep(level: ServerLevel) {
        if (!quietSweeps) {
            val frame = if (mineFrame == FRAME_WORLD) "the world" else "ship $mineShip"
            MineLog.line(be.workerId, MineWhy.SWEEP_EMPTY, "the sweep of $frame found nothing to mine")
        }
        cycleHits += mineCursor.hits
        val cycleEnd = sweepNext > mineShips.size
        if (cycleEnd && cycleHits == 0) {
            quietSweeps = true
            mineSay(MineWhy.MINED_OUT) { "nothing left to mine in reach on the facing side" }
            for (h in hands) if (h.cutChain) flyHome(h)
        }
        if (cycleEnd) sweepNext = 0
        startSweep(level)
    }

    @Suppress("ReturnCount") // One return per rule reads clearer than one long condition.
    private fun mineable(level: ServerLevel, actor: ServerPlayer, pos: BlockPos): Boolean {
        if (!level.isLoaded(pos)) return false
        val state = level.getBlockState(pos)
        if (state.isAir || state.block is LiquidBlock) return false
        if (mineFrame == FRAME_WORLD) {
            if (level.isBlockInShipyard(pos)) return false
        } else if (level.getShipManagingPos(pos)?.id != mineShip) {
            return false
        }
        if (!worldCentre(pos, target) || target.distanceSquared(gem) > reachNow * reachNow) return false
        if (!inFront(target.x - gem.x, target.y - gem.y, target.z - gem.z, mineFacing.x, mineFacing.y, mineFacing.z)) return false
        if (state.getDestroySpeed(level, pos) < 0f) return false
        // Another Clawhod, or a walker's plate, is never ore.
        if (state.`is`(EKBlocks.CLAWHOD.get()) || state.`is`(EKBlocks.CONSTRILIAR_PLATFORM.get())) return false
        if (level.getBlockEntity(pos)?.holdsContents() == true) return false
        if (!mayEdit(level, actor, pos) || !SpellPlatform.mayBreak(level, pos, state, actor)) {
            mineSay(MineWhy.REFUSED) { "a block permission check refused ${BuildLog.blockName(state)} at ${pos.toShortString()}; skipped" }
            return false
        }
        return true
    }

    /** Sends the tool hand to [pos]; first to a chest for the block's tool, or a new tool when the last one broke. */
    private fun startMine(level: ServerLevel, actor: ServerPlayer, pos: BlockPos, state: BlockState) {
        val holder = hands.firstOrNull { !it.tool().isEmpty }
        if (holder == null) {
            // The user's rule: no tool, no mining; only a tool that broke here is replaced from a chest.
            val taker = hands.firstOrNull { h -> h.slots.any { it.isEmpty } }
            if (taker != null && mineToolFetch(level, actor, taker, state, pos, matchOnly = false)) return
            mineSay(MineWhy.NO_TOOL) { "its tool broke and no chest in reach has one for ${BuildLog.blockName(state)}; no mining" }
            return
        }
        if (mineSwap(level, actor, holder, state, pos)) {
            recentreMine()
            return
        }
        if (!mineFits(level, actor, pos, state, holder.tool())) {
            mineBlocked = true
            flyHome(holder)
            recentreMine()
            mineSay(MineWhy.DROPS_WAIT) {
                "the floating drops in reach and the drops of ${BuildLog.blockName(state)} at ${pos.toShortString()} " +
                    "do not fit in the carrier hand; mining waits for the carrier"
            }
            return
        }
        holder.mineTask = BuildTask(TaskKind.CUT, pos.asLong(), pos, state, null)
        holder.cutChain = false
        holder.stage = Stage.CELL
        fly(holder, pos)
        // The user's rule: closest first, so the next pick looks again from the gem out.
        recentreMine()
    }

    /**
     * The user's rule: closest block first, whatever tool it needs. A hand without the block's tool type swaps at a
     * chest in reach for one, else for the pickaxe fallback; with neither, the tool it holds breaks the block.
     */
    private fun mineSwap(level: ServerLevel, actor: ServerPlayer, h: Hand, state: BlockState, pos: BlockPos): Boolean {
        if (toolRank(h.tool(), state) == TOOL_MATCH) return false
        if (mineToolFetch(level, actor, h, state, pos, matchOnly = true)) {
            mineSay(MineWhy.TOOL_FETCH, pos.hashCode()) { "a chest in reach has the tool for ${BuildLog.blockName(state)}; swaps before mining it" }
            return true
        }
        if (h.tool().item is PickaxeItem || !mineToolFetch(level, actor, h, state, pos, matchOnly = false)) return false
        mineSay(MineWhy.TOOL_FETCH, pos.hashCode()) { "no chest in reach has the tool for ${BuildLog.blockName(state)}; swaps for a pickaxe" }
        return true
    }

    /**
     * Sends [h] to the chest in reach with the best tool for [state] (only its tool type with [matchOnly]); then on
     * to [pos]. False when no chest has one.
     */
    @Suppress("LongParameterList") // Each value is one part of the trip: who, what for, where, and which tools count.
    private fun mineToolFetch(
        level: ServerLevel, actor: ServerPlayer, h: Hand, state: BlockState, pos: BlockPos, matchOnly: Boolean,
    ): Boolean {
        syncSwapRefused(BuildJobs.get(level))
        val found = bestToolIn(
            level, mineChests, state, matchOnly, usable = { mayEdit(level, actor, it) },
            skip = { at, _ -> at.asLong() in mineSwapRefused },
        ) ?: return false
        val bestPos = found.pos
        val bestItem = found.item
        h.mineTask = BuildTask(TaskKind.CUT, pos.asLong(), pos, state, null)
        h.supply = bestPos
        h.fetchItem = bestItem
        h.cutChain = false
        h.stage = Stage.FETCH
        fly(h, bestPos)
        return true
    }

    private fun mineArrive(level: ServerLevel, h: Hand) {
        when (h.stage) {
            Stage.RETURN -> h.stage = Stage.HOME
            Stage.FETCH -> if (lidReady(h)) mineFetched(level, h)
            Stage.LOOSE -> looseArrive(h, idle = !mining)
            Stage.CELL -> {
                val t = h.mineTask
                if (t == null) {
                    if (!h.cutChain) flyHome(h)
                    return
                }
                val tool = h.tool()
                // The user's rule: no tool, no breaking.
                if (tool.isEmpty) return flyHome(h)
                if (!punch(level, h, t, tool)) return
                breakMined(level, h, t.pos)
                h.mineTask = null
                // The user's rule: the tool hand goes on from this cell; with a broken tool it goes home.
                if (h.tool().isEmpty) flyHome(h) else h.cutChain = true
            }
            Stage.UNLOAD -> {
                if (!lidReady(h)) return
                h.supply?.let { depositMined(level, minerActor(level), h, it) }
                flyHome(h)
            }
            else -> flyHome(h)
        }
    }

    private fun mineFetched(level: ServerLevel, h: Hand) {
        val at = h.supply
        val item = h.fetchItem
        h.supply = null
        h.fetchItem = null
        val actor = minerActor(level)
        val container = at?.let { HopperBlockEntity.getContainerAt(level, it) }
        val why = when {
            at == null || item == null || container == null -> "the chest is gone"
            !mayEdit(level, actor, at) -> "a block permission check refused the chest"
            else -> takeToolInto(h, container, item)
        }
        if (why != null) {
            mineSay(MineWhy.NO_TOOL) { "took no tool: $why" }
            if (at != null) {
                val jobs = BuildJobs.get(level)
                syncSwapRefused(jobs)
                mineSwapRefused.add(at.asLong())
                jobs.watchRefusedChest(at)
            }
            h.mineTask = null
            return flyHome(h)
        }
        toolBroke = false
        mineSay(MineWhy.TOOL_FETCH, item.hashCode()) { "takes a ${item?.let(BuildLog::itemName)} from ${at?.toShortString()} for the next block" }
        val t = h.mineTask ?: return flyHome(h)
        if (!mineFits(level, actor, t.pos, level.getBlockState(t.pos), h.tool())) {
            h.mineTask = null
            return flyHome(h)
        }
        h.stage = Stage.CELL
        fly(h, t.pos)
    }

    /**
     * The user's rule: no mining while the loose items in reach and this block's drops would not fit in the carrier
     * hand, the one hand that collects while the tool hand mines.
     */
    private fun mineFits(level: ServerLevel, actor: ServerPlayer, pos: BlockPos, state: BlockState, tool: ItemStack): Boolean {
        val carrier = hands.firstOrNull { it.tool().isEmpty } ?: return false
        return looseFits(Block.getDrops(state, level, pos, level.getBlockEntity(pos), actor, tool), carrier)
    }

    private fun breakMined(level: ServerLevel, h: Hand, pos: BlockPos) {
        val actor = minerActor(level)
        if (!mineable(level, actor, pos)) {
            mineSay(MineWhy.SKIPPED, pos.hashCode()) { "the block at ${pos.toShortString()} is gone or left the mining area; next block" }
            return
        }
        val state = level.getBlockState(pos)
        val tool = h.tool()
        val drops = Block.getDrops(state, level, pos, level.getBlockEntity(pos), actor, tool)
        level.levelEvent(LevelEvent.PARTICLES_DESTROY_BLOCK, pos, Block.getId(state))
        level.removeBlock(pos, false)
        level.gameEvent(GameEvent.BLOCK_DESTROY, pos, GameEvent.Context.of(state))
        val toolItem = tool.item
        if (h.wearTool(level, pos, state)) {
            toolBroke = true
            mineSay(MineWhy.TOOL_BROKE) { "the ${BuildLog.itemName(toolItem)} broke on ${BuildLog.blockName(state)} at ${pos.toShortString()}" }
        }
        if (firstMine) {
            firstMine = false
            MineLog.line(be.workerId, MineWhy.MINED, "first block: ${BuildLog.blockName(state)} at ${pos.toShortString()}")
        }
        quietSweeps = false
        for (drop in drops) popFloating(level, pos, drop)
        looseAt = 0L
        mineBlocked = false
    }

    /**
     * Sends a hand with items to a chest in reach with room, one that already holds the item first (like with like);
     * with none, a chain of idle Clawhods takes them to a chest, or mining waits.
     */
    private fun mineUnload(level: ServerLevel, actor: ServerPlayer, h: Hand) {
        val first = h.firstCargo() ?: return
        val at = likeForLike(level, actor, mineChests, first)
        if (at != null) {
            h.supply = at
            h.stage = Stage.UNLOAD
            fly(h, at)
            mineSay(MineWhy.UNLOAD, at.hashCode()) { "the carrier hand takes the load to ${at.toShortString()}" }
            return
        }
        if (requestReverse(level, h)) return
        mineSay(MineWhy.HANDS_FULL) {
            "the hands cannot take the next block's drops and no chest or chain takes them; mining waits " +
                chestRefusals(level, actor, first)
        }
    }

    /** Why each collected chest refused [stack], for the HANDS_FULL line; built only when the line logs. */
    private fun chestRefusals(level: ServerLevel, actor: ServerPlayer, stack: ItemStack): String {
        if (mineChests.isEmpty()) return "(no container in reach of ${be.blockPos.toShortString()} or the gem)"
        val sb = StringBuilder("(${mineChests.size} in reach:")
        for (at in mineChests.take(CHEST_REFUSALS_SHOWN)) {
            val container = if (level.isLoaded(at)) HopperBlockEntity.getContainerAt(level, at) else null
            val why = when {
                !level.isLoaded(at) -> "not loaded"
                !mayEdit(level, actor, at) -> "refused"
                container == null -> "no container"
                container.roomFor(stack) <= 0 -> "full"
                else -> "takes it"
            }
            sb.append(' ').append(at.toShortString()).append('=').append(why).append(';')
        }
        return sb.append(')').toString()
    }

    /** The first chest in [chests] that already holds [stack] and has room, else the first with room; permission checked. */
    private fun likeForLike(level: ServerLevel, actor: ServerPlayer, chests: List<BlockPos>, stack: ItemStack): BlockPos? {
        var roomy: BlockPos? = null
        for (at in chests) {
            if (!level.isLoaded(at) || !mayEdit(level, actor, at)) continue
            val container = HopperBlockEntity.getContainerAt(level, at) ?: continue
            if (container.roomFor(stack) <= 0) continue
            if (container.holdsSame(stack)) return at
            if (roomy == null) roomy = at
        }
        return roomy
    }

    private fun depositMined(level: ServerLevel, actor: ServerPlayer, h: Hand, at: BlockPos) {
        h.supply = null
        // The carrier may have walked the chest away during the flight; the load then waits for the next unload.
        if (!reaches(at.asLong()) || !mayEdit(level, actor, at)) return
        val container = HopperBlockEntity.getContainerAt(level, at) ?: return
        val slots = h.slots
        for (i in slots.indices) {
            if (!h.isCargo(i)) continue
            slots[i] = HopperBlockEntity.addItem(null, container, slots[i], null)
        }
        if (!h.hasCargo()) h.looseLoad = false
        be.handsChanged()
    }

    /**
     * The containers this Clawhod's hands reach, in its own frame and, on a ship, in the world: read from the loaded
     * chunks' block entity maps, so no cell scan (Rule 2). At most [MAX_CHAIN_CHESTS].
     */
    internal fun collectChests(level: ServerLevel, out: MutableList<BlockPos>) {
        out.clear()
        val own = be.blockPos
        // The own frame is the carrier ship's shipyard when on a ship: its distances are unscaled, as [reaches] expects.
        val ownReach = if (level.isBlockInShipyard(own)) CLAWHOD_REACH else reachNow
        chestsAround(level, own.x + HALF, own.y + HALF, own.z + HALF, ownReach, out)
        if (level.isBlockInShipyard(own)) chestsAround(level, gem.x, gem.y, gem.z, reachNow, out)
    }

    private fun chestsAround(level: ServerLevel, x: Double, y: Double, z: Double, r: Double, out: MutableList<BlockPos>) {
        for (cx in (Mth.floor(x - r) shr 4)..(Mth.floor(x + r) shr 4)) {
            for (cz in (Mth.floor(z - r) shr 4)..(Mth.floor(z + r) shr 4)) {
                val chunk = level.chunkSource.getChunkNow(cx, cz) ?: continue
                for ((pos, entity) in chunk.blockEntities) {
                    if (out.size >= MAX_CHAIN_CHESTS) return
                    if (entity !is Container || !withinReach(x, y, z, pos.x, pos.y, pos.z, r)) continue
                    out.add(pos)
                }
            }
        }
    }

    // ---- loose items. The user's rule: hands take any loose item in reach (vanilla pickup rules, no permission
    // check) to a chest; mined and cut drops float until then.

    private val loose = ArrayList<ItemEntity>()

    /** The tick of the next scan of the reach for loose items; 0 scans on the next tick. */
    private var looseAt = 0L
    private var looseScanned = false

    // An item with a long pickup delay (thrown, or never to be picked up) counts only while fresh.
    private val looseFilter = Predicate<ItemEntity> { e ->
        e.isAlive && e.distanceToSqr(gem.x, gem.y, gem.z) <= reachNow * reachNow &&
            (!e.hasPickUpDelay() || e.age < LOOSE_FRESH_TICKS)
    }

    /** Finds the loose items in reach at a fixed cadence (Rule 2): one capped AABB query, into a reused list. */
    private fun scanLoose(level: ServerLevel) {
        looseScanned = level.gameTime >= looseAt
        if (!looseScanned) return
        looseAt = level.gameTime + LOOSE_SCAN_TICKS
        loose.clear()
        val r = reachNow
        level.getEntities(EntityType.ITEM, AABB(gem.x - r, gem.y - r, gem.z - r, gem.x + r, gem.y + r, gem.z + r), looseFilter, loose, LOOSE_MAX)
        for (e in loose) {
            if (!e.isNoGravity) continue
            level.sendParticles(ParticleTypes.PORTAL, e.x, e.y + SHIMMER_LIFT, e.z, SHIMMER_COUNT, SHIMMER_SPREAD, SHIMMER_SPREAD, SHIMMER_SPREAD, SHIMMER_SPEED)
        }
    }

    /** No job and no signal: free hands take loose items that a chest in reach takes, then put them there. */
    private fun tickIdleLoose(level: ServerLevel) {
        if (relay != null) return
        if (looseScanned) collectChests(level, mineChests)
        for (h in hands) {
            if (h.relaying || h.stage == Stage.RETURN) continue
            if (h.stage != Stage.HOME) {
                if (level.gameTime >= h.arriveAt) mineArrive(level, h)
                continue
            }
            if (!looseScanned || startLoose(h, idle = true)) continue
            if (h.looseLoad && h.hasCargo()) idleUnload(level, h)
        }
    }

    private fun idleUnload(level: ServerLevel, h: Hand) {
        val first = h.firstCargo() ?: return
        val at = likeForLike(level, minerActor(level), mineChests, first) ?: return
        h.supply = at
        h.stage = Stage.UNLOAD
        fly(h, at)
    }

    /**
     * Sends [h] to the nearest loose item in reach that it has room for and no hand claims. A working hand always
     * takes floating drops; other items, and every item for an [idle] hand, only when a chest in reach takes them,
     * so an item a full supply dropped is not taken again. An idle hand takes items only while it holds nothing
     * else. True when the hand flew.
     */
    private fun startLoose(h: Hand, idle: Boolean): Boolean {
        if (loose.isEmpty() || !h.tool().isEmpty || (idle && h.hasCargo() && !h.looseLoad)) return false
        var best: ItemEntity? = null
        var bestD = Double.MAX_VALUE
        for (e in loose) {
            if (!e.isAlive || e.hasPickUpDelay()) continue
            val d = e.distanceToSqr(gem.x, gem.y, gem.z)
            if (d >= bestD || d > reachNow * reachNow || pickupRoom(h.slots, e.item) <= 0 || claimed(e)) continue
            if ((idle || !e.isNoGravity) && !chestTakes(e.item)) continue
            best = e
            bestD = d
        }
        val e = best ?: return false
        if (h.stage == Stage.HOME) h.pos.set(gem)
        h.looseItem = e
        h.stage = Stage.LOOSE
        fly(h, e.blockPosition(), looseId = e.id)
        return true
    }

    /** A job supply in reach, or with no job a chest in reach, has room for [stack]; permission checked. */
    private fun chestTakes(stack: ItemStack): Boolean {
        val job = jobId?.let { BuildJobs.get(level).job(it) } ?: return likeForLike(level, minerActor(level), mineChests, stack) != null
        val actor = job.actor(level)
        for (pos in job.supplies) {
            if (!level.isLoaded(pos) || !reaches(pos.asLong()) || !mayEdit(level, actor, pos)) continue
            if ((HopperBlockEntity.getContainerAt(level, pos)?.roomFor(stack) ?: 0) > 0) return true
        }
        return false
    }

    /** Takes the claimed item, then flies on to the next one or home. */
    private fun looseArrive(h: Hand, idle: Boolean) {
        takeLoose(h)
        if (!startLoose(h, idle)) flyHome(h)
    }

    private fun takeLoose(h: Hand) {
        val e = h.looseItem ?: return
        h.looseItem = null
        if (!e.isAlive || e.hasPickUpDelay() || e.distanceToSqr(gem.x, gem.y, gem.z) > reachNow * reachNow) return
        val stack = e.item
        val work = h.workSlot()
        val n = pickupInsert(h.slots, stack, pickupRoom(h.slots, stack))
        if (n <= 0) return
        // The user's rule: a loose tool is carried to a chest, never used, so it never becomes the working tool.
        if (isToolItem(stack.item)) for (i in 0 until HAND_SLOTS) if (i != work && isClawhodTool(h.slots[i])) h.setCarried(i, true)
        // setItem, not shrink: the entity data syncs the new count to clients.
        if (n >= stack.count) e.discard() else e.item = stack.copyWithCount(stack.count - n)
        h.looseLoad = true
        be.handsChanged()
    }

    internal fun chases(e: ItemEntity): Boolean = hands.any { it.looseItem === e }

    // Mining claims are the hands' mine tasks, read across the level's Clawhods: no shared map to go stale.
    // A claim ends when the task does: on the break, an abort, a stop, an unload or the Clawhod's removal.

    /** A hand of this Clawhod mines [packed], or flies to it, or fetches a tool for it. */
    internal fun mines(packed: Long): Boolean {
        for (h in hands) {
            val t = h.mineTask
            if (t != null && t.pos.asLong() == packed) return true
        }
        return false
    }

    /** A hand of this Clawhod mines [packed] or holds a build-job CUT task for it. */
    internal fun breaks(packed: Long): Boolean {
        if (mines(packed)) return true
        for (h in hands) for (t in h.tasks) if (t.kind == TaskKind.CUT && t.pos.asLong() == packed) return true
        return false
    }

    private fun breaksElsewhere(packed: Long): Boolean {
        for (w in BuildJobs.get(level).relays.all) if (w !== this && w.breaks(packed)) return true
        return false
    }

    private fun minedElsewhere(packed: Long): Boolean {
        for (w in BuildJobs.get(level).relays.all) if (w !== this && w.mines(packed)) return true
        return false
    }

    private fun otherClaims(e: ItemEntity): Boolean {
        for (w in BuildJobs.get(level).relays.all) if (w !== this && w.chases(e)) return true
        return false
    }

    private fun claimed(e: ItemEntity): Boolean = chases(e) || otherClaims(e)

    /** A floating drop in reach that no other Clawhod claims waits, and [h] has no room for it. */
    private fun looseWaits(h: Hand): Boolean {
        for (e in loose) if (floatingDrop(e) && pickupRoom(h.slots, e.item) <= 0 && !otherClaims(e)) return true
        return false
    }

    private fun floatingDrop(e: ItemEntity): Boolean = e.isAlive && e.isNoGravity

    /**
     * The user's cap: the floating drops in reach that no other Clawhod claims, then [drops], all fit in the room of
     * [only], or of both hands when null.
     */
    private fun looseFits(drops: List<ItemStack>, only: Hand?): Boolean {
        val copies = ArrayList<MutableList<ItemStack>>(CLAWHOD_HANDS)
        for (h in hands) if (if (only == null) h.tool().isEmpty else h === only) copies.add(h.slots.mapTo(ArrayList(HAND_SLOTS)) { it.copy() })
        for (e in loose) {
            if (floatingDrop(e) && !otherClaims(e) && !fitsIn(copies, e.item)) return false
        }
        for (drop in drops) if (!fitsIn(copies, drop)) return false
        return true
    }

    private fun fitsIn(copies: List<MutableList<ItemStack>>, stack: ItemStack): Boolean {
        var left = stack.count
        for (slots in copies) {
            if (left == 0) break
            left -= pickupInsert(slots, stack, minOf(pickupRoom(slots, stack), left))
        }
        return left == 0
    }

    // ---- item chains. The user's rules: links work for any job, only when idle, a carrier never moves for one,
    // a broken chain returns its items, and mined items go back up a chain to supply chests.

    private var relay: RelayTask? = null

    /** A link whose chain broke while a hand held its items: they go back to a chest in reach, or up a chain. */
    private var relayReturn: RelayTask? = null

    /** The item this Clawhod asked a chain for, the chain's links, and how many arrived; or null, empty and 0. */
    private var relayWant: Item? = null
    private var relayChain: List<ClawhodWorker> = emptyList()
    private var relayGot = 0

    /** The hand whose need the open request is for. */
    private var relayHand = 0

    /** The open request went to a courier; its last load (or the ask) came at [relayAskedAt]. */
    private var relayCourier = false
    private var relayAskedAt = 0L

    /** The item a brigade of [brigadeLinks] is posted for, and when; null with no brigade out. */
    private var brigadeItem: Item? = null
    private var brigadeLinks: List<ClawhodWorker> = emptyList()
    private var brigadeAskedAt = 0L
    /** When every link first stood, or [Long.MIN_VALUE]. */
    private var brigadeStoodAt = Long.MIN_VALUE

    /** As a brigade link: the Clawhod it stands for, the cell its spot must reach and the one it tries to, and its walk. */
    private var postFor: ClawhodWorker? = null
    private var postAim = NO_POS
    private var postSecond = NO_POS
    private var postSent = false

    /** The chain that last ended with nothing delivered, as [chainSig]: the same chain is not formed again. */
    private var relayBackoff = NO_SIG
    /** A courier errand that brought nothing, as [courierSig]: no courier is asked again from here until the job progresses. */
    private var courierBackoff = NO_SIG
    private var returnBackoff = NO_SIG
    private var returnTryAt = 0L

    /** Goes up when this Clawhod takes work or a link, so a backed-off chain through it may form again. */
    internal var busyEpoch = 0
        private set

    internal val id: UUID get() = be.workerId

    internal val gemWorld: Vector3dc get() = gem

    /**
     * No own work, no mining, no link or return, nothing asked for, a hand with a free slot, and no carrier that
     * walks or will walk for a far cell: such a link stays where the chain was planned. A Clawhod whose own chain
     * is backed off may serve (the user's rule).
     */
    internal fun relayIdle(): Boolean {
        if (carrierFell || relay != null || relayReturn != null || relayWant != null || mining || moveSpot != NO_POS) return false
        // A brigade post is a link role: its hands do not search, so their noWork flags can be stale.
        if (!hands.all { it.stage == Stage.HOME && it.tasks.isEmpty() && (jobId == null || it.noWork || postFor != null) }) return false
        if (!hands.any { h -> h.tool().isEmpty && h.slots.any { it.isEmpty } }) return false
        val walker = carrier(level) ?: return true
        return !carrierWalks(walker) && hands.none { it.pick.farCell != NO_POS }
    }

    /**
     * Hand-off in reach: a Clawhod with work of its own may still be a link. Its carrier stands, and one home hand has
     * no task, no tool and a free slot; the other hand keeps working. A walk of its carrier ends the link (linkEnds).
     */
    internal fun relayHelper(): Boolean {
        if (carrierFell || relay != null || relayReturn != null || relayWant != null || mining || moveSpot != NO_POS) return false
        val walker = carrier(level) ?: return false
        if (carrierWalks(walker)) return false
        return hands.any { h -> h.stage == Stage.HOME && !h.relaying && h.tasks.isEmpty() && h.tool().isEmpty && h.slots.any { it.isEmpty } }
    }

    private fun carrierWalks(walker: ConstriliarEntity): Boolean = !walker.orderSettled() && !walker.orderFailed()

    internal fun assignRelay(task: RelayTask) {
        relay = task
        busyEpoch++
    }

    internal fun wantsRelay(item: Item): Boolean = relayWant == item

    internal fun relayFor(requester: ClawhodWorker, item: Item): Boolean = relay?.let { it.requester === requester && it.item == item } == true

    /** This Clawhod's link still passes [item] on to [next]. */
    internal fun linksTo(next: ClawhodWorker, item: Item): Boolean = relay?.let { it.next === next && it.item == item } == true

    /** Takes what fits of [stack] from the link before this one into the home hands, most room first; returns the count. */
    internal fun receiveRelay(stack: ItemStack): Int {
        val item = stack.item
        val link = relay
        val forMe = relayWant == item
        if (!forMe && (link == null || link.item != item || link.supply != null || link.own)) return 0
        var taken = 0
        for (pass in 0 until CLAWHOD_HANDS) {
            var best: Hand? = null
            var bestRoom = 0
            for (h in hands) {
                if (h.stage != Stage.HOME || h.relaying || !h.tool().isEmpty) continue
                val room = relayRoom(h.slots, item)
                if (room > bestRoom) {
                    best = h
                    bestRoom = room
                }
            }
            val h = best ?: break
            val left = stack.count - taken
            if (left <= 0) break
            taken += pickupInsert(h.slots, stack.copyWithCount(left), minOf(bestRoom, left))
        }
        if (taken <= 0) return 0
        be.handsChanged()
        if (forMe) {
            relayGot += taken
            if (relayCourier) relayAskedAt = level.gameTime
            for (x in hands) x.resetIdle()
            // Full hands: the last link holds the rest, so its link ends and returns them.
            if (taken < stack.count) endWant()
        }
        return taken
    }

    /**
     * The user's rule: a chain moves loads until the need is met, here until the hands are full of the item less
     * what the links already carry. Bounded by the chain length.
     */
    internal fun needsMore(item: Item): Boolean {
        if (relayWant != item) return false
        var room = 0
        for (h in hands) if (h.tool().isEmpty) room += relayRoom(h.slots, item)
        for (w in relayChain) room -= w.slotCountAll(item)
        return room > 0
    }

    private fun endWant() {
        if (brigadeItem != null && relayWant == brigadeItem) closeBrigade()
        relayWant = null
        relayChain = emptyList()
        relayGot = 0
        relayCourier = false
    }

    /**
     * Ends this Clawhod's request when no link of its chain still carries the item. A chain that delivered nothing
     * is backed off until a link or this Clawhod changes, so it does not form and break again at once.
     */
    private fun settleRelay(job: BuildJob?) {
        val want = relayWant ?: return
        val now = neededItem(hands[relayHand].pick)
        if (now != null && now != want) {
            say(job, ClawhodWhy.RELAY, BuildLog.itemId(now)) { "needs ${BuildLog.itemName(now)} now; the chain for ${BuildLog.itemName(want)} ends" }
            return endWant()
        }
        if (relayCourier && level.gameTime - relayAskedAt > COURIER_WAIT_TICKS) {
            if (relayGot == 0) {
                relayBackoff = chainSig(relayChain, want)
                courierBackoff = courierSig(job, want)
            }
            say(job, ClawhodWhy.COURIER_TIMEOUT, BuildLog.itemId(want)) {
                "no ${BuildLog.itemName(want)} came from the courier in ${COURIER_WAIT_TICKS / TICKS_PER_SECOND} s; its errand ends and the carrier walks itself"
            }
            return endWant()
        }
        val net = BuildJobs.get(level).relays
        if (relayChain.any { net.contains(it) && it.relayFor(this, want) }) return
        if (relayGot == 0) {
            relayBackoff = chainSig(relayChain, want)
            if (relayCourier) courierBackoff = courierSig(job, want)
            say(job, ClawhodWhy.RELAY_BREAK, BuildLog.itemId(want)) {
                "the chain for ${BuildLog.itemName(want)} ended with nothing delivered; it waits until a link or this Clawhod changes"
            }
        }
        endWant()
    }

    /** Identity, place and work epoch of each link, the item and this Clawhod's gem and held count, hashed. */
    private fun chainSig(nodes: List<ClawhodWorker>, item: Item): Long {
        var sig = BuildLog.itemId(item).toLong() * SIG_PRIME + slotCountAll(item)
        val frame = jobShip()
        sig = sig * SIG_PRIME + cellOf(gem, frame)
        for (w in nodes) {
            sig = sig * SIG_PRIME + System.identityHashCode(w)
            sig = sig * SIG_PRIME + w.busyEpoch
            sig = sig * SIG_PRIME + cellOf(w.gemWorld, frame)
        }
        return if (sig == NO_SIG) NO_SIG + 1 else sig
    }

    /**
     * The item, this gem's cell and the job's progress, hashed. A courier fails on the hand-over spot by this carrier, so a
     * new runner (its [chainSig] differs) failed the same way: m25 run5 sent 4 couriers to one mast top in 7000 ticks.
     */
    private fun courierSig(job: BuildJob?, item: Item): Long {
        var sig = BuildLog.itemId(item).toLong() * SIG_PRIME + cellOf(gem, job?.planShip(level))
        sig = sig * SIG_PRIME + (job?.progressStamp() ?: 0L)
        return if (sig == NO_SIG) NO_SIG + 1 else sig
    }

    /** The half-block cell of world point [v] in [frame]: in the world, a moving ship would end each backoff at once. */
    private fun cellOf(v: Vector3dc, frame: Ship?): Long {
        cellPt.set(v).toDeck(frame?.worldToShip, frame?.transform?.shipToWorldScaling?.x() ?: 1.0)
        return BlockPos.asLong(Mth.floor(cellPt.x * 2), Mth.floor(cellPt.y * 2), Mth.floor(cellPt.z * 2))
    }

    private val cellPt = Vector3d()

    private fun slotCountAll(item: Item): Int {
        var n = 0
        for (h in hands) n += slotCount(h.slots, item)
        return n
    }

    /**
     * Asks idle Clawhods between [hand]'s supply and this one to pass the item on, instead of a carrier walk.
     * True while a chain carries it.
     */
    @Suppress("ReturnCount") // One return per reason a chain is not asked for reads clearer than nested branches.
    private fun requestRelay(level: ServerLevel, job: BuildJob, hand: Hand): Boolean {
        val need = neededItem(hand.pick) ?: return false
        val block = Block.byItem(need)
        if (block == Blocks.AIR) return false
        settleRelay(job)
        if (relayWant == need) return true
        if (relayWant != null) {
            // m10 run1: the other hand's need ended a courier errand 1 s after it left; that hand waits its turn.
            if (relayCourier) return false
            endWant()
        }
        // A link serves its chain first; it asks for its own when that ends.
        if (relay != null) return false
        val supply = hand.pick.farSupply?.takeIf { hand.pick.farItem == need } ?: nearestSupply(level, job, need) ?: return false
        val count = hands.maxOf { it.capacity(block) }
        if (count <= 0) return false
        val path = chainPath(level) { it.reachesPos(supply.asLong()) } ?: return false
        val chain = path.nodes
        if (relayBackoff != NO_SIG && chainSig(chain, need) == relayBackoff) {
            say(job, ClawhodWhy.RELAY_BACKOFF, BuildLog.itemId(need)) {
                "the same chain for ${BuildLog.itemName(need)} broke before; it is not formed again until a link or this Clawhod changes"
            }
            return false
        }
        relayBackoff = NO_SIG
        relayWant = need
        relayChain = chain
        relayGot = 0
        relayHand = hand.index
        for (k in chain.indices) {
            val next = chain.getOrNull(k + 1) ?: this
            val prev = chain.getOrNull(k - 1)
            chain[k].assignRelay(RelayTask(need, count, if (k == 0) supply else null, next, null, this, job.id, job.supplies, prev = prev))
        }
        say(job, ClawhodWhy.RELAY, BuildLog.itemId(need)) {
            "a chain of ${chain.size} idle Clawhod(s) brings $count ${BuildLog.itemName(need)} from ${supply.toShortString()}; the carrier stays"
        }
        return true
    }

    /** The idle Clawhod of the job on another body than [walker] nearest world point [supply], with no post: a courier; or null. */
    private fun courierFor(level: ServerLevel, walker: ConstriliarEntity, supply: Vector3dc): ClawhodWorker? {
        var courier: ClawhodWorker? = null
        var bestSq = Double.MAX_VALUE
        for (w in jobPeers) {
            if (w.postFor != null || !w.relayIdle()) continue
            val body = w.carrier(level) ?: continue
            if (body === walker) continue
            val d = w.gemWorld.distanceSquared(supply)
            if (d < bestSq) {
                bestSq = d
                courier = w
            }
        }
        return courier
    }

    /**
     * Runner: [runner] walks to [supply] and brings [need] here, so this carrier keeps its spot. True while it carries
     * it; [settleRelay] ends the wait after [COURIER_WAIT_TICKS] with nothing come.
     */
    @Suppress("ReturnCount") // One return per reason no courier goes reads clearer than nested branches.
    private fun requestCourier(level: ServerLevel, job: BuildJob, runner: ClawhodWorker, need: Item, supply: BlockPos): Boolean {
        val block = Block.byItem(need)
        if (block == Blocks.AIR) return false
        val count = hands.maxOf { it.capacity(block) }
        if (count <= 0) return false
        val chain = listOf(runner)
        if (relayBackoff != NO_SIG && chainSig(chain, need) == relayBackoff) return false
        relayBackoff = NO_SIG
        relayWant = need
        relayChain = chain
        relayGot = 0
        relayHand = hands.indexOfFirst { neededItem(it.pick) == need }.coerceAtLeast(0)
        relayCourier = true
        relayAskedAt = level.gameTime
        runner.assignRelay(RelayTask(need, count, supply, this, null, this, job.id, job.supplies, walks = true))
        say(job, ClawhodWhy.COURIER, BuildLog.itemId(need)) {
            "Clawhod ${BuildLog.short(runner.id)} walks to ${supply.toShortString()} and brings $count ${BuildLog.itemName(need)}; the carrier stays"
        }
        return true
    }

    /**
     * Strategy pick for an item at an out-of-reach [supply], cell [far]: the own trip (D), a courier (B) or a brigade
     * (C), by straight-line walk blocks; a tie keeps the own trip. In-reach chains (A) went first. True while help comes.
     */
    @Suppress("ReturnCount") // One return per outcome reads clearer than nested branches.
    private fun helpFromPeers(level: ServerLevel, job: BuildJob, walker: ConstriliarEntity, need: Item, supply: BlockPos, far: Long): Boolean {
        if (brigadeItem == need || relayCourier && relayWant == need) return true
        if (brigadeItem != null || relayWant != null || relay != null) return false
        // The peers' gems are world points, so a supply or a cell on a ship is measured there too.
        val supplyAt = Vector3d()
        val farAt = Vector3d()
        if (!worldCentre(supply, supplyAt) || far != NO_POS && !worldCentre(BlockPos.of(far), farAt)) return false
        val gemToSupply = gem.distance(supplyAt)
        val toCell = if (far == NO_POS) 0.0 else gem.distance(farAt)
        val own = gemToSupply + if (far == NO_POS) 0.0 else supplyAt.distance(farAt)
        val runner = if (courierBackoff != NO_SIG && courierSig(job, need) == courierBackoff) null else courierFor(level, walker, supplyAt)
        val viaCourier = if (runner == null) Double.MAX_VALUE else runner.gemWorld.distance(supplyAt) + gemToSupply + toCell
        val postWalk = brigadeFor(level, job, walker, supplyAt)
        val viaBrigade = if (postWalk.isNaN()) Double.MAX_VALUE else postWalk + BRIGADE_HOP_BLOCKS * (brigadePick.size + 1) + toCell
        if (runner == null && postWalk.isNaN()) return false
        val pick = when {
            viaBrigade < own && viaBrigade <= viaCourier -> "C brigade"
            viaCourier < own -> "B courier"
            else -> "D own trip"
        }
        say(job, ClawhodWhy.STRATEGY, pick[0].code) {
            "${BuildLog.itemName(need)} at ${supply.toShortString()}: own trip ${blocks(own)}, courier ${blocks(viaCourier)}, " +
                "brigade ${blocks(viaBrigade)} blocks; picks $pick"
        }
        return when (pick[0]) {
            'C' -> requestBrigade(level, job, need, supply)
            'B' -> requestCourier(level, job, runner ?: return false, need, supply)
            else -> false
        }
    }

    private fun blocks(d: Double): String = if (d == Double.MAX_VALUE) "-" else "%.0f".format(d)

    private fun waitsForHelp(): Boolean = (relayCourier && relayWant != null) || brigadeItem != null

    /** The links [brigadeFor] picked last and their post cells. */
    private val brigadePick = ArrayList<ClawhodWorker>()
    private val brigadeAims = LongArray(BRIGADE_MAX_LINKS)

    /**
     * Bucket brigade plan: idle Clawhods of the job on other bodies (one per body) for posts on the line from this gem to
     * world point [supply], under a reach apart, into [brigadePick] and [brigadeAims]. Returns the longest walk to a post, or NaN.
     */
    @Suppress("ReturnCount") // One return per reason no brigade forms reads clearer than nested branches.
    private fun brigadeFor(level: ServerLevel, job: BuildJob, walker: ConstriliarEntity, supply: Vector3dc): Double {
        brigadePick.clear()
        val dx = supply.x() - gem.x
        val dy = supply.y() - gem.y
        val dz = supply.z() - gem.z
        val links = Mth.ceil(Math.sqrt(dx * dx + dy * dy + dz * dz) / (reachNow * BRIGADE_SPAN)) - 1
        if (links !in 1..BRIGADE_MAX_LINKS) return Double.NaN
        val free = ArrayList<ClawhodWorker>()
        val bodies = ArrayList<ConstriliarEntity>()
        for (w in jobPeers) {
            if (w.postFor != null || !w.relayIdle()) continue
            val body = w.carrier(level) ?: continue
            if (body === walker || bodies.any { it === body }) continue
            free.add(w)
            bodies.add(body)
        }
        if (free.size < links) return Double.NaN
        var longest = 0.0
        for (i in 0 until links) {
            val t = (i + 1).toDouble() / (links + 1)
            val px = gem.x + dx * t
            val py = gem.y + dy * t
            val pz = gem.z + dz * t
            val w = free.minBy { it.gemWorld.distanceSquared(px, py, pz) }
            free.remove(w)
            brigadePick.add(w)
            // A post waits for its link's walk, so it is a cell of the plan's frame and rides with the ship.
            brigadeAims[i] = job.toPlanFrame(level, px, py, pz)
            longest = maxOf(longest, w.gemWorld.distance(px, py, pz))
        }
        return longest
    }

    /** Posts the links of the last [brigadeFor]; [requestRelay] finds them as a chain once they stand. True while posted. */
    private fun requestBrigade(level: ServerLevel, job: BuildJob, need: Item, supply: BlockPos): Boolean {
        if (brigadePick.isEmpty()) return false
        val posted = ArrayList(brigadePick)
        if (relayBackoff != NO_SIG && chainSig(posted, need) == relayBackoff) return false
        // m17: a spot that only reached its own post left the gem past reach of the next link; each link aims at its
        // supply-side neighbour and also tries to reach the requester-side one.
        val gemCell = job.toPlanFrame(level, gem.x, gem.y, gem.z)
        for (i in posted.indices) {
            val supplySide = if (i + 1 < posted.size) brigadeAims[i + 1] else supply.asLong()
            val requesterSide = if (i > 0) brigadeAims[i - 1] else gemCell
            posted[i].takePost(this, supplySide, requesterSide)
        }
        brigadeItem = need
        brigadeLinks = posted
        brigadeAskedAt = level.gameTime
        brigadeStoodAt = Long.MIN_VALUE
        say(job, ClawhodWhy.BRIGADE, BuildLog.itemId(need)) {
            "${posted.size} idle Clawhod(s) line up between here and ${supply.toShortString()} to pass ${BuildLog.itemName(need)} " +
                "hand to hand; the carrier stays"
        }
        return true
    }

    private fun takePost(requester: ClawhodWorker, aim: Long, second: Long) {
        postFor = requester
        postAim = aim
        postSecond = second
        postSent = false
        busyEpoch++
    }

    private fun leavePost() {
        postFor = null
        postAim = NO_POS
        postSecond = NO_POS
        postSent = false
    }

    /** Its one walk went out and ended (or found no floor), and its carrier stands. */
    private fun postStands(level: ServerLevel): Boolean =
        postSent && moveSpot == NO_POS && relay == null && carrier(level)?.let { !carrierWalks(it) } != false

    /** The courier took a load: its errand is alive, so the wait clock starts again. */
    private fun courierProgress(item: Item) {
        if (relayCourier && relayWant == item) relayAskedAt = level.gameTime
    }

    private fun brigadeWants(link: ClawhodWorker): Boolean = brigadeItem != null && brigadeLinks.any { it === link }

    /** The posts end; each link leaves on its own next tick. */
    private fun closeBrigade() {
        brigadeItem = null
        brigadeLinks = emptyList()
    }

    /** Ends a brigade whose need changed, or that formed no chain in [BRIGADE_WAIT_TICKS]; the carrier then walks itself. */
    private fun checkBrigade(job: BuildJob?) {
        val item = brigadeItem ?: return
        val now = hands.firstNotNullOfOrNull { neededItem(it.pick) }
        if (now != null && now != item) {
            say(job, ClawhodWhy.BRIGADE, BuildLog.itemId(now)) { "needs ${BuildLog.itemName(now)} now; the brigade for ${BuildLog.itemName(item)} ends" }
            return closeBrigade()
        }
        // m17: the posts stood for the whole 60 s with no chain. Once all stand, one more look is all a chain needs.
        if (brigadeLinks.all { it.postStands(level) }) {
            if (brigadeStoodAt == Long.MIN_VALUE) brigadeStoodAt = level.gameTime
        } else {
            brigadeStoodAt = Long.MIN_VALUE
        }
        val stoodLong = brigadeStoodAt != Long.MIN_VALUE && level.gameTime - brigadeStoodAt >= BRIGADE_STAND_GRACE
        if (!stoodLong && level.gameTime - brigadeAskedAt <= BRIGADE_WAIT_TICKS) return
        relayBackoff = chainSig(brigadeLinks, item)
        say(job, ClawhodWhy.BRIGADE_TIMEOUT, BuildLog.itemId(item)) {
            val why = if (stoodLong) "its links stand but no chain reaches" else "it formed no chain in ${BRIGADE_WAIT_TICKS / TICKS_PER_SECOND} s"
            "the brigade for ${BuildLog.itemName(item)} ends: $why; the carrier walks itself"
        }
        closeBrigade()
    }

    /** A posted link walks once to its post, then stands as a relay link until the requester no longer wants it. */
    private fun tickPost(level: ServerLevel, job: BuildJob) {
        val owner = postFor ?: return
        if (relay != null) return
        if (!BuildJobs.get(level).relays.contains(owner) || !owner.brigadeWants(this)) return leavePost()
        if (postSent || moveSpot != NO_POS) return
        val walker = readyCarrier(level, job, "brigade post") ?: return
        postSent = true
        val spot = findSpot(level, job, postAim, NO_POS, postSecond)
        if (spot == NO_POS) return
        sendCarrier(walker, spot)
        say(job, ClawhodWhy.BRIGADE_POST, BlockPos.getX(spot) xor BlockPos.getZ(spot)) {
            "walks to ${BlockPos.of(spot).toShortString()} to stand in the brigade for Clawhod ${BuildLog.short(owner.id)}"
        }
    }

    /** The requester's gem cell: where a courier's carrier must stand in reach of. */
    private fun courierAim(task: RelayTask): Long {
        val g = task.next?.gemWorld ?: return NO_POS
        return BlockPos.asLong(Mth.floor(g.x()), Mth.floor(g.y()), Mth.floor(g.z()))
    }

    /**
     * A courier's errand: true when [packed] is in reach. Else its carrier walks to a spot that reaches [aim]; one walk
     * at a time, and [checkMove] ends a walk that fails.
     */
    private fun courierInReach(level: ServerLevel, task: RelayTask, packed: Long, aim: Long): Boolean {
        val inReach = reaches(packed)
        if (inReach || moveSpot != NO_POS) return inReach
        val job = task.jobId?.let { BuildJobs.get(level).job(it) }
        if (job == null || aim == NO_POS) {
            breakLink("its errand has no job or no place to go")
            return false
        }
        val walker = readyCarrier(level, job, "courier errand") ?: return false
        val spot = findSpot(level, job, aim, NO_POS)
        if (spot == NO_POS) {
            breakLink("no floor reaches ${BlockPos.of(aim).toShortString()}")
            return false
        }
        sendCarrier(walker, spot)
        say(job, ClawhodWhy.COURIER_WALK, BlockPos.getX(spot) xor BlockPos.getZ(spot)) {
            "courier carrier walks to ${BlockPos.of(spot).toShortString()} to reach ${BlockPos.of(aim).toShortString()} " +
                "for ${BuildLog.itemName(task.item)}"
        }
        return false
    }

    /**
     * The user's rule: a miner with no chest in reach that takes its items sends them back up a chain of idle
     * Clawhods to any chest the last link reaches, like with like first. True when a chain takes them.
     */
    private fun requestReverse(level: ServerLevel, h: Hand): Boolean {
        val chain = chainUp(level, h, minerActor(level), emptyList(), null, returning = false) ?: return false
        mineSay(MineWhy.RELAY_OUT, BuildLog.itemId(chain.item)) {
            "no chest in reach takes the items: a chain of ${chain.links} idle Clawhod(s) carries ${chain.count} " +
                "${BuildLog.itemName(chain.item)} to ${chain.chest.toShortString()}"
        }
        return true
    }

    private class ChainUp(val item: Item, val count: Int, val links: Int, val chest: BlockPos)

    /**
     * Sends [h]'s first plain item up a chain of idle Clawhods to a chest the last link reaches (like with like
     * first; [extra] chests count too), with [actor]'s permission checks. Null when no chain reaches one.
     */
    @Suppress("LongParameterList") // Mining and returns differ only in these.
    private fun chainUp(
        level: ServerLevel, h: Hand, actor: ServerPlayer, extra: List<BlockPos>, jobId: UUID?, returning: Boolean,
    ): ChainUp? {
        // Chains move plain items only; a carried tool waits for a chest in reach.
        val first = h.slots.firstOrNull { !it.isEmpty && !isClawhodTool(it) } ?: return null
        val found = ArrayList<BlockPos>()
        val gather = { w: ClawhodWorker ->
            w.collectChests(level, found)
            for (pos in extra) if (pos !in found && w.reachesPos(pos.asLong())) found.add(pos)
        }
        val path = chainPath(level) { w ->
            gather(w)
            likeForLike(level, actor, found, first) != null
        } ?: return null
        // The path runs chest side first; the items go the other way.
        val chain = path.nodes.asReversed()
        val last = chain.last()
        gather(last)
        val chest = likeForLike(level, actor, found, first) ?: return null
        val count = slotCount(h.slots, first.item)
        val chests = ArrayList(found)
        for (k in chain.indices) {
            val next = chain.getOrNull(k + 1)
            val prev = chain.getOrNull(k - 1) ?: this
            chain[k].assignRelay(
                RelayTask(first.item, count, null, next, if (next == null) chest else null, null, jobId, chests, prev = prev),
            )
        }
        relay = RelayTask(first.item, count, null, chain[0], null, null, jobId, chests, own = true, returning = returning)
        return ChainUp(first.item, count, chain.size, chest)
    }

    private class ChainPath(val nodes: List<ClawhodWorker>)

    /** Idle Clawhods from one that [reachesEnd] to one that reaches this Clawhod; the far end first. */
    private fun chainPath(level: ServerLevel, reachesEnd: (ClawhodWorker) -> Boolean): ChainPath? {
        val net = BuildJobs.get(level).relays
        val nodes = ArrayList<ClawhodWorker>()
        for (w in net.all) {
            if (nodes.size >= MAX_RELAY_NODES) break
            if (w !== this && w.gemWorld.distanceSquared(gem) <= CHAIN_RANGE * CHAIN_RANGE && (w.relayIdle() || w.relayHelper())) nodes.add(w)
        }
        if (nodes.isEmpty()) return null
        val n = nodes.size
        val path = relayPath(
            DoubleArray(n) { nodes[it].gemWorld.x() }, DoubleArray(n) { nodes[it].gemWorld.y() }, DoubleArray(n) { nodes[it].gemWorld.z() }, n,
            reachesRequester = { nodes[it].reachesPos(be.blockPos.asLong()) },
            reachesSupply = { reachesEnd(nodes[it]) },
            reach = reachNow, queue = IntArray(n), from = IntArray(n),
        ) ?: return null
        return ChainPath(path.map { nodes[it] })
    }

    /** The player whose permission checks a link runs: the asking job's owner, or the miner profile. */
    private fun relayActor(level: ServerLevel, task: RelayTask): ServerPlayer =
        task.jobId?.let { BuildJobs.get(level).job(it)?.actor(level) } ?: minerActor(level)

    /** Why this link must end now, or null while it holds. */
    @Suppress("ReturnCount") // One return per rule that ends a link reads clearer than one long condition.
    private fun linkEnds(level: ServerLevel, task: RelayTask): String? {
        val net = BuildJobs.get(level).relays
        val requester = task.requester
        if (requester != null && !net.contains(requester)) return "the Clawhod it brings the items to unloaded"
        if (requester != null && !requester.wantsRelay(task.item)) return "the Clawhod it brings the items to wants no more (full hands or a new need)"
        val next = task.next
        if (next != null && !net.contains(next)) return "the next link unloaded"
        if (!task.walks && carrier(level)?.let(::carrierWalks) == true) return "its carrier walks"
        if (upstreamGone(level, task) && task.requester == null) return "the link before it ended without passing the items on"
        return null
    }

    /** A later link holds none of the item and the link before it no longer passes any on. */
    private fun upstreamGone(level: ServerLevel, task: RelayTask): Boolean {
        val prev = task.prev ?: return false
        if (task.supply != null || slotCountAll(task.item) > 0) return false
        val net = BuildJobs.get(level).relays
        return !(net.contains(prev) && prev.linksTo(this, task.item))
    }

    /** Moves this Clawhod's link of a chain, or a return of a broken chain's items. */
    private fun tickRelay(level: ServerLevel) {
        val h = hands.firstOrNull { it.relaying }
        if (h != null && level.gameTime < h.arriveAt) return
        if (h != null && h.stage == Stage.UNLOAD) {
            if (lidReady(h)) relayReturned(level, h)
            return
        }
        val task = relay
        if (task == null) {
            relayReturn?.let { startReturn(level, it) }
            return
        }
        // Links are checked as they go: a moved chest, a moved Clawhod or a filled need ends the link.
        linkEnds(level, task)?.let { return breakLink(it) }
        // A chain to a Clawhod ends from the supply side: once the link before it is done, this one is too.
        if (h == null && upstreamGone(level, task)) {
            relay = null
            return
        }
        if (h == null) return startRelay(level, task)
        when (h.stage) {
            Stage.FETCH -> if (lidReady(h)) relayFetch(level, h, task)
            Stage.HANDOFF -> if (task.next != null || lidReady(h, task.toChest)) relayGive(level, h, task)
            else -> {
                h.relaying = false
                flyHome(h)
            }
        }
    }

    /** The first link fetches at the supply; a later one waits until a hand holds the item. */
    private fun startRelay(level: ServerLevel, task: RelayTask) {
        val holder = hands.firstOrNull { it.stage == Stage.HOME && it.tool().isEmpty && slotCount(it.slots, task.item) > 0 }
        if (holder != null) {
            val to = task.next?.blockPos ?: task.toChest ?: return breakLink("it has no next link and no chest")
            if (task.walks && !courierInReach(level, task, to.asLong(), courierAim(task))) return
            holder.relaying = true
            holder.stage = Stage.HANDOFF
            return fly(holder, to)
        }
        val supply = task.supply ?: return
        if (task.walks) {
            if (!courierInReach(level, task, supply.asLong(), supply.asLong())) return
            // A load is on its way home: deliver it first. m10 run1: a second fetch at the emptied chest broke the errand.
            if (slotCountAll(task.item) > 0) return
        } else if (!reaches(supply.asLong())) {
            return breakLink("the supply ${supply.toShortString()} is out of its reach")
        }
        val free = hands.firstOrNull { it.stage == Stage.HOME && it.tool().isEmpty && relayRoom(it.slots, task.item) > 0 } ?: return
        free.relaying = true
        free.supply = supply
        free.stage = Stage.FETCH
        fly(free, supply)
    }

    private fun relayFetch(level: ServerLevel, h: Hand, task: RelayTask) {
        val at = h.supply
        h.supply = null
        val container = at?.let { HopperBlockEntity.getContainerAt(level, it) }
        if (at == null || container == null) return breakLink("the supply is gone")
        // The take runs the block permission check for the job that asked.
        if (!mayEdit(level, relayActor(level, task), at)) return breakLink("a block permission check refused the supply ${at.toShortString()}")
        val want = minOf(task.count, relayRoom(h.slots, task.item), container.countOf(task.item))
        val taken = if (want > 0) pickupInsert(h.slots, ItemStack(task.item, want), want) else 0
        if (taken <= 0 || !container.takeItems(task.item, taken)) {
            if (taken > 0) slotTake(h.slots, task.item, taken)
            be.handsChanged()
            if (task.walks && slotCountAll(task.item) > 0) {
                h.relaying = false
                return flyHome(h)
            }
            val loads = if (task.requester?.wantsRelay(task.item) == true) " after earlier loads" else ""
            return breakLink("the supply ${at.toShortString()} has no ${BuildLog.itemName(task.item)} it can take$loads")
        }
        be.handsChanged()
        if (task.walks) {
            task.requester?.courierProgress(task.item)
            // The load goes home first: startRelay walks the carrier into the requester's reach, then hands it over.
            h.relaying = false
            return flyHome(h)
        }
        val to = task.next?.blockPos ?: task.toChest ?: return breakLink("it has no next link and no chest")
        h.stage = Stage.HANDOFF
        fly(h, to)
    }

    private fun relayGive(level: ServerLevel, h: Hand, task: RelayTask) {
        val held = slotCount(h.slots, task.item)
        if (held == 0) return endLink(h)
        val next = task.next
        val to = next?.blockPos ?: task.toChest ?: return breakLink("it has no next link and no chest")
        if (!reaches(to.asLong())) {
            if (!task.walks) return breakLink("${to.toShortString()} is out of its reach")
            // The requester's carrier moved off: the load goes home, and the courier walks after it.
            h.relaying = false
            return flyHome(h)
        }
        val n = if (next != null) next.receiveRelay(ItemStack(task.item, held)) else putInChest(level, task, to, held)
        if (n == 0) {
            // The next link has no free hand yet: wait. A full chest breaks the chain, so the items go back.
            return if (next != null) waitHere(h) else breakLink("the chest ${to.toShortString()} is full")
        }
        slotTake(h.slots, task.item, n)
        be.handsChanged()
        say(h, task.jobId?.let { BuildJobs.get(level).job(it) }, ClawhodWhy.RELAY_GIVE, BuildLog.itemId(task.item)) {
            "passes $n ${BuildLog.itemName(task.item)} on to ${to.toShortString()}"
        }
        if (n < held) return waitHere(h)
        val requester = task.requester ?: return endLink(h)
        val supply = task.supply
        if (supply == null) {
            // A later link stays in the chain for the next load.
            h.relaying = false
            return flyHome(h)
        }
        if (!requester.needsMore(task.item)) return endLink(h)
        if (task.walks) {
            h.relaying = false
            return flyHome(h)
        }
        h.supply = supply
        h.stage = Stage.FETCH
        fly(h, supply)
    }

    private fun putInChest(level: ServerLevel, task: RelayTask, at: BlockPos, count: Int): Int {
        if (!reaches(at.asLong()) || !mayEdit(level, relayActor(level, task), at)) return 0
        val container = HopperBlockEntity.getContainerAt(level, at) ?: return 0
        // A chest slot clamps an oversize stack to 64 and still reports it all taken: m10 r1 and m18 r4 lost 33 of 97
        // pillars here, and the build stalled short of them. One stack size at a time.
        val max = task.item.maxStackSize
        var put = 0
        while (put < count) {
            val chunk = minOf(max, count - put)
            val rest = HopperBlockEntity.addItem(null, container, ItemStack(task.item, chunk), null).count
            put += chunk - rest
            if (rest > 0) break
        }
        return put
    }

    private fun endLink(h: Hand) {
        relay = null
        h.relaying = false
        flyHome(h)
    }

    /**
     * Ends this link and logs [why]. Items it holds for another Clawhod, or a return of them, go back to a chest
     * (the user's rule); a miner's own load stays for its next unload.
     */
    private fun breakLink(why: String) {
        val task = relay ?: return
        relay = null
        for (h in hands) {
            if (!h.relaying) continue
            h.relaying = false
            h.supply = null
            flyHome(h)
        }
        val held = slotCountAll(task.item)
        say(task.jobId?.let { BuildJobs.get(level).job(it) }, ClawhodWhy.RELAY_BREAK, BuildLog.itemId(task.item)) {
            "its link of the chain for ${BuildLog.itemName(task.item)} ends: $why" + if (held > 0) "; returns the $held it holds" else ""
        }
        if ((!task.own || task.returning) && held > 0) relayReturn = task
    }

    /** A broken chain's items go to a chest in reach, like with like; with none, up a chain of idle Clawhods. */
    private fun startReturn(level: ServerLevel, task: RelayTask) {
        val h = hands.firstOrNull { it.stage == Stage.HOME && !it.relaying && slotCount(it.slots, task.item) > 0 }
        if (h == null) {
            if (hands.none { slotCount(it.slots, task.item) > 0 }) relayReturn = null
            return
        }
        // Rule 2: the chest and chain search runs at the idle-retry cadence, not every tick.
        if (level.gameTime < returnTryAt) return
        returnTryAt = level.gameTime + IDLE_RETRY_TICKS
        val stack = ItemStack(task.item, slotCount(h.slots, task.item))
        val candidates = ArrayList<BlockPos>()
        collectChests(level, candidates)
        for (pos in task.chests) if (pos !in candidates && reaches(pos.asLong())) candidates.add(pos)
        val actor = relayActor(level, task)
        val chest = likeForLike(level, actor, candidates, stack)
        if (chest != null) {
            h.relaying = true
            h.supply = chest
            h.stage = Stage.UNLOAD
            fly(h, chest)
            return
        }
        returnUpChain(level, h, task, actor, stack)
    }

    private fun returnUpChain(level: ServerLevel, h: Hand, task: RelayTask, actor: ServerPlayer, stack: ItemStack) {
        val job = task.jobId?.let { BuildJobs.get(level).job(it) }
        val sig = chainSig(emptyList(), task.item) * SIG_PRIME + BuildJobs.get(level).relays.all.size
        if (sig == returnBackoff) return
        val chain = chainUp(level, h, actor, task.chests, task.jobId, returning = true)
        if (chain == null) {
            returnBackoff = sig
            say(h, job, ClawhodWhy.RELAY_RETURN, BuildLog.itemId(task.item)) {
                "the chain broke; keeps ${stack.count} ${BuildLog.itemName(task.item)}: no chest in reach and no chain of idle Clawhods to one"
            }
            return
        }
        returnBackoff = NO_SIG
        relayReturn = null
        say(h, job, ClawhodWhy.RELAY_RETURN, BuildLog.itemId(task.item)) {
            "the chain broke; a chain of ${chain.links} idle Clawhod(s) takes ${chain.count} ${BuildLog.itemName(task.item)} " +
                "back to ${chain.chest.toShortString()}"
        }
    }

    private fun relayReturned(level: ServerLevel, h: Hand) {
        val task = relayReturn
        val at = h.supply
        h.supply = null
        h.relaying = false
        flyHome(h)
        if (task == null || at == null) return
        val held = slotCount(h.slots, task.item)
        val n = if (held > 0) putInChest(level, task, at, held) else 0
        if (n > 0) {
            slotTake(h.slots, task.item, n)
            be.handsChanged()
            say(h, null, ClawhodWhy.RELAY_RETURN, BuildLog.itemId(task.item)) {
                "the chain broke; returned $n ${BuildLog.itemName(task.item)} to ${at.toShortString()}"
            }
        }
        if (hands.none { slotCount(it.slots, task.item) > 0 }) relayReturn = null
    }

    internal val blockPos: BlockPos get() = be.blockPos

    internal fun holdsTool(): Boolean = hands.any { !it.tool().isEmpty }

    internal fun toolHandWillCut(packed: Long, state: BlockState): Boolean = hands.any { it.willCut(state) } && reaches(packed)

    internal fun holdsWorkingTool(hand: Int): Boolean = !hands[hand].tool().isEmpty

    internal fun matchToolCuts(packed: Long, state: BlockState): Boolean =
        hands.any { toolRank(it.tool(), state) == TOOL_MATCH } && reaches(packed)

    internal fun reachesPos(packed: Long): Boolean = reaches(packed)

    /** Adds every item in both hands to [out]: the GameTest item ledger. */
    internal fun heldItems(out: MutableMap<Item, Int>) {
        for (h in hands) for (stack in h.slots) if (!stack.isEmpty) out.merge(stack.item, stack.count, Int::plus)
    }

    // ---- stock-up: fill the hands at an out-of-the-way supply before the carrier goes to the cells

    /**
     * An empty hand fills at a supply in reach before the carrier walks to [spot] (support [face]), which reaches no
     * supply: there it idled while the other hand worked alone. [cost] is what cell [far] there takes. Once per move,
     * so a fill that takes nothing cannot hold the carrier. True when a stock-up started.
     */
    @Suppress("ReturnCount", "LongParameterList") // One return per fill outcome; the spot comes with its face.
    private fun fillEmptyHands(level: ServerLevel, job: BuildJob, cost: PlanCost.Items?, far: Long, spot: Long, face: Int): Boolean {
        if (filledForMove || stockItem != null) return false
        val empty = hands.firstOrNull { !it.hasCargo() && it.tool().isEmpty } ?: return false
        if (cost == null || cost.extra != null) return false
        for (pos in job.supplies) if (spotReaches(spot, pos.asLong(), face)) return false
        job.pendingItems(pendingItems)
        var held = 0
        for (h in hands) held += handCount(h.slots, cost.item)
        for (pos in job.supplies) {
            if (!level.isLoaded(pos) || onCarrierShip(pos) || !reaches(pos.asLong())) continue
            val container = HopperBlockEntity.getContainerAt(level, pos) ?: continue
            val item = secondStockItem(pendingItems, cost.item, held) { Block.byItem(it) != Blocks.AIR && container.countOf(it) > 0 }
                ?: continue
            if (empty.refuses(item) || empty.capacity(Block.byItem(item)) <= 0) continue
            filledForMove = true
            // No trip went out: the fill must not count toward giving the far cell up.
            if (farTrips.containsKey(far)) farTrips.addTo(far, -1)
            beginStock()
            stockItem = item
            stockAt = pos
            stockSecond = secondStock(level, job, item, pos, far)
            for (h in hands) h.resetIdle()
            say(job, ClawhodWhy.STOCK_UP, BuildLog.itemId(item)) {
                "spot ${BlockPos.of(spot).toShortString()} reaches no supply; the empty hand fills up with ${BuildLog.itemName(item)} " +
                    "at ${pos.toShortString()} first"
            }
            return true
        }
        return false
    }

    /**
     * Empty [h] has no work in reach at a stop with a supply in reach, and the other hand holds blocks: it fills with
     * the [secondStock] pick, so it does not go to the next cells empty (r21-r23: ~200 idle hand-s per run). Once per stop.
     */
    @Suppress("ReturnCount") // One return per fill outcome reads clearer than nested branches.
    private fun fillAtStop(level: ServerLevel, job: BuildJob, h: Hand): Boolean {
        if (stopFillMoves == movesSent || stockItem != null || moveSpot != NO_POS) return false
        if (h.hasCargo() || !h.tool().isEmpty) return false
        val other = hands.firstOrNull { it !== h && it.hasCargo() && it.stage != Stage.UNLOAD } ?: return false
        val first = other.heldBlock()?.asItem() ?: return false
        val at = job.supplies.firstOrNull { level.isLoaded(it) && !onCarrierShip(it) && reaches(it.asLong()) } ?: return false
        stopFillMoves = movesSent
        val near = if (other.pick.farCell != NO_POS) other.pick.farCell else h.pick.farCell
        val item = secondStock(level, job, first, at, near) ?: return false
        if (!mayStock(h, item)) return false
        beginStock()
        stockItem = item
        stockAt = at
        stockFirstCap = pendingItems.getInt(item).coerceAtLeast(1)
        say(job, ClawhodWhy.STOCK_UP, BuildLog.itemId(item)) {
            "hand ${h.index} has no work at the supply stop; it fills up with ${BuildLog.itemName(item)} for the next cells"
        }
        if (stockUp(job, h)) return true
        endStock()
        return false
    }

    /** Starts [h]'s stock trip when a stock-up runs and its supply is in reach. True when the hand flew. */
    @Suppress("ReturnCount") // One return per stock-up outcome reads clearer than nested branches.
    private fun stockUp(job: BuildJob, h: Hand): Boolean {
        val first = stockItem ?: return false
        val at = stockAt
        if (at == null || Block.byItem(first) == Blocks.AIR) {
            endStock()
            return false
        }
        if (!reaches(at.asLong())) return false
        // A hand that puts its remnant back is still to stock.
        val done = hands.all {
            val its = stockItemFor(it, first)
            it.stocked || (it.stage != Stage.UNLOAD && !mayStock(it, its) && !clearsForStock(job, it, its))
        }
        if (done) {
            for (o in hands) if (!o.stocked) noteStockEmpty(job, o, stockItemFor(o, first), "the stock-up ends")
            endStock()
            return false
        }
        if (h.stocked) return false
        val item = stockItemFor(h, first)
        if (item == null) {
            noteStockEmpty(job, h, null, "no second item")
            return false
        }
        if (clearsForStock(job, h, item)) {
            say(h, job, ClawhodWhy.REMNANT_BACK, BuildLog.itemId(item)) {
                "puts its ${h.heldCount()} ${h.heldBlock()?.let { BuildLog.itemName(it.asItem()) }} back to take ${BuildLog.itemName(item)}"
            }
            startUnload(level, job, h)
            return true
        }
        if (!mayStock(h, item)) {
            noteStockEmpty(job, h, item, "the hand may not take it")
            return false
        }
        // The stock-up's supply may hold only a few of the second item while another supply in reach holds a stack.
        val from = fullestSupply(job, item, h) ?: at
        val free = freeAt(job, from, item, h)
        // The second item comes in the count its open cells need (counted at the stock-up), not a full hand to unload.
        val room = h.capacity(Block.byItem(item))
        val count = minOf(if (item === first) minOf(room, stockFirstCap) else minOf(room, pendingItems.getInt(item)), free)
        h.stocked = true
        h.stockedItem = item
        if (count <= 0) {
            noteStockEmpty(job, h, item, "count 0: room=$room free=$free pending=${pendingItems.getInt(item)} at ${from.toShortString()}")
            return false
        }
        h.dropWork()
        h.supply = from
        h.fetchItem = item
        h.fetchCount = count
        job.claimFetch(h.workerId, from, item, h.fetchCount)
        h.pos.set(gem)
        h.stage = Stage.FETCH
        say(h, job, ClawhodWhy.STOCK_UP, BuildLog.itemId(item)) {
            "fills up with ${BuildLog.itemName(item)} at ${from.toShortString()} before the carrier goes to the cells"
        }
        fly(h, from)
        return true
    }

    /** The extra that the other hand carries in a kit stock-up for [cost] when [need] is its base; else null. */
    private fun kitSecond(cost: PlanCost.Items?, need: Item?): Item? {
        if (cost == null) return null
        val extra = cost.extra ?: return null
        if (need !== cost.item || hands.any { handCount(it.slots, extra) >= cost.extraCount }) return null
        return extra
    }

    // r24: a stop fill gave a later-phase item no cell of the hand took; it went back and came again 2-3 times a stop.
    private fun noteUnusedStock(h: Hand) {
        if (h.fetchMove < 0 || holdsForFarCell(h)) return
        h.unusedStock = h.heldBlock()?.asItem()
        h.unusedStockMove = movesSent
    }

    /**
     * [h] holds the extra of an open two-item cell whose base another hand holds: it keeps it, as the base hand
     * takes it at the cell (BuildWorker.takeFromOtherHand). A put-back left that cell with no supply in reach.
     */
    private fun holdsKitExtra(job: BuildJob, h: Hand): Boolean {
        val item = h.heldBlock()?.asItem() ?: return false
        return job.anyOpenKit(item) { cost ->
            val base = clawhodBlockOf(cost.stack())
            base != null && hands.any { it !== h && handCount(it.slots, base) >= cost.count }
        }
    }

    /** Diagnostic only: an empty hand takes nothing at a stock-up; it then idled at the cells for minutes (r21). */
    private fun noteStockEmpty(job: BuildJob, h: Hand, item: Item?, why: String) {
        if (h.hasCargo() || !h.tool().isEmpty) return
        say(h, job, ClawhodWhy.STOCK_EMPTY, BuildLog.itemId(item)) {
            "the empty hand takes nothing at the stock-up of ${stockItem?.let(BuildLog::itemName)}: $why " +
                "(item=${item?.let(BuildLog::itemName)}, second=${stockSecond?.let(BuildLog::itemName)})"
        }
    }

    private fun freeAt(job: BuildJob, pos: BlockPos, item: Item, h: Hand): Int =
        (HopperBlockEntity.getContainerAt(level, pos)?.countOf(item) ?: 0) - job.pendingFetch(pos, item, h.workerId)

    /** The loaded supply in reach with the most of [item] free for [h], or null when none has any. */
    private fun fullestSupply(job: BuildJob, item: Item, h: Hand): BlockPos? {
        var best: BlockPos? = null
        var bestFree = 0
        for (pos in job.supplies) {
            if (!level.isLoaded(pos) || !reaches(pos.asLong())) continue
            val free = freeAt(job, pos, item, h)
            if (free > bestFree) {
                best = pos
                bestFree = free
            }
        }
        return best
    }

    /** [first] for the first hand that takes it; [stockSecond] for a hand after it. */
    private fun stockItemFor(h: Hand, first: Item): Item? =
        if (hands.any { it !== h && it.stockedItem === first }) stockSecond else first

    private fun mayStock(h: Hand, item: Item?): Boolean {
        if (item == null || (item === h.unusedStock && h.unusedStockMove == movesSent)) return false
        val block = Block.byItem(item)
        return block != Blocks.AIR && h.capacity(block) > 0 && !h.refuses(item)
    }

    /**
     * The item a second empty hand fills with at supply [at] or a supply beside it ([stockUp] fetches from the
     * fullest in reach): what the open cells round cell [near] need, else the job. The items lie split over the chests.
     */
    private fun secondStock(level: ServerLevel, job: BuildJob, first: Item, at: BlockPos, near: Long): Item? {
        val container = HopperBlockEntity.getContainerAt(level, at) ?: return first
        job.pendingItems(pendingItems)
        countNearItems(job, near)
        val oneHand = handRoom(EMPTY_HAND, Block.byItem(first))
        val inSupply = { it: Item -> Block.byItem(it) != Blocks.AIR && (container.countOf(it) > 0 || anySupplyHas(level, job, it)) }
        // Late in a run the open solid cells may all take [first]: the second hand then left the supply empty
        // while stairs and slabs were still due. stockUp caps the count by the same map.
        val second = nearSecondStockItem(nearItems, pendingItems, first, oneHand, inSupply) ?: run {
            job.pendingItemsAnyKind(pendingItems)
            secondStockItem(pendingItems, first, oneHand, inSupply)
        }
        // A near pick of a later phase is not in the solid-phase map; stockUp would then take 0 of it.
        if (second != null && pendingItems.getInt(second) <= 0) job.pendingItemsAnyKind(pendingItems)
        if (second == null) {
            say(job, ClawhodWhy.STOCK_EMPTY, BuildLog.itemId(first)) {
                "no second item for the stock-up of ${BuildLog.itemName(first)} at ${at.toShortString()}: near=${nearItems.size} " +
                    "pending=${pendingItems.size} pendingFirst=${pendingItems.getInt(first)} oneHand=$oneHand " +
                    "inSupply=${pendingItems.keys.count { it !== first && inSupply(it) }}"
            }
        }
        return second
    }

    private fun anySupplyHas(level: ServerLevel, job: BuildJob, item: Item): Boolean {
        for (pos in job.supplies) {
            if (!level.isLoaded(pos)) continue
            if ((HopperBlockEntity.getContainerAt(level, pos)?.countOf(item) ?: 0) > 0) return true
        }
        return false
    }

    /** Fills [nearItems] with the items of the open cells in their section's phase within [STOCK_NEAR] of [near]. */
    private fun countNearItems(job: BuildJob, near: Long) {
        nearItems.clear()
        if (near == NO_POS) return
        computeSectionFronts(job)
        val nx = BlockPos.getX(near)
        val ny = BlockPos.getY(near)
        val nz = BlockPos.getZ(near)
        for (si in job.active.indices) {
            val s = job.active[si]
            for (c in s.positions.indices) {
                val pos = s.positions[c]
                if (Math.abs(BlockPos.getX(pos) - nx) > STOCK_NEAR || Math.abs(BlockPos.getY(pos) - ny) > STOCK_NEAR) continue
                if (Math.abs(BlockPos.getZ(pos) - nz) > STOCK_NEAR || s.isDone(c) || s.kinds[c] != sectionFronts[si]) continue
                if (s.hardBlocked(c) || s.status(c) == CellStatus.MISSING) continue
                val cost = s.states[c].planCost() as? PlanCost.Items ?: continue
                nearItems.addTo(cost.item, 1)
            }
        }
    }

    /**
     * [h] holds a remnant for a far cell and the supplies in reach hold enough of it for more than a remnant: the hand
     * puts it back and is free for work in reach; a later fill takes a full hand. Logs REMNANT_BACK.
     */
    private fun remnantBack(level: ServerLevel, job: BuildJob, h: Hand): Boolean {
        val held = h.heldBlock() ?: return false
        val item = held.asItem()
        val count = h.heldCount()
        val stack = item.maxStackSize
        if (!putsRemnantBack(count, stack, h.fetchMove, movesSent)) return false
        var stocked = 0
        for (pos in job.supplies) {
            if (!level.isLoaded(pos) || !reaches(pos.asLong())) continue
            stocked += HopperBlockEntity.getContainerAt(level, pos)?.countOf(item) ?: 0
            if (!isRemnant(count + stocked, stack)) break
        }
        if (isRemnant(count + stocked, stack) || unloadTarget(level, job, h) == null) return false
        say(h, job, ClawhodWhy.REMNANT_BACK, BuildLog.itemId(item)) {
            "puts its $count ${BuildLog.itemName(item)} back; the supply refills it to a full hand later"
        }
        return true
    }

    /** [h] holds a remnant of another block than [item] and a supply in reach takes it back before the stock-up. */
    private fun clearsForStock(job: BuildJob, h: Hand, item: Item?): Boolean {
        if (item == null || h.stocked || !h.tool().isEmpty || h.stage != Stage.HOME || h.tasks.isNotEmpty()) return false
        val held = h.heldBlock() ?: return false
        if (held.asItem() === item || !putsRemnantBack(h.heldCount(), held.asItem().maxStackSize, h.fetchMove, movesSent)) return false
        if (holdsKitExtra(job, h)) return false
        return Block.byItem(item) != Blocks.AIR && unloadTarget(level, job, h) != null
    }

    /**
     * The hand holds a block no cell in reach takes now, while a cell in reach needs another block that a supply in
     * reach has. Not during a stock-up, and never back to a block this hand put away until it placed something or
     * the supplies changed. True when the hand should put its block away; logs SWAP.
     */
    private fun swapFor(level: ServerLevel, job: BuildJob, h: Hand): Boolean {
        if (stockItem != null) return false
        val held = h.heldBlock() ?: return false
        val tally = h.pick.reportTally()
        if (!tally.has(WhyNot.HOLDING_OTHER)) return false
        val cost = tally.stateOf(WhyNot.HOLDING_OTHER)?.planCost() as? PlanCost.Items ?: return false
        val want = cost.item
        if (want == held.asItem()) return false
        val back = want == h.swappedAway && !h.placedSinceSwap && h.swapEpoch == job.supplyEpoch
        if (back) return false
        val supply = nearestSupply(level, job, want) ?: return false
        if (!reaches(supply.asLong())) return false
        say(h, job, ClawhodWhy.SWAP, BuildLog.itemId(want)) {
            "nothing in reach takes ${BuildLog.itemName(held.asItem())}; puts it away and fetches ${BuildLog.itemName(want)} " +
                "for ${tally.firstPosOf(WhyNot.HOLDING_OTHER).toShortString()} at ${supply.toShortString()}"
        }
        h.swappedAway = held.asItem()
        h.swapEpoch = job.supplyEpoch
        h.placedSinceSwap = false
        return true
    }

    /**
     * A hand keeps its block for a far cell over [HOLD_MOVES] carrier moves; after them, with no move under way and
     * the cell still out of reach, it puts the block away. Before this it held it until a supply change woke the
     * job, as the user saw. Logs the hold and its end.
     */
    private fun keepsForFar(job: BuildJob, h: Hand): Boolean {
        val held = h.heldBlock()
        val count = h.heldCount()
        val far = h.pick.farCell
        if (held !== h.holdBlock || count != h.holdCount) {
            h.holdBlock = held
            h.holdCount = count
            h.holdMoves = movesSent
            say(h, job, ClawhodWhy.HOLD_FOR_FAR, BlockPos.getX(far) xor BlockPos.getZ(far)) {
                "keeps $count ${held?.let { BuildLog.itemName(it.asItem()) }} for out-of-reach cell ${BlockPos.of(far).toShortString()}; " +
                    "the carrier takes it there"
            }
            return true
        }
        if (moveSpot != NO_POS || movesSent - h.holdMoves < HOLD_MOVES) return true
        say(h, job, ClawhodWhy.HOLD_ENDS) {
            "the carrier moved $HOLD_MOVES times and cell ${BlockPos.of(far).toShortString()} is still out of reach; puts its block away"
        }
        h.holdBlock = null
        return false
    }

    /**
     * A fresh stock with no cell placeable yet stays in the hand for [HOLD_MOVES] carrier moves when the job still has
     * open cells for all of it: they wait for support the other hand places. In r25 the hull blocks waited for the keel,
     * the stock went back, and the empty hand idled the first 3 minutes of every run.
     */
    private fun keepsForSupport(job: BuildJob, h: Hand): Boolean {
        h.supportHolding = keepsStock(job, h)
        return h.supportHolding
    }

    // r29 run 3: 5 end rods with 5 open cells went back on an unload walk and came again two trips later.
    private fun keepsStock(job: BuildJob, h: Hand): Boolean {
        val base = if (h.fetchMove >= 0) h.fetchMove else h.lastWorkMove
        if (base < 0 || movesSent - base >= HOLD_MOVES) return false
        // A worked stock stays only to save an unload walk; at a supply it goes back and the hand takes fresh work.
        if (h.fetchMove < 0 && job.supplies.any { level.isLoaded(it) && reaches(it.asLong()) }) return false
        // One hand waits at a time: two waiting hands could each hold what the other's support needs.
        if (hands.any { it !== h && it.supportHolding }) return false
        // m24 run5: an idle carrier makes no moves, so it held the job's last 6 slabs for 15 min while a peer reached their cells.
        if (h.supportMove == base) return h.supportKeeps && (zoneCount <= 1 || level.gameTime - h.supportAt < HOLD_STILL_TICKS)
        val item = h.heldBlock()?.asItem() ?: return false
        job.pendingItemsAnyKind(pendingItems)
        val open = pendingItems.getInt(item)
        h.supportMove = base
        h.supportAt = level.gameTime
        h.supportKeeps = open >= h.heldCount()
        if (h.supportKeeps) {
            say(h, job, ClawhodWhy.HOLD_FOR_SUPPORT, base) {
                "keeps ${h.heldCount()} ${BuildLog.itemName(item)}: no cell for it holds on anything yet, $open open; " +
                    "it waits up to $HOLD_MOVES carrier moves for the support"
            }
        }
        return h.supportKeeps
    }

    /**
     * [giver] at the gem gives half its blocks to the other hand when that hand is empty, idle and has no supply in
     * reach: both then place the same block. r26: an empty hand idled about 150 s a run while the other worked.
     * Each hand still holds one block type. The share counts as a fresh stock for [keepsForSupport].
     */
    private fun shareStock(job: BuildJob, giver: Hand) {
        if (giver.relaying || !giver.tool().isEmpty) return
        val block = giver.heldBlock() ?: return
        val item = block.asItem()
        val count = handCount(giver.slots, item)
        if (count < SHARE_MIN * 2) return
        val taker = hands.firstOrNull {
            it !== giver && it.stage == Stage.HOME && !it.relaying && it.tasks.isEmpty() && it.noWork && !it.hasCargo() &&
                it.tool().isEmpty && it.unusedStock !== item
        } ?: return
        if (job.supplies.any { level.isLoaded(it) && reaches(it.asLong()) }) return
        val give = minOf(count / 2, handRoomFor(taker.slots, item))
        if (give < SHARE_MIN) return
        val moved = handTake(giver.slots, item, give)
        val held = pickupInsert(taker.slots, ItemStack(item, moved), moved)
        check(held == moved) { "hand ${taker.index} took $held of $moved ${BuildLog.itemName(item)} from hand ${giver.index}" }
        be.handsChanged()
        taker.resetIdle()
        taker.pick.restartSearch()
        taker.fetchMove = movesSent
        taker.supportMove = -1
        say(taker, job, ClawhodWhy.SHARE_STOCK, movesSent) {
            "takes $moved of hand ${giver.index}'s ${BuildLog.itemName(item)}: it was empty with no supply in reach"
        }
    }

    /**
     * Another hand works a stock of [UNLOAD_NOW_HELD] or more: [h] would idle for all of it (r28 run 2: 2.5 min with
     * its leftovers), so its unload walk goes now. The working hand tops up at the supply; the tour brings both back.
     */
    private fun othersWorkFullStock(h: Hand): Boolean =
        hands.any { it !== h && !it.unloadDue && (!it.noWork || it.stage != Stage.HOME) && it.heldCount() >= UNLOAD_NOW_HELD }

    /** The hand's search found an out-of-reach BUILD cell that costs the block the hand holds. */
    private fun holdsForFarCell(h: Hand): Boolean {
        val p = h.pick
        val held = h.heldBlock() ?: return false
        if (p.farCell == NO_POS || !p.farBuild) return false
        val cost = p.farState?.planCost() as? PlanCost.Items ?: return false
        return clawhodBlockOf(cost.stack()) == held
    }

    /** A hand other than [h] holds blocks for a far cell and has no unload due. */
    private fun othersHoldForFar(h: Hand?): Boolean = hands.any { it !== h && !it.unloadDue && it.hasCargo() && holdsForFarCell(it) }

    /**
     * [h] puts back the item fetched for [stockFar] before the carrier moved: the search finds no cell for it there,
     * so the same stop asked for the same stock-up again, up to 81 s in a loop. The cell waits until the job progresses.
     */
    private fun dropUnusedStock(job: BuildJob, h: Hand) {
        val far = stockFar
        val item = stockFarItem
        if (!stockPutBackUnused(far, stockMoves, movesSent, item, h.heldBlock()?.asItem())) return
        stockFar = NO_POS
        failTourCell(far)
        markFarGivenUp(far)
        tourContext = Long.MIN_VALUE
        say(job, ClawhodWhy.STOCK_UNUSED, BlockPos.getX(far) xor BlockPos.getZ(far)) {
            "the hands put back the ${item?.let(BuildLog::itemName)} fetched for cell ${BlockPos.of(far).toShortString()} before the " +
                "carrier went there; the cell waits until the job progresses"
        }
    }

    private fun endStock() {
        stockItem = null
        stockAt = null
        stockSecond = null
        stockFirstCap = Int.MAX_VALUE
        beginStock()
    }

    /** A hand's flag from an earlier stock-up kept it empty through the next one (r15 run 2, 6 min). */
    private fun beginStock() {
        for (h in hands) {
            h.stocked = false
            h.stockedItem = null
        }
    }

    // ---- the carrier's room: no block goes into its body, or walls it in

    /** Claims the floor the carrier stands on, so other carriers of the job keep off it. */
    private fun claimStandingFloor(job: BuildJob) {
        val walker = carrier(level) ?: return
        if (!walker.orderSettled()) return
        // The claim is in the walk frame, as the spots sent to the walker are.
        val frame = walkFrame(job, walker)
        framePt.set(walker.x, walker.y + HALF, walker.z)
        frame?.worldToShip?.transformPosition(framePt)
        val bx = Mth.floor(framePt.x)
        val by = Mth.floor(framePt.y)
        val bz = Mth.floor(framePt.z)
        // A wall claim holds while the body stays by its cell: a floor claim under a wall body would be wrong.
        val held = job.standSpotOf(walker.uuid)
        if (held != NO_POS && job.standFaceOf(walker.uuid) != FLOOR_FACE &&
            maxOf(Math.abs(BlockPos.getX(held) - bx), Math.abs(BlockPos.getY(held) - by), Math.abs(BlockPos.getZ(held) - bz)) <= 1
        ) {
            return
        }
        val shape = walker.navShape()
        job.claimStandSpot(walker.uuid, BlockPos.asLong(bx, by - 1, bz), shape.radius * carrierScale, FLOOR_FACE, shape.height * carrierScale)
    }

    /** [packed] is a cell in the plan's frame: the shipyard for a ship job. Walkers are moved into that frame. */
    private fun keepsCarrierFree(packed: Long): Boolean {
        val x = BlockPos.getX(packed)
        val y = BlockPos.getY(packed)
        val z = BlockPos.getZ(packed)
        val job = floodJob
        val frame = job?.planShip(level)
        // A shipyard cell of a world job sits on another ship, out of this job's frame.
        if (frame == null && level.isBlockInShipyard(x, y, z)) return true
        val walker = carrier(level)
        if (otherHoldsNoted(x, y, z, walker?.uuid)) return false
        if (walker == null || job == null) return true
        val ship = level.shipObjectWorld.loadedShips.getById(carrierShip) ?: return true
        if (bodyIn(ship, walker.navShape(), x, y, z, frame, placeDip())) return false
        if (frame == null && onCarrierRoute(walker, x, y, z)) return false
        if (frame == null && strandsCarrier(job, walker, x, y, z)) return false
        // Only a carrier inside the plan with a way out can be walled in.
        if (refreshFlood(walker) != WayOut.OUT || reachable.isEmpty()) return true
        if (!touchesFlood(job, packed)) return true
        if (floodsLeft <= 0) return false
        floodsLeft--
        floodExcluded = packed
        val result = flood(walker, floodSeen)
        floodExcluded = NO_POS
        return result != WayOut.SHUT
    }

    /**
     * The cell is on the carrier's remaining world route, or one above it (the body is 2 high). m29 run5: the hands
     * filled the keel ahead of the walk, the body walked into the trench and stayed walled in with 96 blocks for 21000 ticks.
     */
    private fun onCarrierRoute(walker: ConstriliarEntity, x: Int, y: Int, z: Int): Boolean {
        val now = level.gameTime
        if (routeCellsTick != now) {
            routeCellsTick = now
            routeCellsNow.clear()
            walker.surfaceNavigator().routeCells(routeCellsNow, NO_SHIP_FRAME)
        }
        return routeCellsNow.contains(BlockPos.asLong(x, y, z)) || routeCellsNow.contains(BlockPos.asLong(x, y - 1, z))
    }

    private val routeCellsNow = LongOpenHashSet()
    private var routeCellsTick = Long.MIN_VALUE

    /**
     * A block at world cell ([x], [y], [z]) beside the carrier would leave its planner a pocket with no way to a
     * supply. The walls-in flood floods open air, so it passed a carrier on a finished crow's nest with no way down.
     * Out of checks this tick, the cell waits for the next.
     */
    private fun strandsCarrier(job: BuildJob, walker: ConstriliarEntity, x: Int, y: Int, z: Int): Boolean {
        val feet = walker.blockPosition()
        if (!nearFeet(feet.x, feet.y, feet.z, x, y, z, STRAND_NEAR)) return false
        val supply = job.supplies.firstOrNull() ?: return false
        val cell = BlockPos.asLong(x, y, z)
        collectTaken(job, feet, cell)
        if (takenNear.overflow) return true
        // m8 spark: 1.8 s of route searches for cells that came round again unchanged; the answer holds while the feet,
        // the face, the supply, the job's progress and the taken cells do.
        val up = walker.serverUp()
        val face = Direction.getNearest(up.x, up.y, up.z).get3DDataValue()
        val stamp = job.progressStamp()
        val feetKey = feet.asLong()
        val supplyKey = supply.asLong()
        if (feetKey != pocketFeet || face != pocketFace || stamp != pocketStamp || supplyKey != pocketSupply ||
            pocketMemo.size >= POCKET_MEMO_MAX || level.gameTime - pocketSince >= FLOOD_REUSE_TICKS
        ) {
            pocketMemo.clear()
            pocketSince = level.gameTime
            pocketFeet = feetKey
            pocketFace = face
            pocketStamp = stamp
            pocketSupply = supplyKey
        }
        // No full-key check: a hash clash gives one cell a wrong answer until the memo clears (FLOOD_REUSE_TICKS at most).
        val memoKey = HashCommon.mix(cell) xor takenNear.signature()
        val known = pocketMemo.get(memoKey)
        if (known != POCKET_UNKNOWN) return known == POCKET_STRANDS
        if (strandChecksLeft <= 0) return true
        strandChecksLeft--
        val away = Vec3.atCenterOf(supply)
        val strands = !walker.surfaceNavigator().leavesPocket(level, feet, away, cell, takenNear, up)
        pocketMemo.put(memoKey, if (strands) POCKET_STRANDS else POCKET_FREE)
        return strands
    }

    private val pocketMemo = Long2ByteOpenHashMap().apply { defaultReturnValue(POCKET_UNKNOWN) }
    private var pocketFeet = NO_POS
    private var pocketFace = -1
    private var pocketStamp = Long.MIN_VALUE
    private var pocketSupply = NO_POS
    private var pocketSince = Long.MIN_VALUE

    /** Fills [takenNear] with the PLACE cells the hands took near [feet] and did not place yet, but [cell]. */
    private fun collectTaken(job: BuildJob, feet: BlockPos, cell: Long) {
        takenNear.clear()
        for (h in hands) {
            // Rotates the deque once instead of an iterator: no allocation, same order after.
            repeat(h.tasks.size) {
                val t = h.tasks.pollFirst()
                addTaken(job, h, feet, cell, t)
                h.tasks.addLast(t)
            }
            val picked = h.pick.tasks
            for (i in picked.indices) addTaken(job, h, feet, cell, picked[i])
        }
    }

    private fun addTaken(job: BuildJob, h: Hand, feet: BlockPos, cell: Long, t: BuildTask) {
        if (t.kind != TaskKind.PLACE) return
        val p = t.pos
        if (!nearFeet(feet.x, feet.y, feet.z, p.x, p.y, p.z, TAKEN_NEAR) || p.asLong() == cell) return
        if (job.isReservedBy(t.cell, h.workerId)) takenNear.add(p.asLong())
    }

    /**
     * The carrier walked up after the pick (r24 run 3: the crow's nest floor was taken while it climbed): a block
     * that now shuts it in goes back to the job, which defers it until the carrier leaves. Out of checks, it waits.
     * Null: place it. False: [h] waits a tick. True: [t] went back to the job.
     */
    @Suppress("ReturnCount") // One return per outcome reads clearer than nested branches.
    private fun pocketAtPlace(level: ServerLevel, job: BuildJob, h: Hand, t: BuildTask): Boolean? {
        if (t.kind != TaskKind.PLACE || job.planShip(level) != null) return null
        val walker = carrier(level) ?: return null
        val feet = walker.blockPosition()
        if (!nearFeet(feet.x, feet.y, feet.z, t.pos.x, t.pos.y, t.pos.z, STRAND_NEAR)) return null
        if (strandChecksLeft <= 0) {
            waitHere(h)
            return false
        }
        if (!strandsCarrier(job, walker, t.pos.x, t.pos.y, t.pos.z)) return null
        say(h, job, ClawhodWhy.CARRIER_IN_WAY, t.pos.hashCode()) {
            "a block at ${t.pos.toShortString()} would shut the carrier in; the cell goes back to the job until the carrier leaves"
        }
        job.release(t.cell, h.workerId)
        return true
    }

    /** This carrier's body, or another job carrier's body or claimed stand spot, takes plan cell [pos]. Notes the holder. */
    private fun walkerHolds(job: BuildJob, pos: BlockPos): Boolean {
        val walker = carrier(level)
        if (otherHoldsNoted(pos.x, pos.y, pos.z, walker?.uuid)) return true
        if (walker == null) return false
        val ship = level.shipObjectWorld.loadedShips.getById(carrierShip) ?: return false
        return bodyIn(ship, walker.navShape(), pos.x, pos.y, pos.z, job.planShip(level), placeDip())
    }

    /** Another job carrier holds plan cell ([x], [y], [z]): its Clawhods learn which cell waits on them, so an idle one steps out. */
    private fun otherHoldsNoted(x: Int, y: Int, z: Int, own: UUID?): Boolean {
        val holder = otherCarrierHolding(x, y, z, own) ?: return false
        val cell = BlockPos.asLong(x, y, z)
        for (i in jobPeers.indices) if (jobPeers[i].carrierId == holder) jobPeers[i].blockedCell = cell
        return true
    }

    /**
     * The walker of another Clawhod of the job whose body, or whose claimed stand spot, takes plan cell
     * ([x], [y], [z]), or null. Walkers are VS2 ships, so the ENTITY_IN_CELL test does not see them.
     */
    private fun otherCarrierHolding(x: Int, y: Int, z: Int, own: UUID?): UUID? {
        val job = floodJob ?: return null
        for (i in jobPeers.indices) {
            val peer = jobPeers[i]
            val walker = peer.carrier(level) ?: continue
            if (walker.uuid == own) continue
            if (peer.carrierHolds(job, walker, x, y, z)) return walker.uuid
        }
        return null
    }

    /**
     * This Clawhod's carrier [walker], with its body or on its claimed stand spot, takes plan cell ([x], [y], [z]).
     * The body is tested in the plan's frame; the cell goes into the stand spot's own frame (world or shipyard).
     */
    private fun carrierHolds(job: BuildJob, walker: ConstriliarEntity, x: Int, y: Int, z: Int): Boolean {
        val cell = BlockPos.asLong(x, y, z)
        val spot = job.standSpotOf(walker.uuid)
        val spotFace = job.standFaceOf(walker.uuid)
        var nearSpot = false
        var spotK = carrierScale
        if (spot != NO_POS) {
            val spotShip = frameOfBlock(spot)
            spotK = carrierScale / (spotShip?.transform?.shipToWorldScaling?.x() ?: 1.0)
            toFrame(spotShip, cell, cellPoint)
            nearSpot = cellNearSpot(spot, spotFace, spotK)
        }
        toFrame(null, cell, bodyPoint)
        val ship = level.shipObjectWorld.loadedShips.getById(carrierShip)
        val box = ship?.worldAABB
        val nearBody = box != null && bodyPointNear(box)
        if (!nearSpot && !nearBody) return false
        // navShape rescans the body's blocks: once per tick is enough for other Clawhods' checks.
        if (heldShapeAt != level.gameTime) {
            heldShape = walker.navShape()
            heldShapeAt = level.gameTime
        }
        val shape = heldShape ?: return false
        val inSpotBody = nearSpot && if (spotFace == FLOOR_FACE) {
            pointInBody(spot, shape, cellPoint.x, cellPoint.y, cellPoint.z, spotK)
        } else {
            pointInWallBody(spot, spotFace, shape, cellPoint.x, cellPoint.y, cellPoint.z, spotK)
        }
        if (inSpotBody) return true
        return nearBody && bodyIn(ship, shape, x, y, z, job.planShip(level))
    }

    /** [cellPoint] (in the stand spot's frame) lies inside the box any body on [spot] can fill, scaled by [spotK]. */
    private fun cellNearSpot(spot: Long, spotFace: Int, spotK: Double): Boolean {
        val reach = (ConstriliarCargoShape.MAX_REACH + 1.0) * spotK
        val dx = Math.abs(cellPoint.x - BlockPos.getX(spot) - HALF)
        val dz = Math.abs(cellPoint.z - BlockPos.getZ(spot) - HALF)
        if (spotFace == FLOOR_FACE) {
            val base = BlockPos.getY(spot) + 1
            return cellPoint.y > base && cellPoint.y < base + ConstriliarCargoShape.MAX_HEIGHT * spotK && dx <= reach && dz <= reach
        }
        // A wall body lies out along any axis: a cube round its cell, as far as the longest body goes.
        val far = reach + ConstriliarCargoShape.MAX_HEIGHT * spotK
        return dx <= far && Math.abs(cellPoint.y - BlockPos.getY(spot) - HALF) <= far && dz <= far
    }

    /** [bodyPoint] (world) is within a block of [box]. */
    private fun bodyPointNear(box: AABBdc): Boolean =
        bodyPoint.x + 1 > box.minX() && bodyPoint.x - 1 < box.maxX() &&
            bodyPoint.y + 1 > box.minY() && bodyPoint.y - 1 < box.maxY() && bodyPoint.z + 1 > box.minZ() && bodyPoint.z - 1 < box.maxZ()

    /** The ship whose shipyard holds block [packed], or null for a world block. */
    private fun frameOfBlock(packed: Long): Ship? {
        val x = BlockPos.getX(packed)
        val z = BlockPos.getZ(packed)
        return if (level.isBlockInShipyard(x, BlockPos.getY(packed), z)) level.getShipManagingPos(x shr 4, z shr 4) else null
    }

    private val cellPoint = Vector3d()
    private val bodyPoint = Vector3d()
    private var heldShape: ConstriliarCargoShape? = null
    private var heldShapeAt = Long.MIN_VALUE

    /**
     * A block of the carrier's body (plate or load) fills more than [BODY_DIP] of cell ([x], [y], [z]) of [frame]
     * (the plan's ship, or null for the world) on every axis. VS2's own oriented-box test decides it: the body's
     * boxes go into [frame], and the cell shrunk by [BODY_DIP] on each side must touch one.
     */
    private fun bodyIn(ship: Ship, shape: ConstriliarCargoShape, x: Int, y: Int, z: Int, frame: Ship?, dip: Double = BODY_DIP): Boolean {
        val query = bodyQuery(ship, shape, frame)
        return query.penetrationResponse(x + dip, y + dip, z + dip, x + 1 - dip, y + 1 - dip, z + 1 - dip).lengthSquared() > 0.0
    }

    /**
     * Inset of a cell box for this carrier's own placements. r25L and r27d: a void_harness went in by a body that
     * overlapped it less than [BODY_DIP]; VS2 pushed the walker out at 50 m/s and it wedged on the bowsprit. A walking
     * body moves on before the clip ends, so then the box grows past the cell.
     */
    private fun placeDip(): Double = if (moveSpot != NO_POS) PLACE_DIP_MOVING else PLACE_DIP

    /** The carrier body's boxes moved into [frame], built once per tick and frame. */
    private fun bodyQuery(ship: Ship, shape: ConstriliarCargoShape, frame: Ship?): ShipCollisionQuery {
        val frameId = frame?.id ?: -1L
        val cached = bodyQueryNow
        if (cached != null && bodyQueryAt == level.gameTime && bodyQueryFrame == frameId && bodyQueryShip == ship.id) return cached
        if (frame == null) bodyToFrame.set(ship.shipToWorld) else frame.worldToShip.mul(ship.shipToWorld, bodyToFrame)
        val query = ShipCollisionQuery()
        val boxes = query.addShip(bodyToFrame)
        for (i in 0 until shape.cellCount) {
            val c = shape.cells[i]
            val cx = BlockPos.getX(c).toDouble()
            val cy = BlockPos.getY(c).toDouble()
            val cz = BlockPos.getZ(c).toDouble()
            boxes.addBox(cx, cy, cz, cx + 1, cy + 1, cz + 1)
        }
        bodyQueryNow = query
        bodyQueryAt = level.gameTime
        bodyQueryFrame = frameId
        bodyQueryShip = ship.id
        return query
    }

    private val bodyToFrame = Matrix4d()
    private var bodyQueryNow: ShipCollisionQuery? = null
    private var bodyQueryAt = Long.MIN_VALUE
    private var bodyQueryFrame = -1L
    private var bodyQueryShip = Long.MIN_VALUE

    /**
     * No other ship's block overlaps the box of [frame] (null: the world; else the deck ship whose shipyard the box is
     * in): VS2's own entity-vs-ship test (intersecting ships, the box in each shipyard, its block collisions as
     * oriented boxes moved into [frame]). The carrier's own body and the frame's own ship never count; the deck's own
     * blocks are checked cell by cell. Other walkers' bodies count when [walkersBlock] (a stand spot or a route must
     * not go into or onto them), not for the walls-in flood, as they walk away. While a walls-in flood tests a plan
     * cell of a ship job, that cell counts as placed.
     */
    @Suppress("LongParameterList") // A box is six plain values, a flag and a frame.
    private fun shipsClear(
        minX: Double, minY: Double, minZ: Double, maxX: Double, maxY: Double, maxZ: Double, walkersBlock: Boolean,
        frame: Ship? = null,
    ): Boolean {
        roomBox.setMin(minX, minY, minZ).setMax(maxX, maxY, maxZ)
        if (frame == null) roomWorld.set(roomBox) else roomBox.transform(frame.shipToWorld, roomWorld)
        val dim = level.dimensionId
        val excludedShip = if (floodExcluded == NO_POS) null else frameOfBlock(floodExcluded)
        for (ship in level.shipObjectWorld.loadedShips.getIntersecting(roomWorld, dim)) {
            if (ship.id == carrierShip || ship.id == frame?.id) continue
            if (!walkersBlock && ConstriliarImpactSounds.walkerOf(dim, ship.id) != null) continue
            if (frame == null) {
                roomBox.transform(ship.worldToShip, roomLocal)
                shipToRoom.set(ship.shipToWorld)
            } else {
                ship.worldToShip.mul(frame.shipToWorld, roomToShip)
                roomBox.transform(roomToShip, roomLocal)
                frame.worldToShip.mul(ship.shipToWorld, shipToRoom)
            }
            val query = ShipCollisionQuery()
            val boxes = query.addShip(shipToRoom)
            val local = AABB(roomLocal.minX, roomLocal.minY, roomLocal.minZ, roomLocal.maxX, roomLocal.maxY, roomLocal.maxZ)
            for (shape in level.getBlockCollisions(null, local)) shape.forAllBoxes(boxes::addBox)
            if (excludedShip != null && excludedShip.id == ship.id) {
                val ex = floodExcluded
                val ex0 = BlockPos.getX(ex).toDouble()
                val ey0 = BlockPos.getY(ex).toDouble()
                val ez0 = BlockPos.getZ(ex).toDouble()
                boxes.addBox(ex0, ey0, ez0, ex0 + 1, ey0 + 1, ez0 + 1)
            }
            val hit = query.penetrationResponse(minX, minY, minZ, maxX, maxY, maxZ)
            if (hit.lengthSquared() > 0.0) return false
        }
        return true
    }

    private val roomBox = AABBd()
    private val roomWorld = AABBd()
    private val roomLocal = AABBd()
    private val roomToShip = Matrix4d()
    private val shipToRoom = Matrix4d()

    /** The carrier's way out of the plan, flooded at most once per tick into [reachable]; empty when it is outside. */
    private fun refreshFlood(walker: ConstriliarEntity): WayOut {
        if (floodAt == level.gameTime) return floodResult
        floodAt = level.gameTime
        // m8 spark: this flood ran every tick for each Clawhod (3 s of 29 s in tickWork) on a body and plan that had
        // not changed. A moved body, a new support face or shape, or job progress floods again.
        val pos = deckCell(walker, floodJob?.let { walkFrame(it, walker) })
        val up = walker.serverUp()
        val face = Direction.getNearest(up.x, up.y, up.z).get3DDataValue()
        val height = walker.navShape().let { it.height * SHAPE_KEY_SPAN + it.radiusAt(0) }
        val stamp = floodJob?.progressStamp() ?: Long.MIN_VALUE
        if (pos == floodPos && face == floodUpFace && height == floodHeight && stamp == floodStamp && floodJob === floodJobLast &&
            level.gameTime - floodSince < FLOOD_REUSE_TICKS
        ) {
            floodJob?.let { floodContext(walker, it) }
            return floodResult
        }
        floodResult = flood(walker, reachable)
        floodPos = pos
        floodUpFace = face
        floodHeight = height
        floodStamp = stamp
        floodJobLast = floodJob
        floodSince = level.gameTime
        return floodResult
    }

    private var floodPos = NO_POS
    private var floodUpFace = -1
    private var floodHeight = -1
    private var floodStamp = Long.MIN_VALUE
    private var floodJobLast: BuildJob? = null
    private var floodSince = Long.MIN_VALUE

    /**
     * The walls-in flood, in the carrier's walk frame: the plan ship's shipyard on any face of it (the plan's own
     * frame), else the world, where ship blocks count through [shipsClear]. Body layers run away from the support.
     */
    private fun flood(walker: ConstriliarEntity, seen: LongOpenHashSet): WayOut {
        val job = floodJob ?: return WayOut.OUT
        val frame = floodContext(walker, job)
        val up = walker.serverUp()
        framePt.set(walker.x + up.x * HALF, walker.y + up.y * HALF, walker.z + up.z * HALF)
        frame?.worldToShip?.transformPosition(framePt)
        val x = Mth.floor(framePt.x)
        val y = Mth.floor(framePt.y)
        val z = Mth.floor(framePt.z)
        if (outOfPlan.out(x, y, z)) {
            seen.clear()
            return WayOut.OUT
        }
        val minY = minOf(y, frameBaseY(job, frame)) - 1
        roomFace = floodFace
        syncFitsMemo(job, frame)
        floodWalker = walker
        val result = wayOut(x, y, z, minY, frameTopY(job, frame) + 1, bodyRoom, outOfPlan, floodQueue, seen, FLOOD_CAP)
        floodWalker = null
        roomFace = Direction.DOWN
        return result
    }

    /** Sets the body, frame, scale and support face that [flood] and the cell checks after it read. */
    private fun floodContext(walker: ConstriliarEntity, job: BuildJob): Ship? {
        bodyShape = walker.navShape()
        val frame = walkFrame(job, walker)
        floodFrame = frame
        roomFrame = frame
        roomWalkersBlock = false
        bodyK = carrierScale / (frame?.transform?.shipToWorldScaling?.x() ?: 1.0)
        floodFace = supportFaceIn(frame, walker.serverUp())
        return frame
    }

    private fun syncFitsMemo(job: BuildJob, frame: Ship?) {
        val stamp = job.progressStamp()
        val frameId = frame?.id ?: -1L
        val sameBody = fitsMemoFace == roomFace && fitsMemoK == bodyK && sameMemoShape()
        if (fitsMemoTick != level.gameTime || fitsMemoStamp != stamp || fitsMemoFrame != frameId || !sameBody) {
            fitsMemo.clear()
            fitsMemoTick = level.gameTime
            fitsMemoStamp = stamp
            fitsMemoFrame = frameId
            fitsMemoFace = roomFace
            fitsMemoK = bodyK
            rememberMemoShape()
        }
        excludedViaShip = floodExcluded != NO_POS && frame == null && frameOfBlock(floodExcluded) != null
    }

    /** [bodyShape] reads as the memo's: one walker keeps one shape object and rescans it in place. */
    private fun sameMemoShape(): Boolean {
        val shape = bodyShape ?: return fitsMemoHeight == -1
        if (shape.height != fitsMemoHeight || shape.height > fitsMemoRadii.size) return false
        for (layer in 0 until shape.height) if (fitsMemoRadii[layer] != maxOf(shape.radiusAt(layer), 0)) return false
        return true
    }

    private fun rememberMemoShape() {
        val shape = bodyShape
        fitsMemoHeight = shape?.height ?: -1
        if (shape == null) return
        for (layer in 0 until minOf(shape.height, fitsMemoRadii.size)) fitsMemoRadii[layer] = maxOf(shape.radiusAt(layer), 0)
    }

    /**
     * [bodyFits] for the walls-in flood. A block in the excluded cell only takes room away, so a base fits with it
     * when it fits without it and the cell is outside the body's room.
     */
    private fun floodFits(x: Int, y: Int, z: Int): Boolean {
        if (excludedViaShip) return bodyFits(x, y, z)
        val key = BlockPos.asLong(x, y, z)
        val known = fitsMemo.get(key)
        val fits = if (known != 0) {
            known == MEMO_FITS
        } else {
            val excluded = floodExcluded
            floodExcluded = NO_POS
            val f = bodyFits(x, y, z)
            floodExcluded = excluded
            fitsMemo.put(key, if (f) MEMO_FITS else MEMO_NO_FIT)
            f
        }
        return fits && (floodExcluded == NO_POS || !excludedInRoom(x, y, z))
    }

    /** The excluded cell lies in a layer box of the body with base ([x], [y], [z]), as [bodyFits] lays them. */
    private fun excludedInRoom(x: Int, y: Int, z: Int): Boolean {
        val shape = bodyShape
        val ex = BlockPos.getX(floodExcluded)
        val ey = BlockPos.getY(floodExcluded)
        val ez = BlockPos.getZ(floodExcluded)
        for (layer in 0 until (shape?.height ?: 2)) {
            if (!bodyLayer(x, y, z, layer, maxOf(shape?.radiusAt(layer) ?: 0, 0), bodyK, roomFace)) return true
            if (ex in lx0..lx1 && ey in ly0..ly1 && ez in lz0..lz1) return true
        }
        return false
    }

    /** The face [up] (world) stands on, in [frame] (null: world). */
    private fun supportFaceIn(frame: Ship?, up: Vector3dc): Direction {
        faceScratch.set(up)
        frame?.worldToShip?.transformDirection(faceScratch)
        return Direction.getNearest(-faceScratch.x, -faceScratch.y, -faceScratch.z)
    }

    private val faceScratch = Vector3d()
    /** The support face of the last walls-in flood: its body layers run away from it. */
    private var floodFace = Direction.DOWN
    /** The support face [bodyFits] lays body layers on. */
    private var roomFace = Direction.DOWN

    private var floodFrame: Ship? = null

    /** Base ([x], [y], [z]) of the flood frame is out of the plan. A plan on a ship has open air under it. */
    private fun planOut(job: BuildJob, x: Int, y: Int, z: Int): Boolean {
        val onShip = job.planShip(level) != null
        val p = if (roomFrame != null || !onShip) BlockPos.asLong(x, y, z) else job.toPlanFrame(level, x, y, z)
        val bottomY = if (onShip) job.planBottomY else GROUND_PLAN_BOTTOM
        return planLayerOut(BlockPos.getY(p), job.inFootprint(BlockPos.getX(p), BlockPos.getZ(p)), job.planTopY, bottomY)
    }

    /** A block in plan cell [packed] would fill a body base the cached flood reached, in the flood's frame. */
    private fun touchesFlood(job: BuildJob, packed: Long): Boolean {
        val x = BlockPos.getX(packed)
        val y = BlockPos.getY(packed)
        val z = BlockPos.getZ(packed)
        if (floodFrame != null || job.planShip(level) == null) return touchesReachable(x, y, z)
        // A ship cell seen from a world flood: its centre's block and the blocks round it, as a rotated cell may reach them.
        toFrame(null, packed, framePt)
        val bx = Mth.floor(framePt.x)
        val by = Mth.floor(framePt.y)
        val bz = Mth.floor(framePt.z)
        for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) if (touchesReachable(bx + dx, by + dy, bz + dz)) return true
        return false
    }

    /** A block at ([x], [y], [z]) would fill a body base the cached flood reached. */
    private fun touchesReachable(x: Int, y: Int, z: Int): Boolean {
        val shape = bodyShape ?: return reachable.contains(BlockPos.asLong(x, y, z))
        if (floodFace != Direction.DOWN || Math.abs(bodyK - 1.0) >= SCALE_EPS) return touchesReachableScaled(shape, x, y, z)
        for (layer in 0 until shape.height) {
            val r = maxOf(shape.radiusAt(layer), 0)
            for (a in -r..r) {
                for (b in -r..r) if (reachable.contains(BlockPos.asLong(x - a, y - layer, z - b))) return true
            }
        }
        return false
    }

    /** [touchesReachable] for scaled body cells or a body off a wall or ceiling: every reached base near the cell
     *  whose layer cells take it. */
    private fun touchesReachableScaled(shape: ConstriliarCargoShape, x: Int, y: Int, z: Int): Boolean {
        val across = minOf(Mth.ceil((maxOf(shape.radius, 0) + HALF) * bodyK), MAX_BODY_SPAN)
        val up = minOf(Mth.ceil(shape.height * bodyK), MAX_BODY_SPAN)
        val upright = floodFace == Direction.DOWN
        val side = if (upright) across else maxOf(across, up)
        for (bx in x - side..x + side) {
            for (bz in z - side..z + side) {
                for (by in (if (upright) y - up else y - side)..(if (upright) y else y + side)) {
                    if (reachable.contains(BlockPos.asLong(bx, by, bz)) && cellInBody(shape, bx, by, bz, x, y, z)) return true
                }
            }
        }
        return false
    }

    private fun cellInBody(shape: ConstriliarCargoShape, bx: Int, by: Int, bz: Int, x: Int, y: Int, z: Int): Boolean {
        for (layer in 0 until shape.height) {
            if (!bodyLayer(bx, by, bz, layer, maxOf(shape.radiusAt(layer), 0), bodyK, floodFace)) return true
            if (x in lx0..lx1 && y in ly0..ly1 && z in lz0..lz1) return true
        }
        return false
    }

    /**
     * The carrier's whole body, base at ([x], [y], [z]) of [roomFrame], has free cells (the tested block counts as
     * placed). In the world frame no ship block may be in the body's room either.
     */
    private fun bodyFits(x: Int, y: Int, z: Int): Boolean {
        val shape = bodyShape
        val height = shape?.height ?: 2
        for (layer in 0 until height) {
            if (!bodyLayer(x, y, z, layer, maxOf(shape?.radiusAt(layer) ?: 0, 0), bodyK, roomFace)) return false
            for (cx in lx0..lx1) {
                for (cy in ly0..ly1) {
                    for (cz in lz0..lz1) {
                        roomCursor.set(cx, cy, cz)
                        if (roomCursor.asLong() == floodExcluded || !level.isLoaded(roomCursor)) return false
                        if (!level.getBlockState(roomCursor).getCollisionShape(level, roomCursor).isEmpty) return false
                    }
                }
            }
            // On a deck the deck's own cells were checked above; other ships count there only for the route check.
            if ((roomFrame == null || roomWalkersBlock) && !shipsClear(bx0, by0, bz0, bx1, by1, bz1, roomWalkersBlock, roomFrame)) {
                return false
            }
        }
        return true
    }

    /**
     * The carrier stands in the plan with no way out for its whole body: logs it and sends it to a floor outside
     * the plan, so it climbs or jumps for it. True when that was handled; false lets the usual moves go on.
     */
    private fun carrierTrapped(level: ServerLevel, job: BuildJob): Boolean {
        val walker = carrier(level) ?: return false
        if (refreshFlood(walker) != WayOut.SHUT) return false
        say(job, ClawhodWhy.CARRIER_TRAPPED, walker.blockPosition().hashCode()) {
            "the carrier at ${walker.blockPosition().toShortString()} has no way out of the plan for its whole body " +
                "(h=${bodyShape?.height}, face=${floodFace.name.lowercase()}, ${reachable.size} spots inside)"
        }
        val ready = readyCarrier(level, job, "the carrier is walled in") ?: return true
        clearFor(ready, job)
        val floor = BlockPos.offset(walkerBase(ready), 0, -1, 0)
        // A floor out of the plan is often past one reach from the middle of a room: look a step out each way.
        for (d in Direction.Plane.HORIZONTAL) {
            val toward = BlockPos.offset(floor, d.stepX * TRAPPED_LOOK, 0, d.stepZ * TRAPPED_LOOK)
            val spot = findSpot(level, job, toward, NO_POS, route = false)
            if (spot == NO_POS || !outsidePlan(job, spot)) continue
            sendCarrier(ready, spot)
            say(job, ClawhodWhy.CARRIER_TRAPPED_MOVE, BlockPos.getX(spot) xor BlockPos.getZ(spot)) {
                "the walled-in carrier climbs out to ${BlockPos.of(spot).toShortString()}${spotNote(job, spot)}"
            }
            return true
        }
        // The flood can miss a way out the planner has: a trap check must never hold the carrier still for good.
        say(job, ClawhodWhy.CARRIER_TRAPPED_NO_EXIT) {
            "no floor outside the plan is near the walled-in carrier; the next cell's move goes out as usual"
        }
        return false
    }

    /** A cell waits because the block would go into the carrier, or wall it in: the carrier steps out. */
    private fun carrierInWay(level: ServerLevel, job: BuildJob): Boolean {
        val h = hands.firstOrNull { it.pick.reportTally().has(WhyNot.CARRIER_IN_WAY) } ?: return false
        val cell = h.pick.reportTally().firstPosOf(WhyNot.CARRIER_IN_WAY)
        // Another carrier holds it: that carrier steps out (stepOutForOthers), not this one.
        if (otherCarrierHolding(cell.x, cell.y, cell.z, carrier(level)?.uuid) != null) return false
        val ready = readyCarrier(level, job, "cell ${cell.toShortString()} would go into the carrier, or wall it in")
            ?: return true
        clearFor(ready, job)
        remember(BlockPos.offset(walkerBase(ready), 0, -1, 0))
        val spot = findSpot(level, job, cell.asLong(), NO_POS, coverLayer = cell.y)
        if (spot == NO_POS) {
            say(job, ClawhodWhy.NO_WORK_POSITION) { "no floor for the carrier to step out to from cell ${cell.toShortString()}${rejectNote()}" }
            return true
        }
        sendCarrier(ready, spot)
        say(job, ClawhodWhy.CARRIER_IN_WAY, BlockPos.getX(spot) xor BlockPos.getZ(spot)) {
            "cell ${cell.toShortString()} waits for the carrier: it steps out to ${BlockPos.of(spot).toShortString()}${spotNote(job, spot)}"
        }
        return true
    }

    /** Another Clawhod of the job waits on a cell this carrier's body or stand spot holds: the idle carrier steps out. */
    private fun stepOutForOthers(level: ServerLevel, job: BuildJob): Boolean {
        val cell = blockedCell
        if (cell == NO_POS) return false
        blockedCell = NO_POS
        val walker = carrier(level) ?: return false
        if (!carrierHolds(job, walker, BlockPos.getX(cell), BlockPos.getY(cell), BlockPos.getZ(cell))) return false
        val at = BlockPos.of(cell).toShortString()
        val ready = readyCarrier(level, job, "another Clawhod's cell $at waits for this carrier") ?: return true
        clearFor(ready, job)
        remember(BlockPos.offset(walkerBase(ready), 0, -1, 0))
        framePoint(cell, avoidPts, 0)
        avoidCount = 1
        val spot = findSpot(level, job, cell, NO_POS)
        avoidCount = 0
        if (spot == NO_POS) {
            say(job, ClawhodWhy.NO_WORK_POSITION) { "no floor for the carrier to step out to from another Clawhod's cell $at${rejectNote()}" }
            return true
        }
        sendCarrier(ready, spot)
        say(job, ClawhodWhy.CARRIER_IN_WAY, BlockPos.getX(spot) xor BlockPos.getZ(spot)) {
            "another Clawhod's cell $at waits for this carrier: it steps out to ${BlockPos.of(spot).toShortString()}${spotNote(job, spot)}"
        }
        return true
    }

    fun save(tag: CompoundTag) {
        jobId?.let { tag.putUUID(NBT_JOB, it) }
        var mask = 0
        for (h in hands) for (i in 0 until HAND_SLOTS) if (h.isCargo(i) && isClawhodTool(h.slots[i])) mask = mask or (1 shl (h.index * HAND_SLOTS + i))
        if (mask != 0) tag.putInt(NBT_CARRIED, mask)
    }

    fun load(tag: CompoundTag) {
        jobId = if (tag.hasUUID(NBT_JOB)) tag.getUUID(NBT_JOB) else null
        val mask = tag.getInt(NBT_CARRIED)
        for (h in hands) {
            for (i in 0 until HAND_SLOTS) h.setCarried(i, mask and (1 shl (h.index * HAND_SLOTS + i)) != 0)
            h.clearPlace()
            h.tasks.clear()
            h.stage = Stage.HOME
            be.setHandTarget(h.index, NO_POS)
        }
    }

    /** One hand: its own trip, cells (by its own id), punch and debug note. */
    private inner class Hand(val index: Int) : BuildWorker {
        val pick = WorkerPick(BuildPattern.byId(be.workerId.hashCode()))
        val slots: MutableList<ItemStack> get() = be.hand(index)
        val note = ReasonNote()

        var stage = Stage.HOME
        val tasks = ArrayDeque<BuildTask>()
        var supply: BlockPos? = null
        var fetchItem: Item? = null
        var fetchCount = 0
        var arriveAt = 0L

        /** See [WorkerPick.extraSupply] and [WorkerPick.kitLeg]. */
        var extraSupply: BlockPos? = null
        var extraItem: Item? = null
        var extraCount = 0
        var kitLeg = false

        /** Where the hand is, in world space, for flight times; [refreshGem] moves it with its frame each tick. */
        val pos = Vector3d()

        /** The cell (packed) of [pos] in its own frame; NO_POS for the gem. */
        var at = NO_POS

        var idleUntil = 0L
        var idleEpoch = -1

        /** The last search found nothing in reach for this hand to do here. */
        var noWork = false

        /** A tool hand that just cut waits at the cell for its next pick, as it goes home only to swap or idle. */
        var cutChain = false

        /** When this hand's search first found its next cell out of reach, so the older one goes first. */
        var farSince = Long.MAX_VALUE

        var punchCell = NO_POS
        var punchPos: BlockPos? = null
        var punchState: BlockState? = null
        var punchTicks = 0
        var punchTotal = 0
        var punchSent = -1

        private var idFrom: UUID? = null
        private var id: UUID? = null

        // Made from the clawhod's id, which VS2 copies with the NBT, so a moved clawhod keeps its hands' cells.
        override val workerId: UUID
            get() {
                val base = be.workerId
                if (base !== idFrom) {
                    idFrom = base
                    id = handWorkerId(base, index)
                }
                return checkNotNull(id)
            }
        override val buildNote: ReasonNote get() = note

        fun resetIdle() {
            idleUntil = 0L
            noWork = false
        }

        /** The tick the hand first worked its current PLACE or FIX task, or [NO_TICK]; and whether the block is in. */
        var placeSince = NO_TICK
        var placeDone = false

        fun clearPlace() {
            placeSince = NO_TICK
            placeDone = false
        }

        fun releaseTasks(job: BuildJob) {
            clearPlace()
            for (t in tasks) job.release(t.cell, workerId)
            tasks.clear()
        }

        fun dropWork() {
            clearPlace()
            looseItem = null
            mineTask = null
            tasks.clear()
            supply = null
            fetchItem = null
            fetchCount = 0
            extraSupply = null
            extraItem = null
            extraCount = 0
            kitLeg = false
            noWork = false
        }

        override fun heldBlock(): Block? = handBlock(slots)

        override fun heldCount(): Int = heldBlock()?.let { handCount(slots, it) } ?: 0

        // Slot room only: the user's rule is that held items add no mass to the carrier.
        // The user's rule: a hand with a tool only breaks; the free hand carries.
        override fun capacity(block: Block): Int = if (tool().isEmpty) handRoom(slots, block) else 0

        override fun hold(stack: ItemStack): Int {
            val block = clawhodBlockOf(stack) ?: return 0
            val taken = pickupInsert(slots, stack, minOf(capacity(block), stack.count))
            if (taken > 0) be.handsChanged()
            return taken
        }

        override fun takeMany(count: Int) {
            val block = heldBlock() ?: return
            if (handTake(slots, block, count) > 0) be.handsChanged()
        }

        override fun countOf(item: Item): Int = handCount(slots, item)

        override fun take(item: Item, count: Int) {
            if (handTake(slots, item, count) > 0) be.handsChanged()
        }

        override fun hasRoomFor(item: Item, count: Int): Boolean = tool().isEmpty && handRoomFor(slots, item) >= count

        override fun takeFromOtherHand(item: Item, count: Int): Boolean {
            if (!hasRoomFor(item, count)) return false
            val giver = hands.firstOrNull {
                it !== this && it.stage == Stage.HOME && it.tasks.isEmpty() && !it.relaying && handCount(it.slots, item) >= count
            } ?: return false
            val moved = handTake(giver.slots, item, count)
            val held = pickupInsert(slots, ItemStack(item, moved), moved)
            check(held == moved) { "hand $index took $held of $moved ${BuildLog.itemName(item)} from hand ${giver.index}" }
            be.handsChanged()
            return true
        }

        // The user's rule: cut drops go in the hand, then in a supply in reach; the caller drops the rest.
        override fun holdPickups(stacks: List<ItemStack>): List<ItemStack> {
            val job = jobId?.let { BuildJobs.get(level).job(it) }
            var left: ArrayList<ItemStack>? = null
            for (stack in stacks) {
                if (stack.isEmpty) continue
                val taken = if (tool().isEmpty) pickupInsert(slots, stack, stack.count) else 0
                var rest = if (taken < stack.count) stack.copyWithCount(stack.count - taken) else ItemStack.EMPTY
                if (!rest.isEmpty && job != null) rest = depositInReach(job, rest)
                if (!rest.isEmpty) (left ?: ArrayList<ItemStack>().also { left = it }).add(rest)
            }
            be.handsChanged()
            return left ?: emptyList()
        }

        override fun reaches(packedPos: Long): Boolean = reachesFor(this, packedPos)

        // A moving gem's forecast once took a supply 20 blocks ahead on a bending route; fetch() checks the gem now.
        override fun reachesSupply(packedPos: Long): Boolean = this@ClawhodWorker.reaches(packedPos) && reachesFor(this, packedPos)

        override fun skipsFar(packedPos: Long): Boolean = farGivenUp.contains(packedPos) || outsideZone(packedPos)

        override fun canEverHold(block: Block): Boolean = handRoom(EMPTY_HAND, block) > 0

        override fun keepsCarrierFree(packedPos: Long): Boolean = this@ClawhodWorker.keepsCarrierFree(packedPos)

        override fun minedElsewhere(packedPos: Long): Boolean = this@ClawhodWorker.minedElsewhere(packedPos)

        val refusal = FetchRefusal()

        override fun refuses(item: Item): Boolean =
            refusal.refuses(item, supplyEpochNow, heldBlock(), heldCount())

        override fun tool(): ItemStack = workSlot().let { if (it < 0) ItemStack.EMPTY else slots[it] }

        /** Build-job tool passes, as in mining. */
        val passes = ToolPasses()

        override fun takesCut(state: BlockState): Boolean {
            val tool = tool()
            if (tool.isEmpty) return true
            // A rest pass with no tool for the block leaves it to bare hands (the user's fallback).
            if (passes.restPass) return restCuts(tool, state)
            return passes.takes(tool, state)
        }

        /** True when this hand will cut [state] now or in a later pass of its tool. */
        fun willCut(state: BlockState): Boolean {
            val tool = tool()
            return !tool.isEmpty && (!passes.restPass || restCuts(tool, state))
        }

        override fun matchHolderTakes(packedPos: Long, state: BlockState): Boolean {
            for (peer in toolPeers) if (peer.matchToolCuts(packedPos, state)) return true
            return false
        }

        override fun toolHolderTakes(packedPos: Long, state: BlockState): Boolean {
            for (h in hands) if (h !== this && h.willCut(state)) return this@ClawhodWorker.reaches(packedPos)
            for (peer in toolPeers) if (peer.toolHandWillCut(packedPos, state)) return true
            return false
        }

        // One tool per Clawhod, in one hand: the user's rule.
        override fun mayFetchTool(): Boolean =
            tool().isEmpty && slots.any { it.isEmpty } && hands.none { it !== this && (!it.tool().isEmpty || it.fetchesTool()) }

        fun fetchesTool(): Boolean = stage == Stage.FETCH && fetchItem?.let(::isToolItem) == true



        /** Redstone mining: the block this hand mines next, its task for the punch, and its state when picked. */
        var mineTask: BuildTask? = null

        /** A relay link moves this hand: the job's picks leave it alone. */
        var relaying = false

        /** The inventory this hand holds open, or null. */
        var openAt: BlockPos? = null

        /** The loose item this hand flies to take; it is the hand's claim, so no other hand chases it. */
        var looseItem: ItemEntity? = null

        /** What an idle hand holds came from loose items, so it goes to a chest. */
        var looseLoad = false

        /** Slots that hold a tool taken loose: carried to a chest, never used (the user's rule). */
        private val carried = BooleanArray(HAND_SLOTS)

        fun setCarried(i: Int, on: Boolean) {
            carried[i] = on
        }

        /** Clears the marks of slots that no longer hold a tool, so a tool put there later is a working tool. */
        fun syncCarried() {
            val s = slots
            for (i in carried.indices) if (carried[i] && !isClawhodTool(s[i])) carried[i] = false
        }

        /** The slot of the working tool, or -1. */
        fun workSlot(): Int {
            val s = slots
            for (i in s.indices) if (isClawhodTool(s[i]) && !carried[i]) return i
            return -1
        }

        /** Slot [i] holds something to unload: an item, or a carried tool. */
        fun isCargo(i: Int): Boolean {
            val stack = slots[i]
            return !stack.isEmpty && (!isClawhodTool(stack) || carried[i])
        }

        fun hasCargo(): Boolean {
            for (i in 0 until HAND_SLOTS) if (isCargo(i)) return true
            return false
        }

        fun firstCargo(): ItemStack? {
            for (i in 0 until HAND_SLOTS) if (isCargo(i)) return slots[i]
            return null
        }

        override fun wearTool(level: ServerLevel, pos: BlockPos, state: BlockState): Boolean {
            val i = workSlot()
            if (i < 0) return false
            val broke = wearToolOnce(level, pos, state, slots[i])
            if (broke) slots[i] = ItemStack.EMPTY
            be.handsChanged()
            return broke
        }

        /** This hand already filled up in the current stock-up, and with what. */
        var stocked = false
        var stockedItem: Item? = null

        /** [movesSent] at this hand's last stock-up fetch, -1 once it took work; see [putsRemnantBack]. */
        var fetchMove = -1

        /** The stocked item this hand put back with no cell for it, and [movesSent] then: no stock-up at that stop gives it again. */
        var unusedStock: Item? = null
        var unusedStockMove = -1

        /** [fetchMove] or [lastWorkMove] of the stock [keepsForSupport] judged, its verdict, and whether it holds now. */
        var supportMove = -1
        var supportKeeps = false
        /** The tick [supportMove] was judged: with other carriers on the job, a hold on a still carrier ends after [HOLD_STILL_TICKS]. */
        var supportAt = 0L
        var supportHolding = false

        /** [movesSent] when this hand last took work. */
        var lastWorkMove = -1

        /** What the hand holds for a far cell, and the carrier move count when it began to hold it. */
        var holdBlock: Block? = null
        var holdCount = 0
        var holdMoves = 0

        /** The hand must put its blocks away and no supply was in reach: no hold for a far cell until it unloads. */
        var unloadDue = false

        /** The block item this hand last put away for a SWAP, the supply epoch then, and whether it placed since. */
        var swappedAway: Item? = null
        var swapEpoch = -1
        var placedSinceSwap = false

        /** The job's supply epoch when this hand began its rest pass. */
        var restEpoch = -1
    }

    /** Puts [stack] in the supplies in reach; returns what is left. */
    // The user's rule: like with like, so supplies that already hold the item come first.
    private fun depositInReach(job: BuildJob, stack: ItemStack): ItemStack {
        var rest = stack
        val actor = job.actor(level)
        for (pass in 0..1) {
            for (pos in job.supplies) {
                if (rest.isEmpty) return rest
                if (!level.isLoaded(pos) || !reaches(pos.asLong()) || !mayEdit(level, actor, pos)) continue
                val container = HopperBlockEntity.getContainerAt(level, pos) ?: continue
                if (pass == 0 && !container.holdsSame(rest)) continue
                rest = HopperBlockEntity.addItem(null, container, rest, null)
            }
        }
        return rest
    }

    companion object {
        private const val NBT_JOB = "EkJob"
        private const val NBT_CARRIED = "EkCarriedTools"
        private const val NO_TICK = Long.MIN_VALUE

        private const val NO_SHIP = Long.MIN_VALUE
        private const val TRIED_MAX = 8
        /** Carrier trips toward one far cell before the hands go on to later cells. */
        private const val FAR_TRIPS_MAX = 3
        private const val FAR_GIVEN_UP_MAX = 64
        /** Spots the carrier failed to reach stay skipped this long (about 30 s) from the failure, at most this many. */
        private const val FAILED_SPOTS = 16
        private const val FAILED_SPOT_TICKS = 600L
        private const val IDLE_RETRY_TICKS = 20L
        /** How long a zone with no far work leaves far cells anywhere open, before the zone counts again. */
        private const val ZONE_DRY_TICKS = 1200L
        /** How long the hands wait with only given-up far cells left before they try those again. */
        private const val FAR_RETRY_TICKS = 1200L
        /** Longest wait for a courier's next load before the carrier walks itself. */
        private const val COURIER_WAIT_TICKS = 1200L
        /** Brigade: the share of the reach between posts (slack for the spot pick), the most links, and the longest wait for a chain. */
        private const val BRIGADE_SPAN = 0.8
        private const val BRIGADE_MAX_LINKS = 4
        private const val BRIGADE_WAIT_TICKS = 1200L
        /** Two looks of the requester once all links stand. */
        private const val BRIGADE_STAND_GRACE = 2 * IDLE_RETRY_TICKS
        /** A brigade hand-over priced as this many walk blocks, for the strategy pick. */
        private const val BRIGADE_HOP_BLOCKS = 2.0
        /** Retries of a given-up far cell with no job progress before it logs CELL_UNREACHABLE. */
        private const val FAR_RETRY_MAX = 5
        private const val CELL_GIVE_UPS_MAX = 5
        /** No job progress this long (3 min) before a much given-up cell logs CELL_UNREACHABLE. */
        private const val CELL_STALL_TICKS = 3600L
        /** A reused walls-in flood or pocket answer is redone after this long anyway: ships and other jobs can change the world. */
        private const val FLOOD_REUSE_TICKS = 20L
        /** A route flood with walker bodies in it is redone after this long (ticks) even on an unchanged key. */
        private const val ROUTE_REUSE_TICKS = 5L
        private const val SHAPE_KEY_SPAN = 64
        /** Pocket memo: the most entries before it starts again, and its three values. */
        private const val POCKET_MEMO_MAX = 4096
        private const val POCKET_UNKNOWN: Byte = 0
        private const val POCKET_FREE: Byte = 1
        private const val POCKET_STRANDS: Byte = 2
        /** An idle hand looks again this often while the gem moves: each look has a new reach. */
        private const val MOVE_RETRY_TICKS = 5L
        private const val TOUR_PRIME = 31L
        private const val TOUR_CELL_BITS = 12
        private const val TOUR_CELL_MASK = (1 shl TOUR_CELL_BITS) - 1
        private const val TOUR_LEFT_MAX = 2
        private const val TOUR_LEFT_CAP = 4096
        /** The carrier moved this far (squared blocks) from where the plan began, by any order: the plan is old. */
        private const val TOUR_DRIFT_SQ = 4.0
        private const val EXITS_CHECK_TICKS = 100L
        private const val EXITS_BUDGET = 2048
        private const val EXITS_PAD = 2
        private const val HOLD_MOVES = 3
        /** Chests named in one HANDS_FULL line. */
        private const val CHEST_REFUSALS_SHOWN = 6
        /** The navigator's frame id for a walk in the world. */
        private const val NO_SHIP_FRAME = -1L
        /** A support hold on a carrier that makes no moves ends after this long (30 s) while other carriers share the job. */
        private const val HOLD_STILL_TICKS = 600L
        /** Carrier orders in a row with no task and no body move (within 1 block) before the live-lock fallback. */
        private const val LIVE_LOCK_ORDERS = 4
        private const val IDLE_STALL_TICKS = 600L
        private const val LIVE_LOCK_STILL_SQ = 1.0

        /** Blocks round the far cell whose open cells pick the second stock item: the hand reach. */
        private const val STOCK_NEAR = 8
        private const val MINE_RADIUS = 8
        /** A scaled mining radius stops at the same bound as the scaled spot rings. */
        private const val MINE_RADIUS_CAP = MINE_RADIUS * WORK_SPOT_MAX_RINGS / WORK_SPOT_RINGS
        private const val MINE_SCAN_PER_TICK = 256
        private const val LOOSE_SCAN_TICKS = 10L
        private const val LOOSE_MAX = 32
        /** Vanilla's pickup delay of a thrown item. */
        private const val LOOSE_FRESH_TICKS = 40
        private const val SHIMMER_COUNT = 2
        private const val SHIMMER_LIFT = 0.125
        private const val SHIMMER_SPREAD = 0.1
        private const val SHIMMER_SPEED = 0.3
        private const val FRAME_WORLD = 1
        private const val FRAME_SHIP = 2
        /** Chain links come from this far round the Clawhod that asks (blocks), at most this many. */
        private const val CHAIN_RANGE = 64.0
        private const val MAX_RELAY_NODES = 32
        private const val MAX_CHAIN_CHESTS = 16
        /** Vanilla's ChestLidController and shulker box open at 0.1 per tick: the lid is up after this many ticks. */
        private const val LID_OPEN_TICKS = 10L
        private const val NO_SIG = Long.MIN_VALUE
        private const val SIG_PRIME = 31L
        private const val MOVE_FAIL_CHECKS = 2
        /** Move checks (one per [IDLE_RETRY_TICKS]) with the carrier in place before its move counts as failed. */
        private const val MOVE_STILL_CHECKS = 8
        private const val MOVE_STILL_SQ = 0.05 * 0.05
        /** Longer than a fold hold, a route search or a slow climb past one block. */
        private const val MOVE_HOVER_CHECKS = 30
        private const val MOVE_HOVER_SQ = 2.0 * 2.0
        /** Walls-in floods per tick beyond the cached one, and the bases one flood may search. */
        private const val FLOODS_PER_TICK = 2
        private const val STRAND_CHECKS_PER_TICK = 4
        private const val STRAND_NEAR = 3
        /** Taken cells this near the feet join a pocket test; a farther one does not shape the pocket round the body. */
        private const val TAKEN_NEAR = 5
        /** Each hand's full batch (BuildJob MAX_BATCH 64); more than this and the test defers the cell. */
        private const val TAKEN_MAX = CLAWHOD_HANDS * 64
        private const val FLOOD_CAP = 1024
        private const val MEMO_FITS = 1
        private const val MEMO_NO_FIT = 2
        private const val ROOM_FLOODS = 2
        private const val SHARE_MIN = 8
        private const val UNLOAD_NOW_HELD = 64
        /** The route flood may go this far (blocks) past the walker and the outer spot ring, for a route round a wall. */
        private const val ROUTE_PAD = 2
        private const val NO_LAYER = Int.MIN_VALUE
        /** Two reaches: a cell further from the target than this never shares a spot with it. */
        private const val COVER_BOX = 16
        private const val WALK_WORK_PRIME = 31L
        /** A body block must fill a cell this deep (blocks) on every axis to block it: the plate rides 0.25 into
         *  the ground row, and a placed block there only nudges it. */
        private const val BODY_DIP = 0.3
        private const val PLACE_DIP = 0.1
        private const val PLACE_DIP_MOVING = -0.2
        private const val HALF = 0.5
        /** How far each way (blocks) a walled-in carrier looks for a floor out of the plan. */
        private const val TRAPPED_LOOK = 8
        /** The floor band round a cell's height follows the scaled reach, up to this many blocks each way. */
        private const val MAX_FLOOR_BAND = 24
        /** Two floors and one wall spot per spot column. */
        private const val SPOTS_PER_COLUMN = 4
        private val ALL_FACES: Array<Direction> = Direction.values()
        private val HORIZONTAL_FACES = arrayOf(Direction.NORTH, Direction.SOUTH, Direction.WEST, Direction.EAST)
        private val CEILING_FACE = Direction.UP.get3DDataValue()
        /** A scaled body layer may span at most this many cells on an axis; past it the room counts as blocked. */
        private const val MAX_BODY_SPAN = 32
        private const val SCALE_EPS = 1.0e-6
        /** Offset values per ring of [WORK_SPOT_OFFSETS]: eight floors, x and z each. */
        private const val WORK_SPOT_RING_VALUES = 16
        private const val BREAKER_IDS = 1 shl 20
        // Vanilla MultiPlayerGameMode.continueDestroyBlock hit sound.
        private const val HIT_VOLUME_DIVISOR = 8f
        private const val HIT_PITCH = 0.5f
        private val EMPTY_HAND: List<ItemStack> = List(HAND_SLOTS) { ItemStack.EMPTY }

        /** True when [tag] holds worker state: a client update tag does not. */
        fun hasState(tag: CompoundTag): Boolean = tag.hasUUID(NBT_JOB) || tag.contains(NBT_CARRIED)
    }
}
