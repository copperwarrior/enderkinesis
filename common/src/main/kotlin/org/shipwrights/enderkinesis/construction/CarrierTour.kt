package org.shipwrights.enderkinesis.construction

/** Open cells one tour plan samples at most. */
const val TOUR_CELLS = 512

/** Stops one tour plan holds at most. */
const val TOUR_STOPS = 12

/** Seeds with no spot that one plan drops before it ends: each costs a full spot search. */
const val TOUR_DROPS_MAX = 8

/** Spot searches one plan step makes at most, so one tick never runs the whole plan. */
const val TOUR_SEARCHES_PER_STEP = 2

/** [CarrierTour.coverBy] of a cell no stop covers yet. */
const val TOUR_OPEN = -1

/** [CarrierTour.coverBy] of a cell the carrier's spot now reaches: the hands had their turn at it there. */
const val TOUR_HERE = -2

/** [CarrierTour.coverBy] of a cell no spot reaches. */
const val TOUR_DROPPED = -3

/** 2-opt passes over one phase group of stops. */
private const val TWO_OPT_PASSES = 4
private const val TWO_OPT_EPS = 1.0e-9

/** Spots round one walk-frame point, for one tour step: packed spot, support face, rank and gem point. */
internal class TourSpots(val capacity: Int) {
    val spots = LongArray(capacity)
    val faces = ByteArray(capacity)
    val ranks = IntArray(capacity)
    val gems = DoubleArray(capacity * 3)

    init {
        require(capacity > 0) { "Capacity must be positive: $capacity" }
    }
}

/** Fills [TourSpots] with the spots round walk-frame point ([x], [y], [z]) and returns their count. */
internal fun interface TourSpotSource {
    fun spotsNear(x: Double, y: Double, z: Double, out: TourSpots): Int
}

/**
 * A planned tour of carrier spots that covers the open cells (greedy set cover over each spot's reach), in phase
 * order (MineColonies: solids, then weak, then attached) and in a short walk order inside each phase. The plan runs
 * in bounded steps; the owner fills the cells, calls [begin], then [step] until it returns true.
 */
internal class CarrierTour(cellCap: Int = TOUR_CELLS, val stopCap: Int = TOUR_STOPS) {
    val cellPts = DoubleArray(cellCap * 3)
    val cellKeys = IntArray(cellCap)
    val cellPos = LongArray(cellCap)
    val cellIds = LongArray(cellCap)
    val coverBy = IntArray(cellCap)
    var cellCount = 0
        private set

    val stopSpots = LongArray(stopCap)
    val stopFaces = ByteArray(stopCap)
    val stopGems = DoubleArray(stopCap * 3)
    val stopKeys = IntArray(stopCap)
    val stopCells = IntArray(stopCap)
    var stopCount = 0
        private set
    var dropped = 0
        private set

    var planning = false
        private set
    var ready = false
        private set

    private var reach = CLAWHOD_REACH
    private var margin = WORK_SPOT_MARGIN
    private var lastX = 0.0
    private var lastY = 0.0
    private var lastZ = 0.0
    private val startPt = DoubleArray(3)
    private val order = IntArray(stopCap)
    private val swapSpots = LongArray(stopCap)
    private val swapFaces = ByteArray(stopCap)
    private val swapGems = DoubleArray(stopCap * 3)
    private val swapKeys = IntArray(stopCap)
    private val swapCells = IntArray(stopCap)
    private val stopRemap = IntArray(stopCap)

    init {
        require(cellCap > 0 && stopCap > 0) { "Caps must be positive: cells $cellCap, stops $stopCap" }
    }

    /** Forgets the plan and its cells. */
    fun clear() {
        cellCount = 0
        stopCount = 0
        dropped = 0
        planning = false
        ready = false
    }

    /**
     * Adds an open cell at walk-frame point ([x], [y], [z]) with phase [key], level pos [pos] and job cell key [id];
     * false when full.
     */
    @Suppress("LongParameterList") // A point and the cell's three keys.
    fun addCell(x: Double, y: Double, z: Double, key: Int, pos: Long, id: Long): Boolean {
        if (cellCount >= cellPts.size / 3) return false
        val i = cellCount++
        cellPts[i * 3] = x
        cellPts[i * 3 + 1] = y
        cellPts[i * 3 + 2] = z
        cellKeys[i] = key
        cellPos[i] = pos
        cellIds[i] = id
        coverBy[i] = TOUR_OPEN
        return true
    }

