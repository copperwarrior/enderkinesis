package org.shipwrights.enderkinesis.physics

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Horizontal AABB gap (m) at which the push between two concretion-held ships ends. */
const val CONCRETION_REPEL_RANGE = 96.0

/** Push at touch, as a share of the lighter ship's held weight. */
const val CONCRETION_REPEL_STRENGTH = 0.08

/** Neighbours that each ship picks; a pair counts when either side picks it, so the force stays equal and opposite. */
const val CONCRETION_REPEL_NEIGHBOURS = 8

/** Ships per dimension that take part; more are left out, so one tick stays short. */
const val CONCRETION_REPEL_MAX_SHIPS = 512

/**
 * N, the most push on one pair and on one ship. A 15-block village chain hangs at its 1.1 slack with a level pull of
 * about 66 kN (6.7 kN/m links), so 50 kN on its end only opens its sag a little: 1 mm stretch a link, 0.2 % of the
 * break force.
 */
const val CONCRETION_REPEL_MAX_FORCE = 5.0e4

/** 1 at touch (or overlap), 0 at [range] and beyond, with zero slope there. */
fun concretionRepelFalloff(gap: Double, range: Double): Double {
    val x = gap / range
    if (x >= 1.0) return 0.0
    val r = 1.0 - max(0.0, x)
    return r * r
}

/** Horizontal gap between two world AABBs in X and Z: 0 when they overlap in plan. */
@Suppress("LongParameterList") // Two boxes in plan.
fun aabbHorizontalGap(
    aMinX: Double, aMaxX: Double, aMinZ: Double, aMaxZ: Double,
    bMinX: Double, bMaxX: Double, bMinZ: Double, bMaxZ: Double,
): Double {
    val dx = max(0.0, max(bMinX - aMaxX, aMinX - bMaxX))
    val dz = max(0.0, max(bMinZ - aMaxZ, aMinZ - bMaxZ))
    return sqrt(dx * dx + dz * dz)
}

/** Push (N) between two ships that hold [heldA] and [heldB] kg on concretions, [gap] apart. */
fun concretionRepelForce(gap: Double, heldA: Double, heldB: Double, gravity: Double): Double = min(
    CONCRETION_REPEL_MAX_FORCE,
    CONCRETION_REPEL_STRENGTH * max(0.0, min(heldA, heldB)) * gravity * concretionRepelFalloff(gap, CONCRETION_REPEL_RANGE),
)

/**
 * Pairwise push of concretion-held ships, from their world boxes in plan. Server thread only: its scratch is reused
 * each tick, and only [pushX] and [pushZ] of a [solve] go out.
 */
class ConcretionRepulsion {
    private var order = IntArray(0)
    private var near = IntArray(0)
    private var nearGap = DoubleArray(0)
    private var nearCount = IntArray(0)
    private var group: IntArray? = null
    private var groupX = DoubleArray(0)
    private var groupZ = DoubleArray(0)
    private var groupHeld = DoubleArray(0)
    private var groupTop = DoubleArray(0)
    private var groupSize = IntArray(0)

    /**
     * Fills [pushX] and [pushZ] (N) for the first [n] ships. Box i is minX[i]..maxX[i] by minZ[i]..maxZ[i]; [held] is
     * the concretion-held mass (kg). Each pair adds equal and opposite forces along the line between box centres.
     * [group] (index of a member, the same for each ship of one chained group) keeps a group's ships from pushing each
     * other, and shares the group's push by held mass, so all its ships drift as one and the chains carry none of it.
     * No ship gets more than [CONCRETION_REPEL_MAX_FORCE].
     */
    @Suppress("LongParameterList") // Parallel arrays in, pushes out.
    fun solve(
        n: Int, minX: DoubleArray, maxX: DoubleArray, minZ: DoubleArray, maxZ: DoubleArray, held: DoubleArray,
        gravity: Double, pushX: DoubleArray, pushZ: DoubleArray, group: IntArray? = null,
    ) {
        require(n in 0..CONCRETION_REPEL_MAX_SHIPS) { "n $n" }
        if (group != null) {
            require(group.size >= n) { "groups ${group.size} for $n ships" }
            for (i in 0 until n) require(group[i] in 0 until n) { "group ${group[i]} of ship $i" }
        }
        ensure(n)
        this.group = group
        var maxHalfX = 0.0
        for (i in 0 until n) {
            pushX[i] = 0.0
            pushZ[i] = 0.0
            order[i] = i
            nearCount[i] = 0
            maxHalfX = max(maxHalfX, 0.5 * (maxX[i] - minX[i]))
        }
        sortByCentreX(n, minX, maxX)
        // Two boxes whose centres are more than this apart in X are out of range.
        val reachX = CONCRETION_REPEL_RANGE + 2.0 * maxHalfX
        for (p in 0 until n) {
            if (held[order[p]] <= 0.0) continue
            scan(n, p, -1, reachX, minX, maxX, minZ, maxZ, held)
            scan(n, p, 1, reachX, minX, maxX, minZ, maxZ, held)
        }
        for (i in 0 until n) {
            for (s in 0 until nearCount[i]) {
                val j = near[i * CONCRETION_REPEL_NEIGHBOURS + s]
                // Each pair once: by the lower index when both picked it.
                if (picked(j, i) && j < i) continue
                addPair(i, j, nearGap[i * CONCRETION_REPEL_NEIGHBOURS + s], minX, maxX, minZ, maxZ, held, gravity, pushX, pushZ)
            }
        }
        if (group != null) shareInGroups(n, group, held, pushX, pushZ)
        for (i in 0 until n) if (group == null || groupSize[group[i]] < 2) capShip(i, pushX, pushZ)
        this.group = null
    }

