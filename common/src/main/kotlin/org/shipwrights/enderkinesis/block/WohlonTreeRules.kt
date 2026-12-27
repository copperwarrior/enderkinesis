package org.shipwrights.enderkinesis.block

import it.unimi.dsi.fastutil.ints.IntArrayFIFOQueue
import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.LongArrayFIFOQueue
import it.unimi.dsi.fastutil.longs.LongArrayList
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import it.unimi.dsi.fastutil.longs.LongSet
import net.minecraft.core.BlockPos
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

enum class TreeCell { LOG, NATURAL_LEAF, PERSISTENT_LEAF, BUILT, SOIL, OTHER, UNLOADED }

interface TreeCellReader {
    fun cell(x: Int, y: Int, z: Int): TreeCell

    /** Read only for [TreeCell.NATURAL_LEAF] cells. */
    fun leafDistance(x: Int, y: Int, z: Int): Int
}

enum class TreeVerdict { NATURAL, TOO_BIG, BARE, BUILT, ROOTLESS, UNLOADED }

class TreeScan(val verdict: TreeVerdict, val logs: LongArrayList, val leaves: LongArrayList)

const val MAX_TREE_LOGS = 256
const val MAX_TREE_LEAVES = 1024
const val MIN_CANOPY_LEAVES = 8
private const val MAX_LEAF_DISTANCE = 6

private val FACES = arrayOf(
    intArrayOf(1, 0, 0), intArrayOf(-1, 0, 0), intArrayOf(0, 1, 0),
    intArrayOf(0, -1, 0), intArrayOf(0, 0, 1), intArrayOf(0, 0, -1),
)

// Acacia and fancy oak branches join their trunks only at edges and corners.
private val AROUND: Array<IntArray> = buildList {
    for (dx in -1..1) for (dy in -1..1) for (dz in -1..1) if (dx != 0 || dy != 0 || dz != 0) add(intArrayOf(dx, dy, dz))
}.toTypedArray()

/**
 * Classifies the log cluster that holds [start]. A natural tree is a rooted cluster of at most [MAX_TREE_LOGS]
 * logs that holds at least [MIN_CANOPY_LEAVES] natural leaves, with no built block on a face of a log or leaf.
 * A leaf belongs to this tree only when its DISTANCE equals its leaf-path depth from these logs, so the
 * canopy of a nearer neighbour tree stays out.
 */
fun scanTree(reader: TreeCellReader, start: Long): TreeScan {
    val logs = LongArrayList()
    val leaves = LongArrayList()
    fun result(verdict: TreeVerdict) = TreeScan(verdict, logs, leaves)

    val logSet = LongOpenHashSet()
    val queue = LongArrayFIFOQueue()
    logSet.add(start)
    queue.enqueue(start)
    var rooted = false
    while (!queue.isEmpty) {
        val p = queue.dequeueLong()
        logs.add(p)
        if (logs.size > MAX_TREE_LOGS) return result(TreeVerdict.TOO_BIG)
        val x = BlockPos.getX(p)
        val y = BlockPos.getY(p)
        val z = BlockPos.getZ(p)
        for (d in AROUND) {
            val nx = x + d[0]
            val ny = y + d[1]
            val nz = z + d[2]
            val face = (if (d[0] != 0) 1 else 0) + (if (d[1] != 0) 1 else 0) + (if (d[2] != 0) 1 else 0) == 1
            when (reader.cell(nx, ny, nz)) {
                TreeCell.UNLOADED -> return result(TreeVerdict.UNLOADED)
                TreeCell.LOG -> {
                    val n = BlockPos.asLong(nx, ny, nz)
                    if (logSet.add(n)) queue.enqueue(n)
                }
                TreeCell.BUILT -> if (face) return result(TreeVerdict.BUILT)
                TreeCell.SOIL -> if (d[0] == 0 && d[1] == -1 && d[2] == 0) rooted = true
                else -> Unit
            }
        }
    }
    if (!rooted) return result(TreeVerdict.ROOTLESS)
    val built = scanCanopy(reader, logs, logSet, leaves)
    return when {
        built == TreeCell.UNLOADED -> result(TreeVerdict.UNLOADED)
        built == TreeCell.BUILT -> result(TreeVerdict.BUILT)
        leaves.size < MIN_CANOPY_LEAVES -> result(TreeVerdict.BARE)
        else -> result(TreeVerdict.NATURAL)
    }
}

