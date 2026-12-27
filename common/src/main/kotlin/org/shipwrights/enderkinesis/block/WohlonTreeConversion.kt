package org.shipwrights.enderkinesis.block

import com.mojang.logging.LogUtils
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.TicketType
import net.minecraft.tags.FluidTags
import net.minecraft.tags.TagKey
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.LeavesBlock
import net.minecraft.world.level.block.state.BlockState
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.worldgen.planWogorTree
import org.valkyrienskies.mod.common.isBlockInShipyard
import kotlin.math.abs
import kotlin.math.max

private val NATURAL_LOGS: TagKey<Block> =
    TagKey.create(Registries.BLOCK, ResourceLocation("enderkinesis", "wohlon_tree_logs"))
private val DISQUALIFIERS: TagKey<Block> =
    TagKey.create(Registries.BLOCK, ResourceLocation("enderkinesis", "wohlon_tree_disqualifiers"))

private const val DATA_NAME = "enderkinesis_wohlon_tree_conversions"
private const val MAX_ACTIVE_JOBS = 4
private const val CHANGES_PER_TICK = 12
private const val PLAN_VISITS_PER_JOB = 64
private const val MAX_PLAN_CELLS = 4096
private const val MAX_JOB_CHUNK_SPAN = 4

// Each gate check reads up to 784 chunk statuses, so paused jobs are checked on a slow beat.
private const val JOB_GATE_INTERVAL_TICKS = 20L
private const val JOB_GATE_CHECKS = 2

/** Blocks around the tree origin that must be loaded to plan; WogorTreeBuilder would load a missing chunk. */
internal const val PLAN_LOADED_RADIUS = 32
private const val MAX_SITE_DEPTH = 4
private const val BANK_MIN = 2
private const val BANK_MAX = 4
private const val FINISHED = -1
private val DIRECTIONS: Array<Direction> = Direction.values()
private val LOG = LogUtils.getLogger()

private val JOB_HOLD_TICKET: TicketType<ChunkPos> = TicketType.create(
    "enderkinesis_wohlon_tree", Comparator.comparingLong(ChunkPos::toLong),
)

fun BlockState.isNaturalTreeLog(): Boolean = `is`(NATURAL_LOGS)

private fun ServerLevel.treeConversions(): WohlonTreeConversionData = dataStorage.computeIfAbsent(
    { tag -> WohlonTreeConversionData.load(this, tag) },
    { WohlonTreeConversionData() },
    DATA_NAME,
)

/** Starts a conversion when the log at [packed] belongs to a natural tree. Returns true when a job started. */
fun ServerLevel.offerWohlonTree(packed: Long): Boolean {
    val data = treeConversions()
    val x = BlockPos.getX(packed)
    val z = BlockPos.getZ(packed)
    if (data.jobs.size >= MAX_ACTIVE_JOBS || data.lastScanTick == gameTime || data.rejected.contains(packed)) return false
    if (data.jobs.any { it.covers(x, z) }) return false
    // The spreader also runs past simulation distance; a job starts only in a ticking chunk, or jobs queue for holds.
    if (!runsScheduledTicks(ChunkPos.asLong(x shr 4, z shr 4))) return false
    data.lastScanTick = gameTime
    if (isBlockInShipyard(x, BlockPos.getY(packed), z)) return false
    val scan = scanTree(LevelTreeCells(this), packed)
    if (scan.verdict == TreeVerdict.UNLOADED) return false
    if (scan.verdict != TreeVerdict.NATURAL || inStructure(scan.logs)) {
        data.reject(scan.logs)
        return false
    }
    val size = measureTree(scan.logs, scan.leaves)
    val r = PLAN_LOADED_RADIUS
    if (!chunksLoaded(size.originX - r, size.originZ - r, size.originX + r, size.originZ + r, ticking = false)) return false
    val job = planConversion(scan, size)
    if (job == null) {
        data.reject(scan.logs)
        return false
    }
    if (data.jobs.any { it.overlaps(job) }) return false
    // A box that does not tick yet is fine: the job pauses and the spread loader holds its chunks.
    if (!chunksLoaded(job.minX, job.minZ, job.maxX, job.maxZ, ticking = false)) return false
    data.jobs.add(job)
    data.setDirty()
    return true
}