    /**
     * Starts a plan from the gem at ([x], [y], [z]) with [reach] and stop [margin] (walk-frame units). Cells that gem
     * reaches now count as [TOUR_HERE]: the hands had their turn at them, so no stop goes back for them at once.
     */
    fun begin(x: Double, y: Double, z: Double, reach: Double, margin: Double) {
        require(reach > 0.0 && margin >= 0.0) { "Bad reach $reach or margin $margin" }
        this.reach = reach
        this.margin = margin
        startPt[0] = x
        startPt[1] = y
        startPt[2] = z
        lastX = x
        lastY = y
        lastZ = z
        stopCount = 0
        dropped = 0
        for (i in 0 until cellCount) {
            coverBy[i] = if (plannedReachTo(x, y, z, cellPts[i * 3], cellPts[i * 3 + 1], cellPts[i * 3 + 2], reach, 0.0)) TOUR_HERE else TOUR_OPEN
        }
        ready = false
        planning = true
    }

    /** Ends the plan with no stops: nothing to plan from here. */
    fun markEmpty() {
        stopCount = 0
        planning = false
        ready = true
    }

    /**
     * One bounded plan step: at most [TOUR_SEARCHES_PER_STEP] spot searches. The seed is the open cell of the lowest
     * phase nearest the last stop; the stop is the spot round it that covers the most open cells of that phase.
     * True once the plan is ready.
     */
    fun step(source: TourSpotSource, spots: TourSpots): Boolean {
        if (!planning) return ready
        repeat(TOUR_SEARCHES_PER_STEP) {
            val key = tourFrontKey(cellKeys, coverBy, cellCount)
            if (key == Int.MAX_VALUE || stopCount >= stopCap || dropped >= TOUR_DROPS_MAX) return finish()
            val seed = nearestTourCell(cellPts, cellKeys, coverBy, cellCount, key, lastX, lastY, lastZ)
            if (seed < 0) return finish()
            val n = minOf(source.spotsNear(cellPts[seed * 3], cellPts[seed * 3 + 1], cellPts[seed * 3 + 2], spots), spots.capacity)
            val best = bestTourSpot(spots, n, cellPts, cellKeys, coverBy, cellCount, seed, key, lastX, lastY, lastZ, reach, margin)
            if (best < 0) {
                coverBy[seed] = TOUR_DROPPED
                dropped++
                return@repeat
            }
            addStop(spots, best, key)
            return false
        }
        return false
    }

    private fun addStop(spots: TourSpots, best: Int, key: Int) {
        val s = stopCount++
        stopSpots[s] = spots.spots[best]
        stopFaces[s] = spots.faces[best]
        val gx = spots.gems[best * 3]
        val gy = spots.gems[best * 3 + 1]
        val gz = spots.gems[best * 3 + 2]
        stopGems[s * 3] = gx
        stopGems[s * 3 + 1] = gy
        stopGems[s * 3 + 2] = gz
        stopKeys[s] = key
        stopCells[s] = coverTourCells(gx, gy, gz, cellPts, coverBy, cellCount, s, reach, margin)
        lastX = gx
        lastY = gy
        lastZ = gz
    }

    private fun finish(): Boolean {
        orderTour(stopGems, stopKeys, stopCount, startPt[0], startPt[1], startPt[2], order)
        applyOrder()
        planning = false
        ready = true
        return true
    }

    private fun applyOrder() {
        val n = stopCount
        stopSpots.copyInto(swapSpots, 0, 0, n)
        stopFaces.copyInto(swapFaces, 0, 0, n)
        stopGems.copyInto(swapGems, 0, 0, n * 3)
        stopKeys.copyInto(swapKeys, 0, 0, n)
        stopCells.copyInto(swapCells, 0, 0, n)
        for (k in 0 until n) {
            val i = order[k]
            stopRemap[i] = k
            stopSpots[k] = swapSpots[i]
            stopFaces[k] = swapFaces[i]
            stopGems[k * 3] = swapGems[i * 3]
            stopGems[k * 3 + 1] = swapGems[i * 3 + 1]
            stopGems[k * 3 + 2] = swapGems[i * 3 + 2]
            stopKeys[k] = swapKeys[i]
            stopCells[k] = swapCells[i]
        }
        for (c in 0 until cellCount) if (coverBy[c] >= 0) coverBy[c] = stopRemap[coverBy[c]]
    }
}

/** The order phase of a cell: [CellKind] solids, then weak, then attached blocks. */
internal fun tourKey(kind: Byte): Int = kind.toInt()