/** Fills [leaves] layer by layer; returns BUILT or UNLOADED when the canopy meets one, else OTHER. */
private fun scanCanopy(reader: TreeCellReader, logs: LongArrayList, logSet: LongOpenHashSet, leaves: LongArrayList): TreeCell {
    val seen = LongOpenHashSet()
    var layer = LongArrayList(logs)
    // The extra pass past the last DISTANCE only looks for built blocks on the outer leaves.
    for (depth in 1..MAX_LEAF_DISTANCE + 1) {
        val next = LongArrayList()
        for (i in 0 until layer.size) {
            val p = layer.getLong(i)
            val x = BlockPos.getX(p)
            val y = BlockPos.getY(p)
            val z = BlockPos.getZ(p)
            for (d in FACES) {
                val nx = x + d[0]
                val ny = y + d[1]
                val nz = z + d[2]
                val n = BlockPos.asLong(nx, ny, nz)
                if (logSet.contains(n) || seen.contains(n)) continue
                when (reader.cell(nx, ny, nz)) {
                    TreeCell.UNLOADED -> return TreeCell.UNLOADED
                    TreeCell.BUILT -> return TreeCell.BUILT
                    TreeCell.NATURAL_LEAF -> if (depth <= MAX_LEAF_DISTANCE && leaves.size < MAX_TREE_LEAVES &&
                        reader.leafDistance(nx, ny, nz) == depth
                    ) {
                        seen.add(n)
                        leaves.add(n)
                        next.add(n)
                    }
                    else -> Unit
                }
            }
        }
        if (next.isEmpty()) break
        layer = next
    }
    return TreeCell.OTHER
}

/**
 * [originX]/[originZ]: the base log nearest the trunk centre. Lean: top-layer centre minus base-layer centre.
 * [crownBase]: lowest leaf above the base log; [crownDepth]: leaf layers. A bare tree has crownBase = height, depth 0.
 */
class TreeSize(
    val originX: Int, val originY: Int, val originZ: Int,
    val height: Int, val footprint: Int, val spread: Int,
    val leanX: Double, val leanZ: Double,
    val crownBase: Int, val crownDepth: Int,
) {
    val lean: Double get() = hypot(leanX, leanZ)
    val leanHeading: Double get() = atan2(leanZ, leanX)
}

fun measureTree(logs: LongArrayList, leaves: LongArrayList): TreeSize {
    require(logs.isNotEmpty()) { "a tree needs logs" }
    var minY = Int.MAX_VALUE
    var maxY = Int.MIN_VALUE
    for (i in 0 until logs.size) {
        val y = BlockPos.getY(logs.getLong(i))
        if (y < minY) minY = y
        if (y > maxY) maxY = y
    }
    var baseX = 0.0; var baseZ = 0.0; var footprint = 0
    var topX = 0.0; var topZ = 0.0; var tops = 0
    for (i in 0 until logs.size) {
        val p = logs.getLong(i)
        val y = BlockPos.getY(p)
        if (y == minY) { baseX += BlockPos.getX(p); baseZ += BlockPos.getZ(p); footprint++ }
        if (y == maxY) { topX += BlockPos.getX(p); topZ += BlockPos.getZ(p); tops++ }
    }
    baseX /= footprint; baseZ /= footprint; topX /= tops; topZ /= tops
    var origin = logs.getLong(0)
    var best = Double.MAX_VALUE
    for (i in 0 until logs.size) {
        val p = logs.getLong(i)
        if (BlockPos.getY(p) != minY) continue
        val d = hypot(BlockPos.getX(p) - baseX, BlockPos.getZ(p) - baseZ)
        if (d < best) { best = d; origin = p }
    }
    var spread = 0.0
    var leafMinY = Int.MAX_VALUE
    var leafMaxY = Int.MIN_VALUE
    for (i in 0 until leaves.size) {
        val p = leaves.getLong(i)
        val d = hypot(BlockPos.getX(p) - baseX, BlockPos.getZ(p) - baseZ)
        if (d > spread) spread = d
        leafMinY = minOf(leafMinY, BlockPos.getY(p))
        leafMaxY = maxOf(leafMaxY, BlockPos.getY(p))
    }
    val height = maxY - minY + 1
    val bare = leaves.isEmpty()
    return TreeSize(
        BlockPos.getX(origin), minY, BlockPos.getZ(origin),
        height = height, footprint = footprint, spread = spread.roundToInt(),
        leanX = topX - baseX, leanZ = topZ - baseZ,
        crownBase = if (bare) height else maxOf(0, leafMinY - minY),
        crownDepth = if (bare) 0 else leafMaxY - leafMinY + 1,
    )
}