private class LevelTreeCells(private val level: ServerLevel) : TreeCellReader {
    private val pos = BlockPos.MutableBlockPos()

    private fun stateAt(x: Int, y: Int, z: Int): BlockState? {
        if (level.isOutsideBuildHeight(y)) return Blocks.AIR.defaultBlockState()
        val chunk = level.chunkSource.getChunkNow(x shr 4, z shr 4) ?: return null
        return chunk.getBlockState(pos.set(x, y, z))
    }

    override fun cell(x: Int, y: Int, z: Int): TreeCell {
        val state = stateAt(x, y, z) ?: return TreeCell.UNLOADED
        return when {
            state.isNaturalTreeLog() -> TreeCell.LOG
            state.`is`(DISQUALIFIERS) -> TreeCell.BUILT
            state.block is LeavesBlock -> leafCell(state)
            state.isFaceSturdy(level, pos, Direction.UP) -> TreeCell.SOIL
            else -> TreeCell.OTHER
        }
    }

    private fun leafCell(state: BlockState): TreeCell = when {
        state.`is`(EKBlocks.WOGOR_LEAVES.get()) -> TreeCell.OTHER
        !state.hasProperty(LeavesBlock.PERSISTENT) || !state.hasProperty(LeavesBlock.DISTANCE) -> TreeCell.OTHER
        state.getValue(LeavesBlock.PERSISTENT) -> TreeCell.PERSISTENT_LEAF
        else -> TreeCell.NATURAL_LEAF
    }

    override fun leafDistance(x: Int, y: Int, z: Int): Int =
        stateAt(x, y, z)?.takeIf { it.hasProperty(LeavesBlock.DISTANCE) }?.getValue(LeavesBlock.DISTANCE) ?: Int.MAX_VALUE
}

/** True when a structure piece holds the lowest or the highest log. */
private fun ServerLevel.inStructure(logs: LongArrayList): Boolean {
    var low = logs.getLong(0)
    var high = low
    for (i in 1 until logs.size) {
        val p = logs.getLong(i)
        if (BlockPos.getY(p) < BlockPos.getY(low)) low = p
        if (BlockPos.getY(p) > BlockPos.getY(high)) high = p
    }
    return pieceAt(BlockPos.of(low)) || pieceAt(BlockPos.of(high))
}

private fun ServerLevel.pieceAt(pos: BlockPos): Boolean {
    val chunk = chunkSource.getChunkNow(pos.x shr 4, pos.z shr 4) ?: return false
    val references = chunk.allReferences
    if (references.isEmpty()) return false
    val manager = structureManager()
    return references.keys.any { manager.getStructureWithPieceAt(pos, it).isValid }
}

private fun ServerLevel.chunksLoaded(minX: Int, minZ: Int, maxX: Int, maxZ: Int, ticking: Boolean): Boolean {
    for (cx in (minX shr 4)..(maxX shr 4)) for (cz in (minZ shr 4)..(maxZ shr 4)) {
        if (chunkSource.getChunkNow(cx, cz) == null) return false
        if (ticking && !runsScheduledTicks(ChunkPos.asLong(cx, cz))) return false
    }
    return true
}

// Vanilla runs scheduled block ticks only here, and the buds of a job mature by scheduled ticks.
private fun ServerLevel.runsScheduledTicks(chunk: Long): Boolean = areEntitiesLoaded(chunk) && chunkSource.isPositionTicking(chunk)

private fun ServerLevel.measureSite(size: TreeSize): TreeSite {
    val pos = BlockPos.MutableBlockPos()
    var depth = 0
    for (dir in Direction.Plane.HORIZONTAL) {
        var d = 0
        while (d < MAX_SITE_DEPTH && water(pos.set(size.originX + dir.stepX, size.originY + d, size.originZ + dir.stepZ))) d++
        depth = max(depth, d)
    }
    if (depth > 0) return TreeSite(depth, waterNear = false)
    for (dx in -BANK_MAX..BANK_MAX) for (dz in -BANK_MAX..BANK_MAX) {
        if (max(abs(dx), abs(dz)) < BANK_MIN) continue
        for (dy in -1..0) {
            if (water(pos.set(size.originX + dx, size.originY + dy, size.originZ + dz))) return TreeSite(0, waterNear = true)
        }
    }
    return TreeSite(0, waterNear = false)
}