/** The lowest phase key of an open cell, or [Int.MAX_VALUE] when none is open. */
internal fun tourFrontKey(keys: IntArray, coverBy: IntArray, count: Int): Int {
    var best = Int.MAX_VALUE
    for (i in 0 until count) if (coverBy[i] == TOUR_OPEN && keys[i] < best) best = keys[i]
    return best
}

/** The open cell of phase [key] nearest ([x], [y], [z]), or -1. */
@Suppress("LongParameterList") // Plain values keep it testable without a level.
internal fun nearestTourCell(
    pts: DoubleArray, keys: IntArray, coverBy: IntArray, count: Int, key: Int, x: Double, y: Double, z: Double,
): Int {
    var best = -1
    var bestD = Double.MAX_VALUE
    for (i in 0 until count) {
        if (coverBy[i] != TOUR_OPEN || keys[i] != key) continue
        val d = distSq(pts[i * 3], pts[i * 3 + 1], pts[i * 3 + 2], x, y, z)
        if (d < bestD) {
            best = i
            bestD = d
        }
    }
    return best
}

/**
 * The spot of [spots] (first [count]) that reaches cell [seed] and, in order: has the better rank ([spotRank]); covers
 * the most open cells of phase [key]; covers the most open cells; is nearest the last stop ([fromX], [fromY], [fromZ]).
 * -1 when no spot reaches the seed. Greedy set cover: the reach is a sphere, so a spot's votes are the cells in it.
 */
@Suppress("LongParameterList", "CyclomaticComplexMethod") // Plain values keep it testable without a level.
internal fun bestTourSpot(
    spots: TourSpots, count: Int, pts: DoubleArray, keys: IntArray, coverBy: IntArray, cellCount: Int, seed: Int, key: Int,
    fromX: Double, fromY: Double, fromZ: Double, reach: Double, margin: Double,
): Int {
    require(count in 0..spots.capacity) { "Count $count is outside 0..${spots.capacity}" }
    require(seed in 0 until cellCount) { "Seed $seed is outside 0 until $cellCount" }
    val sx = pts[seed * 3]
    val sy = pts[seed * 3 + 1]
    val sz = pts[seed * 3 + 2]
    var best = -1
    var bestRank = 0
    var bestFront = 0
    var bestAll = 0
    var bestD = 0.0
    for (i in 0 until count) {
        val gx = spots.gems[i * 3]
        val gy = spots.gems[i * 3 + 1]
        val gz = spots.gems[i * 3 + 2]
        if (!plannedReachTo(gx, gy, gz, sx, sy, sz, reach, margin)) continue
        var front = 0
        var all = 0
        for (c in 0 until cellCount) {
            if (coverBy[c] != TOUR_OPEN) continue
            if (!plannedReachTo(gx, gy, gz, pts[c * 3], pts[c * 3 + 1], pts[c * 3 + 2], reach, margin)) continue
            all++
            if (keys[c] == key) front++
        }
        val rank = spots.ranks[i]
        val d = distSq(gx, gy, gz, fromX, fromY, fromZ)
        val better = when {
            best < 0 -> true
            rank != bestRank -> rank < bestRank
            front != bestFront -> front > bestFront
            all != bestAll -> all > bestAll
            else -> d < bestD
        }
        if (!better) continue
        best = i
        bestRank = rank
        bestFront = front
        bestAll = all
        bestD = d
    }
    return best
}

/** Marks the open cells a gem at ([x], [y], [z]) reaches as covered by [stop]; returns how many. */
@Suppress("LongParameterList") // Plain values keep it testable without a level.
internal fun coverTourCells(
    x: Double, y: Double, z: Double, pts: DoubleArray, coverBy: IntArray, count: Int, stop: Int, reach: Double, margin: Double,
): Int {
    require(stop >= 0) { "Stop must not be negative: $stop" }
    var n = 0
    for (c in 0 until count) {
        if (coverBy[c] != TOUR_OPEN) continue
        if (!plannedReachTo(x, y, z, pts[c * 3], pts[c * 3 + 1], pts[c * 3 + 2], reach, margin)) continue
        coverBy[c] = stop
        n++
    }
    return n
}

/**
 * Writes into [order] a walk order of the first [count] stops (gem points [gems]): phases in [keys] order, and inside
 * each phase a short open path from the end of the phase before (the first from ([sx], [sy], [sz])): nearest
 * neighbour, then [TWO_OPT_PASSES] passes of 2-opt. Bounded: count^2 per pass.
 */