    /** Each group's push, shared by held mass and scaled down as one so its heaviest share stays within the cap. */
    private fun shareInGroups(n: Int, group: IntArray, held: DoubleArray, pushX: DoubleArray, pushZ: DoubleArray) {
        for (g in 0 until n) {
            groupX[g] = 0.0
            groupZ[g] = 0.0
            groupHeld[g] = 0.0
            groupTop[g] = 0.0
            groupSize[g] = 0
        }
        for (i in 0 until n) {
            val g = group[i]
            groupX[g] += pushX[i]
            groupZ[g] += pushZ[i]
            groupHeld[g] += max(0.0, held[i])
            groupTop[g] = max(groupTop[g], held[i])
            groupSize[g]++
        }
        for (i in 0 until n) {
            val g = group[i]
            if (groupSize[g] < 2) continue
            if (groupHeld[g] <= 0.0) {
                pushX[i] = 0.0
                pushZ[i] = 0.0
                continue
            }
            val total = sqrt(groupX[g] * groupX[g] + groupZ[g] * groupZ[g])
            val top = total * groupTop[g] / groupHeld[g]
            val scale = if (top > CONCRETION_REPEL_MAX_FORCE) CONCRETION_REPEL_MAX_FORCE / top else 1.0
            val share = scale * max(0.0, held[i]) / groupHeld[g]
            pushX[i] = groupX[g] * share
            pushZ[i] = groupZ[g] * share
        }
    }

    private fun capShip(i: Int, pushX: DoubleArray, pushZ: DoubleArray) {
        val f = sqrt(pushX[i] * pushX[i] + pushZ[i] * pushZ[i])
        if (f <= CONCRETION_REPEL_MAX_FORCE) return
        pushX[i] *= CONCRETION_REPEL_MAX_FORCE / f
        pushZ[i] *= CONCRETION_REPEL_MAX_FORCE / f
    }

    /** Walks the X order from [p] in [dir] until the centres are out of [reachX]; at most n steps. */
    @Suppress("LongParameterList") // The sweep start and the shared arrays.
    private fun scan(
        n: Int, p: Int, dir: Int, reachX: Double,
        minX: DoubleArray, maxX: DoubleArray, minZ: DoubleArray, maxZ: DoubleArray, held: DoubleArray,
    ) {
        val i = order[p]
        val cx = minX[i] + maxX[i]
        var q = p + dir
        while (q in 0 until n) {
            val j = order[q]
            if (0.5 * abs(minX[j] + maxX[j] - cx) > reachX) return
            q += dir
            if (held[j] <= 0.0) continue
            // A pair in one group takes no neighbour slot, so the ship still feels its other neighbours.
            if (group?.let { it[i] == it[j] } == true) continue
            val gap = aabbHorizontalGap(minX[i], maxX[i], minZ[i], maxZ[i], minX[j], maxX[j], minZ[j], maxZ[j])
            if (gap < CONCRETION_REPEL_RANGE) keepNearest(i, j, gap)
        }
    }

    private fun ensure(n: Int) {
        if (order.size >= n) return
        order = IntArray(n)
        near = IntArray(n * CONCRETION_REPEL_NEIGHBOURS)
        nearGap = DoubleArray(n * CONCRETION_REPEL_NEIGHBOURS)
        nearCount = IntArray(n)
        groupX = DoubleArray(n)
        groupZ = DoubleArray(n)
        groupHeld = DoubleArray(n)
        groupTop = DoubleArray(n)
        groupSize = IntArray(n)
    }

    // Insertion sort: n is capped, and the order barely changes from tick to tick.
    private fun sortByCentreX(n: Int, minX: DoubleArray, maxX: DoubleArray) {
        for (a in 1 until n) {
            val v = order[a]
            val key = minX[v] + maxX[v]
            var b = a - 1
            while (b >= 0 && minX[order[b]] + maxX[order[b]] > key) {
                order[b + 1] = order[b]
                b--
            }
            order[b + 1] = v
        }
    }

    private fun keepNearest(i: Int, j: Int, gap: Double) {
        val base = i * CONCRETION_REPEL_NEIGHBOURS
        var count = nearCount[i]
        if (count == CONCRETION_REPEL_NEIGHBOURS) {
            if (gap >= nearGap[base + count - 1]) return
            count--
        }
        var s = count
        while (s > 0 && nearGap[base + s - 1] > gap) {
            near[base + s] = near[base + s - 1]
            nearGap[base + s] = nearGap[base + s - 1]
            s--
        }
        near[base + s] = j
        nearGap[base + s] = gap
        nearCount[i] = count + 1
    }

    private fun picked(i: Int, j: Int): Boolean {
        val base = i * CONCRETION_REPEL_NEIGHBOURS
        for (s in 0 until nearCount[i]) if (near[base + s] == j) return true
        return false
    }

    @Suppress("LongParameterList") // The pair, its gap and the shared arrays.
    private fun addPair(
        i: Int, j: Int, gap: Double, minX: DoubleArray, maxX: DoubleArray, minZ: DoubleArray, maxZ: DoubleArray,
        held: DoubleArray, gravity: Double, pushX: DoubleArray, pushZ: DoubleArray,
    ) {
        val f = concretionRepelForce(gap, held[i], held[j], gravity)
        if (f <= 0.0) return
        var dx = 0.5 * (minX[i] + maxX[i] - minX[j] - maxX[j])
        var dz = 0.5 * (minZ[i] + maxZ[i] - minZ[j] - maxZ[j])
        val d = sqrt(dx * dx + dz * dz)
        // Centres on one vertical line give no direction; such a pair gets no push.
        if (d < 1.0e-6) return
        dx /= d
        dz /= d
        pushX[i] += dx * f
        pushZ[i] += dz * f
        pushX[j] -= dx * f
        pushZ[j] -= dz * f
    }
}
