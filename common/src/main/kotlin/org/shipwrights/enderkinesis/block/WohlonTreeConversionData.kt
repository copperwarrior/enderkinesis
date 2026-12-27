package org.shipwrights.enderkinesis.block

import it.unimi.dsi.fastutil.longs.Long2ObjectMap
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.LongArrayTag
import net.minecraft.nbt.NbtUtils
import net.minecraft.nbt.Tag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.saveddata.SavedData
import org.shipwrights.enderkinesis.registry.EKBlocks
import java.util.BitSet

private const val REJECTED_CAP = 8192

private fun BlockState.isWood(): Boolean = `is`(EKBlocks.WOGOR_LOG.get()) || `is`(EKBlocks.WOGOR_WOOD.get())

// Planners also return mud under the trunk and vanilla propagules; only the tree itself grows.
private fun BlockState.isGrowableExtra(): Boolean = `is`(EKBlocks.WOGOR_LEAVES.get()) || `is`(EKBlocks.WEJE_VINE.get())

/** Server thread only. */
class WohlonTreeConversionData : SavedData() {
    val jobs: MutableList<TreeConversionJob> = ArrayList()

    /** Logs of trees that failed the natural-tree test; not saved, so a restart tests them again. */
    val rejected = LongOpenHashSet()

    /** Allows one tree scan for each tick. */
    var lastScanTick = Long.MIN_VALUE

    /** The job whose chunks the spread loader holds; tickets are not saved, so neither is this. */
    var heldJob: TreeConversionJob? = null
    var heldRect: ChunkRect? = null

    fun reject(logs: LongArrayList) {
        if (rejected.size + logs.size > REJECTED_CAP) rejected.clear()
        rejected.addAll(logs)
    }

    override fun save(tag: CompoundTag): CompoundTag {
        val list = ListTag()
        for (job in jobs) list.add(job.save())
        tag.put("jobs", list)
        return tag
    }

    companion object {
        fun load(level: ServerLevel, tag: CompoundTag): WohlonTreeConversionData {
            val data = WohlonTreeConversionData()
            val list = tag.getList("jobs", Tag.TAG_COMPOUND.toInt())
            for (i in 0 until list.size) data.jobs.add(TreeConversionJob.load(level, list.getCompound(i)))
            return data
        }
    }
}

/**
 * One old tree that turns into a Wogor tree. [cells] (in growth order, the first [woodCount] are wood) grow as buds
 * that mature into [targets]; [oldLogs] (in [excessLogs] order) are the old logs the plan does not keep.
 * Old leaves decay as in vanilla.
 */