@Suppress("LongParameterList") // Plain values keep it testable without a level.
internal fun orderTour(gems: DoubleArray, keys: IntArray, count: Int, sx: Double, sy: Double, sz: Double, order: IntArray) {
    require(count in 0..order.size) { "Count $count is outside 0..${order.size}" }
    for (i in 0 until count) order[i] = i
    // Stable sort by phase: insertion sort, count is small.
    for (i in 1 until count) {
        val v = order[i]
        var j = i - 1
        while (j >= 0 && keys[order[j]] > keys[v]) {
            order[j + 1] = order[j]
            j--
        }
        order[j + 1] = v
    }
    var px = sx
    var py = sy
    var pz = sz
    var from = 0
    while (from < count) {
        var to = from
        while (to < count && keys[order[to]] == keys[order[from]]) to++
        nearestFirst(gems, order, from, to, px, py, pz)
        twoOpt(gems, order, from, to, px, py, pz)
        val last = order[to - 1]
        px = gems[last * 3]
        py = gems[last * 3 + 1]
        pz = gems[last * 3 + 2]
        from = to
    }
}

@Suppress("LongParameterList") // A slice of the order and its start point.
private fun nearestFirst(gems: DoubleArray, order: IntArray, from: Int, to: Int, sx: Double, sy: Double, sz: Double) {
    var px = sx
    var py = sy
    var pz = sz
    for (k in from until to) {
        var best = k
        var bestD = Double.MAX_VALUE
        for (m in k until to) {
            val i = order[m]
            val d = distSq(gems[i * 3], gems[i * 3 + 1], gems[i * 3 + 2], px, py, pz)
            if (d < bestD) {
                best = m
                bestD = d
            }
        }
        val t = order[k]
        order[k] = order[best]
        order[best] = t
        val i = order[k]
        px = gems[i * 3]
        py = gems[i * 3 + 1]
        pz = gems[i * 3 + 2]
    }
}

/** 2-opt on the open path start -> order[from] .. order[to - 1]; the path end is free. */
@Suppress("LongParameterList") // A slice of the order and its start point.
private fun twoOpt(gems: DoubleArray, order: IntArray, from: Int, to: Int, sx: Double, sy: Double, sz: Double) {
    repeat(TWO_OPT_PASSES) {
        var improved = false
        for (a in from until to - 1) {
            for (b in a + 1 until to) {
                // Reverse order[a..b]: edges (prev, a) and (b, next) become (prev, b) and (a, next).
                val before = edgeFrom(gems, order, a - 1, a, from, sx, sy, sz) + edgeTo(gems, order, b, b + 1, to)
                val after = edgeFrom(gems, order, a - 1, b, from, sx, sy, sz) + edgeTo(gems, order, a, b + 1, to)
                if (after + TWO_OPT_EPS < before) {
                    reverse(order, a, b)
                    improved = true
                }
            }
        }
        if (!improved) return
    }
}

/** Length from slot [i] (the start point when [i] is before [from]) to slot [j]. */
@Suppress("LongParameterList") // Two slots, the slice start and the start point.
private fun edgeFrom(gems: DoubleArray, order: IntArray, i: Int, j: Int, from: Int, sx: Double, sy: Double, sz: Double): Double {
    val b = order[j]
    if (i < from) return Math.sqrt(distSq(sx, sy, sz, gems[b * 3], gems[b * 3 + 1], gems[b * 3 + 2]))
    val a = order[i]
    return Math.sqrt(distSq(gems[a * 3], gems[a * 3 + 1], gems[a * 3 + 2], gems[b * 3], gems[b * 3 + 1], gems[b * 3 + 2]))
}

/** Length from slot [i] to slot [j]; 0 when [j] is past the slice end [to] (the path end is free). */
private fun edgeTo(gems: DoubleArray, order: IntArray, i: Int, j: Int, to: Int): Double {
    if (j >= to) return 0.0
    val a = order[i]
    val b = order[j]
    return Math.sqrt(distSq(gems[a * 3], gems[a * 3 + 1], gems[a * 3 + 2], gems[b * 3], gems[b * 3 + 1], gems[b * 3 + 2]))
}

private fun reverse(order: IntArray, a: Int, b: Int) {
    var i = a
    var j = b
    while (i < j) {
        val t = order[i]
        order[i] = order[j]
        order[j] = t
        i++
        j--
    }
}

@Suppress("LongParameterList") // Two points.
private fun distSq(ax: Double, ay: Double, az: Double, bx: Double, by: Double, bz: Double): Double {
    val dx = ax - bx
    val dy = ay - by
    val dz = az - bz
    return dx * dx + dy * dy + dz * dz
}