/** The crown classes that choose between the Wogor picks a site allows. */
enum class CrownShape { SPREADING, NARROW, ROUND }

private const val SPREAD_WIDE = 4
private const val NARROW_HEIGHT_PER_SPREAD = 2
private const val NARROW_CROWN_BASE_PARTS = 3

/**
 * SPREADING: a wide crown that is at least half as wide as the tree is tall and no deeper than its radius (cherry, acacia).
 * NARROW: a tall, thin crown that starts in the lower third of the trunk (spruce).
 */
fun TreeSize.crownShape(): CrownShape = when {
    spread >= SPREAD_WIDE && spread * 2 >= height && crownDepth <= spread -> CrownShape.SPREADING
    spread * NARROW_HEIGHT_PER_SPREAD <= height && crownBase * NARROW_CROWN_BASE_PARTS <= height -> CrownShape.NARROW
    else -> CrownShape.ROUND
}

/** [feature]: the path of the enderkinesis configured feature that worldgen places for this pick. */
enum class WogorPick(val feature: String) {
    SWAMP_OAK("wogor_swamp"),
    BALD_CYPRESS("wogor_bald_cypress"),
    LIGHT_LEANER("wogor_leaner"),
    KNOB_WILLOW("wogor_knob_willow"),
    KNEE_CYPRESS("wogor_knee_cypress"),
    TIERED_WEEPER("wogor_tiered_weeper"),
    MANGROVE("wogor_mangrove"),
    TALL_MANGROVE("wogor_tall_mangrove"),
    BANK_WEEPER("wogor_bank_weeper"),
}

/** [waterDepth]: water blocks stacked beside the trunk base. [waterNear]: water 2-4 blocks from the trunk. */
class TreeSite(val waterDepth: Int, val waterNear: Boolean)

const val BIG_TREE_HEIGHT = 11
const val SMALL_TREE_HEIGHT = 5
private const val TIERED_MIN_HEIGHT = 9
private const val BIG_SPREAD = 6
private const val BIG_SPREAD_HEIGHT = 9
private const val LEAN_MIN = 2.0
// The worldgen shares: tall mangrove 40 of 100; swamp oak 38 to light leaner 23 on dry mud.
private const val TALL_MANGROVE_SHARE = 40
private const val DRY_OAK_SHARE = 62

/**
 * The Wogor tree for the old tree's size, crown and site, from the worldgen picks. [roll] is 0..99.
 * The water depth limits the picks; the crown shape chooses between them, then the size.
 */
fun pickWogorTree(size: TreeSize, site: TreeSite, roll: Int): WogorPick {
    require(roll in 0..99) { "roll must be 0..99" }
    val big = size.footprint >= 4 || size.height >= BIG_TREE_HEIGHT ||
        size.spread >= BIG_SPREAD && size.height >= BIG_SPREAD_HEIGHT
    val small = size.height <= SMALL_TREE_HEIGHT
    val shape = size.crownShape()
    return when {
        site.waterDepth >= 2 -> when {
            big -> WogorPick.TALL_MANGROVE
            small -> WogorPick.MANGROVE
            else -> if (roll < TALL_MANGROVE_SHARE) WogorPick.TALL_MANGROVE else WogorPick.MANGROVE
        }
        site.waterDepth == 1 -> when {
            shape == CrownShape.SPREADING && !small -> WogorPick.TIERED_WEEPER
            big || shape == CrownShape.NARROW && !small -> WogorPick.KNEE_CYPRESS
            size.height >= TIERED_MIN_HEIGHT -> WogorPick.TIERED_WEEPER
            else -> WogorPick.SWAMP_OAK
        }
        shape == CrownShape.NARROW && !small -> WogorPick.BALD_CYPRESS
        site.waterNear -> WogorPick.BANK_WEEPER
        shape == CrownShape.SPREADING -> WogorPick.KNOB_WILLOW
        big -> WogorPick.BALD_CYPRESS
        size.lean >= LEAN_MIN -> WogorPick.LIGHT_LEANER
        small -> WogorPick.KNOB_WILLOW
        else -> if (roll < DRY_OAK_SHARE) WogorPick.SWAMP_OAK else WogorPick.LIGHT_LEANER
    }
}

