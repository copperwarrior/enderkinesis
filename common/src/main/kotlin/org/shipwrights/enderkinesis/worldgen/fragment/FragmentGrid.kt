package org.shipwrights.enderkinesis.worldgen.fragment

import it.unimi.dsi.fastutil.ints.IntArrayList
import it.unimi.dsi.fastutil.longs.LongArrayList

const val CELL_EMPTY: Byte = 0
const val CELL_SOLID: Byte = 1

/** A fluid block or a water plant: it drains to empty. */
const val CELL_FLUID: Byte = 2

/** A waterlogged block: it drains to solid. */
const val CELL_WET: Byte = 3

/** Hard cap on one fragment's box, so every pass over it stays short. */
const val MAX_FRAGMENT_CELLS = 128 * 1024

/** The cell box of one fragment. x is fastest, then z, then y. */
class FragmentGrid(val sizeX: Int, val sizeY: Int, val sizeZ: Int) {
    init {
        require(sizeX > 0 && sizeY > 0 && sizeZ > 0) { "size $sizeX x $sizeY x $sizeZ" }
        require(sizeX.toLong() * sizeY * sizeZ <= MAX_FRAGMENT_CELLS) { "box $sizeX x $sizeY x $sizeZ is too large" }
    }

    val cells = ByteArray(sizeX * sizeY * sizeZ)

    fun index(x: Int, y: Int, z: Int): Int = (y * sizeZ + z) * sizeX + x
    fun xOf(i: Int): Int = i % sizeX
    fun zOf(i: Int): Int = (i / sizeX) % sizeZ
    fun yOf(i: Int): Int = i / (sizeX * sizeZ)
    fun inside(x: Int, y: Int, z: Int): Boolean = x in 0 until sizeX && y in 0 until sizeY && z in 0 until sizeZ

    operator fun get(x: Int, y: Int, z: Int): Byte = if (inside(x, y, z)) cells[index(x, y, z)] else CELL_EMPTY

    fun filledCount(): Int = cells.count { it != CELL_EMPTY }
}

/** The 16x16x16 sections that a grid box covers when its cell (0, 0, 0) is at block ([minX], [minY], [minZ]). x is fastest, then z, then y. */
class GridSections(val minX: Int, val minY: Int, val minZ: Int, sizeX: Int, sizeY: Int, sizeZ: Int) {
    init {
        require(sizeX > 0 && sizeY > 0 && sizeZ > 0) { "size $sizeX x $sizeY x $sizeZ" }
    }

    val maxX = minX + sizeX - 1
    val maxY = minY + sizeY - 1
    val maxZ = minZ + sizeZ - 1
    val firstChunkX = minX shr 4
    val firstChunkZ = minZ shr 4
    val lastChunkX = maxX shr 4
    val lastChunkZ = maxZ shr 4
    private val firstSectionY = minY shr 4
    private val countX = lastChunkX - firstChunkX + 1
    private val countZ = lastChunkZ - firstChunkZ + 1
    val count = countX * countZ * ((maxY shr 4) - firstSectionY + 1)

    fun sectionX(i: Int): Int = firstChunkX + i % countX
    fun sectionZ(i: Int): Int = firstChunkZ + (i / countX) % countZ
    fun sectionY(i: Int): Int = firstSectionY + i / (countX * countZ)

    fun firstX(i: Int): Int = maxOf(sectionX(i) shl 4, minX)
    fun lastX(i: Int): Int = minOf((sectionX(i) shl 4) + 15, maxX)
    fun firstY(i: Int): Int = maxOf(sectionY(i) shl 4, minY)
    fun lastY(i: Int): Int = minOf((sectionY(i) shl 4) + 15, maxY)
    fun firstZ(i: Int): Int = maxOf(sectionZ(i) shl 4, minZ)
    fun lastZ(i: Int): Int = minOf((sectionZ(i) shl 4) + 15, maxZ)
}

private val SIDES_AND_BELOW = arrayOf(intArrayOf(1, 0, 0), intArrayOf(-1, 0, 0), intArrayOf(0, 0, 1), intArrayOf(0, 0, -1), intArrayOf(0, -1, 0))
private val FACES = arrayOf(
    intArrayOf(1, 0, 0), intArrayOf(-1, 0, 0), intArrayOf(0, 1, 0), intArrayOf(0, -1, 0), intArrayOf(0, 0, 1), intArrayOf(0, 0, -1),
)

private fun Byte.isFluidLike() = this == CELL_FLUID || this == CELL_WET

/**
 * Drains each fluid that could flow out of the fragment: one with an empty side or an empty cell below.
 * The box edge counts as empty. Returns the number of drained cells.
 */