private fun ServerLevel.water(pos: BlockPos): Boolean = getFluidState(pos).`is`(FluidTags.WATER)

private fun ServerLevel.planConversion(scan: TreeScan, size: TreeSize): TreeConversionJob? {
    val site = measureSite(size)
    val origin = BlockPos(size.originX, size.originY, size.originZ)
    val clear = LongOpenHashSet(scan.logs).apply { addAll(scan.leaves) }
    val seed = random.nextLong()
    val pick = pickWogorTree(size, site, random.nextInt(100))
    val plan = planWogorTree(pick.feature, origin, clear, size.keptHeading(), seed)
        ?: planWogorTree(fallbackPick(site).feature, origin, clear, null, seed)
        ?: return null
    return TreeConversionJob.create(plan, origin.asLong(), scan, MAX_PLAN_CELLS)
        ?.takeIf { it.chunkSpan() <= MAX_JOB_CHUNK_SPAN }
}

/**
 * Runs the conversions of this level. Each job is paced to its own size and [speed] (`wohlonSpreadSpeed`);
 * [CHANGES_PER_TICK] is a ceiling shared between the jobs, a different job first each tick.
 * [mayHold] is true when the spread loader has a free slot for the chunks of a paused job.
 */
fun ServerLevel.tickWohlonTreeConversions(speed: Int, mayHold: Boolean, gate: HoldGenGate) {
    val data = treeConversions()
    val jobs = data.jobs
    if (jobs.isEmpty()) {
        releaseJobHold(data)
        return
    }
    var budget = CHANGES_PER_TICK
    val start = Math.floorMod(gameTime, jobs.size.toLong()).toInt()
    var anyFinished = false
    for (k in jobs.indices) {
        val job = jobs[(start + k) % jobs.size]
        job.paused = !chunksLoaded(job.minX, job.minZ, job.maxX, job.maxZ, ticking = true)
        job.genBlocked = job.genBlocked && job.paused
        // A job that no hold can reach without generation waits like a held job, so it ends UNREACHABLE.
        if (job.paused) job.clock.paused(held = job === data.heldJob || job.genBlocked)
        val used = when {
            expired(data, job, speed) -> FINISHED
            job.paused -> 0
            else -> tickJob(job, budget, speed)
        }
        if (used == FINISHED) {
            job.finished = true
            anyFinished = true
        } else {
            budget -= used
        }
    }
    if (anyFinished) jobs.removeIf { it.finished }
    updateJobHold(data, mayHold, gate)
    data.setDirty()
}

/** True when an active job's box holds the column; the global conversion leaves those blocks to the job. */
fun ServerLevel.inWohlonTreeJob(x: Int, z: Int): Boolean {
    val jobs = treeConversions().jobs
    for (i in jobs.indices) if (jobs[i].covers(x, z)) return true
    return false
}

/** Slots of the spread loader that the tree jobs use or wait for; a paused job keeps one free for its hold. */
fun ServerLevel.treeJobHoldSlots(): Int {
    val data = treeConversions()
    return if (data.heldJob != null || data.jobs.any { it.paused }) 1 else 0
}

/**
 * One paused job at a time gets its whole box held, until it finishes or expires; the clocks bound both.
 * A box that the hold cannot reach without generation is not held ([HoldGenGate]).
 */
private fun ServerLevel.updateJobHold(data: WohlonTreeConversionData, mayHold: Boolean, gate: HoldGenGate) {
    val held = data.heldJob
    if (held != null && !held.finished) return
    releaseJobHold(data)
    val jobs = data.jobs
    if (!mayHold || jobs.isEmpty() || gameTime % JOB_GATE_INTERVAL_TICKS != 0L) return
    val start = Math.floorMod(gameTime / JOB_GATE_INTERVAL_TICKS, jobs.size.toLong()).toInt()
    var checks = 0
    for (k in jobs.indices) {
        val job = jobs[(start + k) % jobs.size]
        if (!job.paused) continue
        if (checks++ >= JOB_GATE_CHECKS) return
        val rect = job.chunkRect()
        when (gate.check(rect)) {
            HoldGenVerdict.PASS -> {
                job.genBlocked = false
                holdChunks(JOB_HOLD_TICKET, rect, ChunkPos(rect.minX, rect.minZ), hold = true)
                data.heldJob = job
                data.heldRect = rect
                return
            }
            HoldGenVerdict.FAIL -> job.genBlocked = true
            HoldGenVerdict.WAIT -> Unit
        }
    }
}