/** The default tree of the site's worldgen selector, for when the pick does not fit the space. */
fun fallbackPick(site: TreeSite): WogorPick = if (site.waterDepth >= 2) WogorPick.MANGROVE else WogorPick.SWAMP_OAK

/** The lean a replacement leaner keeps; null when the old tree stands straight. */
fun TreeSize.keptHeading(): Double? = if (lean >= LEAN_MIN) leanHeading else null

/**
 * Old logs that the new tree does not keep, in removal order: highest first, then farthest from the trunk.
 * Each new wood bud takes the next one, so the old crown flows down into the new tree and no old log floats.
 */
fun excessLogs(logs: LongArray, kept: LongSet, originX: Int, originZ: Int): LongArray {
    fun reach(p: Long): Int {
        val dx = BlockPos.getX(p) - originX
        val dz = BlockPos.getZ(p) - originZ
        return dx * dx + dz * dz
    }
    return logs.filter { !kept.contains(it) }
        .sortedWith(compareByDescending<Long> { BlockPos.getY(it) }.thenByDescending { reach(it) })
        .toLongArray()
}

/** A wood bud on a cell that held no old log moves one excess old log; one that replaces an old log moves none. */
fun movesOldLog(wood: Boolean, replacedOldLog: Boolean): Boolean = wood && !replacedOldLog

/**
 * Indices of [cells]: all [wood] cells first, face-connected out from [origin], then the other cells out from the wood.
 * In each part, cells that do not connect (knees, loose vines) come last, lowest first.
 */
fun growthOrder(cells: LongArray, origin: Long, wood: BooleanArray): IntArray {
    require(wood.size == cells.size) { "each cell needs a wood flag" }
    val index = Long2IntOpenHashMap(cells.size)
    index.defaultReturnValue(-1)
    for (i in cells.indices) index.put(cells[i], i)
    val order = IntArrayList(cells.size)
    val seen = BooleanArray(cells.size)
    val queue = IntArrayFIFOQueue()
    val start = index.get(origin)
    if (start >= 0 && wood[start]) {
        seen[start] = true
        queue.enqueue(start)
    }
    flood(cells, index, seen, queue, order) { wood[it] }
    addLoose(cells, seen, order) { wood[it] }
    val woodEnd = order.size
    for (k in 0 until woodEnd) enqueueNeighbours(cells, index, seen, queue, order.getInt(k)) { !wood[it] }
    flood(cells, index, seen, queue, order) { !wood[it] }
    addLoose(cells, seen, order) { !wood[it] }
    return order.toIntArray()
}

private inline fun flood(
    cells: LongArray, index: Long2IntOpenHashMap, seen: BooleanArray, queue: IntArrayFIFOQueue, order: IntArrayList,
    take: (Int) -> Boolean,
) {
    while (!queue.isEmpty) {
        val i = queue.dequeueInt()
        order.add(i)
        enqueueNeighbours(cells, index, seen, queue, i, take)
    }
}

private inline fun enqueueNeighbours(
    cells: LongArray, index: Long2IntOpenHashMap, seen: BooleanArray, queue: IntArrayFIFOQueue, i: Int,
    take: (Int) -> Boolean,
) {
    for (d in FACES) {
        val j = index.get(BlockPos.offset(cells[i], d[0], d[1], d[2]))
        if (j >= 0 && !seen[j] && take(j)) {
            seen[j] = true
            queue.enqueue(j)
        }
    }
}

private inline fun addLoose(cells: LongArray, seen: BooleanArray, order: IntArrayList, take: (Int) -> Boolean) {
    for (i in cells.indices.filter { !seen[it] && take(it) }.sortedBy { BlockPos.getY(cells[it]) }) {
        seen[i] = true
        order.add(i)
    }
}