fun FragmentGrid.drainOpenFluids(): Int {
    val queue = IntArray(cells.size)
    val queued = BooleanArray(cells.size)
    var head = 0
    var tail = 0
    var size = 0
    fun offer(i: Int) {
        if (queued[i]) return
        queued[i] = true
        queue[tail] = i
        tail = (tail + 1) % queue.size
        size++
    }
    for (i in cells.indices) if (cells[i].isFluidLike()) offer(i)
    var drained = 0
    // Each drain is final, and a cell is offered again only when a neighbour drains, so this ends.
    while (size > 0) {
        val i = queue[head]
        head = (head + 1) % queue.size
        size--
        queued[i] = false
        val kind = cells[i]
        if (!kind.isFluidLike()) continue
        val x = xOf(i)
        val y = yOf(i)
        val z = zOf(i)
        if (SIDES_AND_BELOW.none { d -> this[x + d[0], y + d[1], z + d[2]] == CELL_EMPTY }) continue
        drained++
        if (kind == CELL_WET) {
            cells[i] = CELL_SOLID
            continue
        }
        cells[i] = CELL_EMPTY
        for (d in FACES) {
            val nx = x + d[0]
            val ny = y + d[1]
            val nz = z + d[2]
            if (inside(nx, ny, nz) && cells[index(nx, ny, nz)].isFluidLike()) offer(index(nx, ny, nz))
        }
    }
    return drained
}

/** Keeps only the largest face-connected body, so one fragment is one ship. Returns the number of removed cells. */
fun FragmentGrid.keepLargestBody(): Int {
    val label = IntArray(cells.size)
    val queue = IntArray(cells.size)
    var bestLabel = 0
    var bestSize = 0
    var next = 0
    for (start in cells.indices) {
        if (cells[start] == CELL_EMPTY || label[start] != 0) continue
        next++
        var head = 0
        var tail = 0
        label[start] = next
        queue[tail++] = start
        while (head < tail) {
            val i = queue[head++]
            val x = xOf(i)
            val y = yOf(i)
            val z = zOf(i)
            for (d in FACES) {
                val nx = x + d[0]
                val ny = y + d[1]
                val nz = z + d[2]
                if (!inside(nx, ny, nz)) continue
                val n = index(nx, ny, nz)
                if (cells[n] == CELL_EMPTY || label[n] != 0) continue
                label[n] = next
                queue[tail++] = n
            }
        }
        if (tail > bestSize) {
            bestSize = tail
            bestLabel = next
        }
    }
    var removed = 0
    for (i in cells.indices) {
        if (cells[i] != CELL_EMPTY && label[i] != bestLabel) {
            cells[i] = CELL_EMPTY
            removed++
        }
    }
    return removed
}

/** A concretion on the face of host [cell] that looks out along ([outX], [outY], [outZ]) into the air around the fragment. */
class ConcretionSpot(val cell: Int, val outX: Int, val outY: Int, val outZ: Int)

// The underside first, then the flanks; never the top.
private val CONCRETION_FACES = arrayOf(
    intArrayOf(0, -1, 0), intArrayOf(1, 0, 0), intArrayOf(-1, 0, 0), intArrayOf(0, 0, 1), intArrayOf(0, 0, -1),
)

/** Cells that [nearestConcretionSpot] searches on each side of the lost spot. */
const val CONCRETION_REHOST_REACH = 4

/**
 * The outer-face spot nearest [from], within [CONCRETION_REHOST_REACH] cells, that [isSpot] accepts. [outside] is
 * [outsideAir] of this grid. Null when there is none.
 */
fun FragmentGrid.nearestConcretionSpot(
    from: Int, outside: BooleanArray, isSpot: (cell: Int, outX: Int, outY: Int, outZ: Int) -> Boolean,
): ConcretionSpot? {
    val fx = xOf(from)
    val fy = yOf(from)
    val fz = zOf(from)
    var best: ConcretionSpot? = null
    var bestSq = Int.MAX_VALUE
    for (x in fx - CONCRETION_REHOST_REACH..fx + CONCRETION_REHOST_REACH) {
        for (y in fy - CONCRETION_REHOST_REACH..fy + CONCRETION_REHOST_REACH) {
            for (z in fz - CONCRETION_REHOST_REACH..fz + CONCRETION_REHOST_REACH) {
                val dSq = (x - fx) * (x - fx) + (y - fy) * (y - fy) + (z - fz) * (z - fz)
                if (dSq >= bestSq || !inside(x, y, z)) continue
                val i = index(x, y, z)
                val d = CONCRETION_FACES.firstOrNull { d ->
                    isOutside(outside, x + d[0], y + d[1], z + d[2]) && isSpot(i, d[0], d[1], d[2])
                } ?: continue
                best = ConcretionSpot(i, d[0], d[1], d[2])
                bestSq = dSq
            }
        }
    }
    return best
}