private fun ServerLevel.releaseJobHold(data: WohlonTreeConversionData) {
    val rect = data.heldRect ?: return
    holdChunks(JOB_HOLD_TICKET, rect, ChunkPos(rect.minX, rect.minZ), hold = false)
    data.heldJob = null
    data.heldRect = null
}

/** A job that stops advancing ends here; its buds and Wogor blocks stay, and the old tree is left as it is. */
private fun ServerLevel.expired(data: WohlonTreeConversionData, job: TreeConversionJob, speed: Int): Boolean {
    val reason = conversionExpiry(job.clock, job.work, speed) ?: return false
    val origin = BlockPos.of(job.cells[0])
    LOG.info("Wohlon tree conversion at {} ended early: {}", origin.toShortString(), reason)
    // Without this the same old tree starts a new job at once and stops again.
    data.reject(LongArrayList.wrap(job.oldLogs))
    data.reject(LongArrayList.wrap(job.cells))
    return true
}

/** Returns the visible cell changes used, or [FINISHED]. The caller checks that the job box ticks. */
private fun ServerLevel.tickJob(job: TreeConversionJob, budget: Int, speed: Int): Int {
    val step = conversionProgressPerTick(job.work, speed)
    job.progress = minOf(1.0, job.progress + step)
    var used = growPaced(job, budget, step)
    // Until the wood is grown, each new wood bud moves one old log; the rot then takes the excess.
    if (job.woodGrown || job.stalled) {
        used += rotPaced(job, budget - used, step)
    }
    job.noteChanges()
    val complete = job.done.cardinality() == job.cells.size && job.rotDone
    return if (complete) FINISHED else used
}

private fun ServerLevel.growPaced(job: TreeConversionJob, budget: Int, step: Double): Int {
    val total = job.cells.size
    val grown = job.done.cardinality()
    if (grown >= total) return 0
    val rate = total * step
    job.growCredit = paceCredit(job.growCredit, rate, behind = grown < job.progress * total - 1)
    val allowed = minOf(job.growCredit.toInt(), budget)
    val used = if (allowed > 0) growCells(job, allowed) else 0
    job.growCredit = spentCredit(job.growCredit, used, rate)
    return used
}

/** Paced in cursor steps toward [ROT_END] of the time; it catches up after the wood stage. */
private fun ServerLevel.rotPaced(job: TreeConversionJob, budget: Int, step: Double): Int {
    if (job.rotDone) return 0
    val total = job.rotWork
    val rate = total * step / ROT_END
    val before = job.rotSteps
    val target = minOf(1.0, job.progress / ROT_END) * total
    job.rotCredit = paceCredit(job.rotCredit, rate, behind = before < target - 1)
    val allowed = job.rotCredit.toInt()
    val used = if (allowed > 0 && budget > 0) rotOldTree(job, budget, allowed) else 0
    job.rotCredit = spentCredit(job.rotCredit, job.rotSteps - before, rate)
    return used
}

/** MOVED: a wood bud on a cell that held no old log, so one excess old log goes with it. */
private enum class CellResult { PLACED, MOVED, WAIT, DROPPED }

private fun ServerLevel.growCells(job: TreeConversionJob, budget: Int): Int {
    // Logs first: the leaf cells after the wood wait until all wood grew or dropped.
    val size = if (job.woodGrown) job.cells.size else job.woodCount
    var used = 0
    var visits = 0
    var i = job.done.nextClearBit(job.cursor)
    while (used < budget && visits < PLAN_VISITS_PER_JOB) {
        if (i >= size) {
            // One pass end per tick bounds the stuck check below.
            endPass(job)
            i = 0
            break
        }
        visits++
        when (val result = growCell(job, i)) {
            CellResult.PLACED, CellResult.MOVED -> {
                job.done.set(i)
                job.passPlaced = true
                used++
                if (result == CellResult.MOVED) used += rotOldTree(job, 1, job.rotWork - job.rotSteps)
            }
            CellResult.DROPPED -> job.done.set(i)
            CellResult.WAIT -> Unit
        }
        i = job.done.nextClearBit(i + 1)
    }
    job.cursor = i
    return used
}