class TreeConversionJob(
    val cells: LongArray,
    val targets: Array<BlockState>,
    val woodCount: Int,
    val oldLogs: LongArray,
    val done: BitSet,
) {
    val minX: Int
    val minZ: Int
    val maxX: Int
    val maxZ: Int

    init {
        require(cells.size == targets.size) { "each cell needs a target" }
        require(woodCount in 0..cells.size) { "woodCount must be in 0..cells.size" }
        var x0 = Int.MAX_VALUE
        var z0 = Int.MAX_VALUE
        var x1 = Int.MIN_VALUE
        var z1 = Int.MIN_VALUE
        for (array in arrayOf(cells, oldLogs)) for (p in array) {
            x0 = minOf(x0, BlockPos.getX(p)); x1 = maxOf(x1, BlockPos.getX(p))
            z0 = minOf(z0, BlockPos.getZ(p)); z1 = maxOf(z1, BlockPos.getZ(p))
        }
        minX = x0; minZ = z0; maxX = x1; maxZ = z1
    }

    /** Cells where this job placed a bud that may still grow; the stuck check reads only these. */
    val buds = BitSet(cells.size)

    var cursor = 0
    var logCursor = 0
    var passPlaced = false
    var stalled = false
    var finished = false

    /** 0..1 part of the paced time that passed. */
    var progress = 0.0
    var growCredit = 0.0
    var rotCredit = 0.0

    /** True when the job box did not run scheduled ticks on the last tick. */
    var paused = false

    /** True while a hold of the box would generate chunks; not saved. */
    var genBlocked = false
    val clock = ConversionClock()
    private var lastSignature = 0

    // Each count only goes up while the job runs, so a sum that did not change means no change.
    private fun signature(): Int = rotSteps + done.cardinality()

    /** Counts one tick in which the job ran. */
    fun noteChanges() {
        val now = signature()
        clock.ran(now != lastSignature)
        lastSignature = now
    }

    // Scratch for the tick; server thread only.
    val pos = BlockPos.MutableBlockPos()
    val neighbour = BlockPos.MutableBlockPos()
    val scratch = BlockPos.MutableBlockPos()

    /** True when no wood cell waits; leaf cells grow only then. */
    val woodGrown: Boolean get() = done.nextClearBit(0) >= woodCount
    val rotDone: Boolean get() = logCursor >= oldLogs.size
    val rotWork: Int get() = oldLogs.size
    val rotSteps: Int get() = logCursor
    val work: Int get() = cells.size + rotWork

    fun covers(x: Int, z: Int): Boolean = x in minX..maxX && z in minZ..maxZ

    fun overlaps(o: TreeConversionJob): Boolean = minX <= o.maxX && o.minX <= maxX && minZ <= o.maxZ && o.minZ <= maxZ

    fun chunkRect(): ChunkRect = ChunkRect.ofBlocks(minX, minZ, maxX, maxZ)

    fun chunkSpan(): Int = maxOf((maxX shr 4) - (minX shr 4), (maxZ shr 4) - (minZ shr 4)) + 1

    fun save(): CompoundTag {
        val tag = CompoundTag()
        val palette = Object2IntOpenHashMap<BlockState>()
        palette.defaultReturnValue(-1)
        val paletteTag = ListTag()
        val indices = IntArray(targets.size)
        for (i in targets.indices) {
            var index = palette.getInt(targets[i])
            if (index < 0) {
                index = paletteTag.size
                palette.put(targets[i], index)
                paletteTag.add(NbtUtils.writeBlockState(targets[i]))
            }
            indices[i] = index
        }
        tag.put("cells", LongArrayTag(cells))
        tag.put("palette", paletteTag)
        tag.putIntArray("targets", indices)
        tag.putInt("woodCount", woodCount)
        tag.put("oldLogs", LongArrayTag(oldLogs))
        tag.put("done", LongArrayTag(done.toLongArray()))
        tag.put("buds", LongArrayTag(buds.toLongArray()))
        tag.putIntArray("cursors", intArrayOf(cursor, logCursor))
        tag.putDouble("progress", progress)
        tag.putDouble("growCredit", growCredit)
        tag.putDouble("rotCredit", rotCredit)
        tag.putLongArray("ticks", longArrayOf(clock.age, clock.idle))
        return tag
    }

    companion object {
        /** Null when the plan holds no wood or more than [maxCells] cells. */
        fun create(plan: Long2ObjectMap<BlockState>, origin: Long, scan: TreeScan, maxCells: Int): TreeConversionJob? {
            val keys = LongArrayList()
            for (e in plan.long2ObjectEntrySet()) if (e.value.isWood() || e.value.isGrowableExtra()) keys.add(e.longKey)
            if (keys.isEmpty() || keys.size > maxCells) return null
            val raw = keys.toLongArray()
            val wood = BooleanArray(raw.size) { plan.get(raw[it]).isWood() }
            val woodCount = wood.count { it }
            if (woodCount == 0) return null
            val order = growthOrder(raw, origin, wood)
            val cells = LongArray(order.size) { raw[order[it]] }
            val targets = Array(cells.size) { plan.get(cells[it]) }
            // A vine cannot grow from an old log, so an old log on a vine cell is excess wood too.
            val kept = LongOpenHashSet()
            for (i in cells.indices) if (!targets[i].`is`(EKBlocks.WEJE_VINE.get())) kept.add(cells[i])
            val oldLogs = excessLogs(scan.logs.toLongArray(), kept, BlockPos.getX(origin), BlockPos.getZ(origin))
            return TreeConversionJob(cells, targets, woodCount, oldLogs, BitSet(cells.size))
        }

        fun load(level: ServerLevel, tag: CompoundTag): TreeConversionJob {
            val blocks = level.registryAccess().lookupOrThrow(Registries.BLOCK)
            val paletteTag = tag.getList("palette", Tag.TAG_COMPOUND.toInt())
            val palette = Array(paletteTag.size) { NbtUtils.readBlockState(blocks, paletteTag.getCompound(it)) }
            val indices = tag.getIntArray("targets")
            val job = TreeConversionJob(
                cells = tag.getLongArray("cells"),
                targets = Array(indices.size) { palette[indices[it]] },
                woodCount = tag.getInt("woodCount"),
                oldLogs = tag.getLongArray("oldLogs"),
                done = BitSet.valueOf(tag.getLongArray("done")),
            )
            val cursors = tag.getIntArray("cursors")
            job.buds.or(BitSet.valueOf(tag.getLongArray("buds")))
            job.cursor = cursors[0]
            job.logCursor = cursors[1]
            job.progress = tag.getDouble("progress")
            job.growCredit = tag.getDouble("growCredit")
            job.rotCredit = tag.getDouble("rotCredit")
            val ticks = tag.getLongArray("ticks")
            job.clock.restore(ticks[0], ticks[1])
            job.lastSignature = job.signature()
            return job
        }
    }
}