/** Empty cells that reach the box edge through empty cells: the air around the fragment, not its closed caves. */
fun FragmentGrid.outsideAir(): BooleanArray {
    val outside = BooleanArray(cells.size)
    val queue = IntArray(cells.size)
    var tail = 0
    for (i in cells.indices) {
        if (cells[i] != CELL_EMPTY) continue
        val x = xOf(i)
        val y = yOf(i)
        val z = zOf(i)
        if (x == 0 || y == 0 || z == 0 || x == sizeX - 1 || y == sizeY - 1 || z == sizeZ - 1) {
            outside[i] = true
            queue[tail++] = i
        }
    }
    // Each cell goes in the queue at most once, so this ends.
    var head = 0
    while (head < tail) {
        val i = queue[head++]
        val x = xOf(i)
        val y = yOf(i)
        val z = zOf(i)
        for (d in FACES) {
            val nx = x + d[0]
            val ny = y + d[1]
            val nz = z + d[2]
            if (!inside(nx, ny, nz)) continue
            val n = index(nx, ny, nz)
            if (outside[n] || cells[n] != CELL_EMPTY) continue
            outside[n] = true
            queue[tail++] = n
        }
    }
    return outside
}

internal fun FragmentGrid.isOutside(outside: BooleanArray, x: Int, y: Int, z: Int): Boolean =
    !inside(x, y, z) || outside[index(x, y, z)]

/**
 * Spots for [count] concretions on the outer face of host cells at or below grid row [maxY]: half in the host,
 * half in the open air, under the fragment or on its lower flanks, and spread evenly over the footprint.
 */
fun FragmentGrid.pickConcretionSpots(count: Int, maxY: Int, seed: Long, isHost: (Int) -> Boolean = { cells[it] == CELL_SOLID }): List<ConcretionSpot> {
    require(count >= 1) { "count $count" }
    val outside = outsideAir()
    val cand = IntArrayList()
    val faces = IntArrayList()
    val scores = LongArrayList()
    for (i in cells.indices) {
        if (yOf(i) > maxY || !isHost(i)) continue
        val x = xOf(i)
        val y = yOf(i)
        val z = zOf(i)
        val face = CONCRETION_FACES.indexOfFirst { d -> isOutside(outside, x + d[0], y + d[1], z + d[2]) }
        if (face < 0) continue
        // Higher is better: the underside, then low, then a stable random order.
        scores.add(((if (face == 0) 1L else 0L) shl 40) or ((sizeY - y).toLong() shl 20) or
            (unitOf(hashOf(seed, i.toLong())) * 0xFFFFF).toLong())
        cand.add(i)
        faces.add(face)
    }
    return farthestPointPicks(count, cand, faces, scores)
}

/**
 * Farthest-point sampling: the best-scored candidate first, then each next one farthest in the horizontal plane from
 * all picks, so the picks cover the footprint; the score breaks ties. Bounded by candidates x [count].
 */
private fun FragmentGrid.farthestPointPicks(count: Int, cand: IntArrayList, faces: IntArrayList, scores: LongArrayList): List<ConcretionSpot> {
    val n = cand.size
    val minSq = IntArray(n) { Int.MAX_VALUE }
    val taken = BooleanArray(n)
    val picks = ArrayList<ConcretionSpot>(minOf(count, n))
    while (picks.size < count) {
        var best = -1
        for (k in 0 until n) {
            if (taken[k]) continue
            if (best < 0 || minSq[k] > minSq[best] || (minSq[k] == minSq[best] && scores.getLong(k) > scores.getLong(best))) best = k
        }
        if (best < 0) break
        taken[best] = true
        val cell = cand.getInt(best)
        val d = CONCRETION_FACES[faces.getInt(best)]
        picks.add(ConcretionSpot(cell, d[0], d[1], d[2]))
        val px = xOf(cell)
        val pz = zOf(cell)
        for (k in 0 until n) {
            if (taken[k]) continue
            val dx = xOf(cand.getInt(k)) - px
            val dz = zOf(cand.getInt(k)) - pz
            minSq[k] = minOf(minSq[k], dx * dx + dz * dz)
        }
    }
    return picks
}

/** What fragment copying does with one source block. */
enum class CopyRule { DROP, KEEP }

fun copyRule(isAir: Boolean, noCopy: Boolean): CopyRule = if (isAir || noCopy) CopyRule.DROP else CopyRule.KEEP

fun cellKind(isLiquidBlock: Boolean, hasWaterloggedProperty: Boolean, waterlogged: Boolean, holdsFluid: Boolean): Byte = when {
    isLiquidBlock -> CELL_FLUID
    hasWaterloggedProperty -> if (waterlogged) CELL_WET else CELL_SOLID
    holdsFluid -> CELL_FLUID
    else -> CELL_SOLID
}