/** A pass that placed nothing, with the old tree gone and no bud of this tree still growing, can never place more. */
private fun ServerLevel.endPass(job: TreeConversionJob) {
    if (!job.passPlaced) {
        // No more sprouts can grow on the old tree as it stands, so let it rot.
        job.stalled = true
        val idle = !hasGrowingBud(job)
        // Wood that can never grow must not hold back the leaves.
        if (idle && !job.woodGrown) job.done.set(0, job.woodCount)
        if (idle && job.rotDone) job.done.set(0, job.cells.size)
    }
    job.passPlaced = false
}

private fun ServerLevel.hasGrowingBud(job: TreeConversionJob): Boolean {
    val pos = job.pos
    val buds = job.buds
    var i = buds.nextSetBit(0)
    while (i >= 0) {
        if (getBlockState(pos.set(job.cells[i])).block is WogorBudBlock) return true
        // Matured or broken; the job sets the bit again if it places a new bud here.
        buds.clear(i)
        i = buds.nextSetBit(i + 1)
    }
    return false
}

private fun ServerLevel.growCell(job: TreeConversionJob, i: Int): CellResult {
    val pos = job.pos.set(job.cells[i])
    val target = job.targets[i]
    val existing = getBlockState(pos)
    val oldLog = existing.isNaturalTreeLog()
    val soft = existing.isAir || existing.canBeReplaced()
    val leafCell = existing.block is LeavesBlock
    if (!soft && !oldLog && !leafCell) return CellResult.DROPPED
    if (target.`is`(EKBlocks.WEJE_VINE.get())) {
        // The old log here is excess wood; the rot takes it.
        if (oldLog) return CellResult.WAIT
        if (!target.canSurvive(this, pos) || !existing.isAir && holdsLoneBud(job, pos)) return CellResult.WAIT
        return if (setBlock(pos, target, Block.UPDATE_ALL)) CellResult.PLACED else CellResult.WAIT
    }
    val leaf = target.`is`(EKBlocks.WOGOR_LEAVES.get())
    if (WogorBudBlock.supportMask(this, pos, job.scratch, leaf) == 0) return CellResult.WAIT
    if (!existing.isAir && holdsLoneBud(job, pos)) return CellResult.WAIT
    val bud = if (leaf) EKBlocks.WOGOR_LEAF_BUD.get() else EKBlocks.WOGOR_BUD.get()
    if (!setBlock(pos, WogorBudBlock.newBud(this, pos, bud), Block.UPDATE_ALL)) return CellResult.WAIT
    job.buds.set(i)
    // A leaf bud matures into persistent leaves by itself; a wood bud needs the planned axis or bark.
    if (!leaf) WogorBudTargetData.put(this, pos.immutable(), target)
    return if (movesOldLog(wood = !leaf, replacedOldLog = oldLog)) CellResult.MOVED else CellResult.PLACED
}

/** True when a neighbouring bud has [pos] as its only support. */
private fun ServerLevel.holdsLoneBud(job: TreeConversionJob, pos: BlockPos): Boolean {
    val n = job.neighbour
    for (dir in DIRECTIONS) {
        n.setWithOffset(pos, dir)
        val block = getBlockState(n).block as? WogorBudBlock ?: continue
        if (WogorBudBlock.supportMask(this, n, job.scratch, block.leaf) == 1 shl dir.opposite.ordinal) return true
    }
    return false
}

/** Old logs go in [excessLogs] order; their old leaves then decay as in vanilla. Waits while a bud still hangs on the next cell. */
private fun ServerLevel.rotOldTree(job: TreeConversionJob, budget: Int, steps: Int): Int {
    val pos = job.pos
    val end = job.rotSteps + steps
    var used = 0
    while (used < budget && job.rotSteps < end && !job.rotDone) {
        if (getBlockState(pos.set(job.oldLogs[job.logCursor])).isNaturalTreeLog()) {
            if (holdsLoneBud(job, pos)) break
            if (destroyBlock(pos, false)) used++
        }
        job.logCursor++
    }
    return used
}
