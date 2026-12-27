package org.shipwrights.enderkinesis.worldgen.fragment

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

const val VILLAGE_INNER_HOUSES = 4
private const val INNER_MIN = 28.0
private const val INNER_MAX = 36.0
private const val OUTER_MIN = 20.0
private const val OUTER_MAX = 28.0
private const val VERTICAL_SCATTER = 8
private const val INNER_JITTER = PI / 9.0
private const val OUTER_TURN = PI * 2.0 / 9.0

/** Air between two village members' outlines, as between cluster members. */
private const val VILLAGE_GAP = 6.0

const val HOUSE_MIN_RADIUS = 7
const val HOUSE_MAX_RADIUS = 12
private const val HOUSE_FIT_TRIES = 16
private const val PLACE_TRIES = 16

/** Blocks a retry moves out; small, so the farthest try still keeps the parent edge inside the link cap. */
private const val PLACE_STEP = 1.0

/** Outline ring kept around the footprint, so the footprint's edge columns are not the fragment's rim. */
private const val FOOTPRINT_MARGIN = 1

/**
 * Least anchor distance from a member's site centre. Small on purpose: the cap test then sees a longer chain than
 * the real one, so a planned edge never passes the cap.
 */
const val VILLAGE_ANCHOR_REACH = 2.0

/** One house of a village layout, offset from the temple site. */
class VillageHouse(val dx: Int, val dy: Int, val dz: Int, val radius: Int, val seed: Long, val index: Int = 0)

/** Footprint columns of a [sizeX] by [sizeZ] template centred on column 0: from [lowOf] to [lowOf] + size - 1. */
fun lowOf(size: Int): Int = -(size / 2)

/** True when every column of the footprint and its margin ring lies inside [outline]. */
fun footprintFits(outline: FragmentOutline, sizeX: Int, sizeZ: Int): Boolean {
    val x0 = lowOf(sizeX) - FOOTPRINT_MARGIN
    val z0 = lowOf(sizeZ) - FOOTPRINT_MARGIN
    for (dz in z0 until z0 + sizeZ + 2 * FOOTPRINT_MARGIN) {
        for (dx in x0 until x0 + sizeX + 2 * FOOTPRINT_MARGIN) if (!outline.contains(dx, dz)) return false
    }
    return true
}

/** The seed and least radius whose outline seats the footprint, trying fresh seeds from [seed]; null when none fits. */
fun fitHouse(seed: Long, sizeX: Int, sizeZ: Int): Pair<Long, Int>? {
    var s = seed
    repeat(HOUSE_FIT_TRIES) {
        for (r in HOUSE_MIN_RADIUS..HOUSE_MAX_RADIUS) {
            if (footprintFits(FragmentOutline(s, r.toDouble()), sizeX, sizeZ)) return s to r
        }
        s = mix64(s)
    }
    return null
}

/** Largest temple outline radius: at 16 its cut grid (45 x 64 x 45 with full headroom) stays under [MAX_FRAGMENT_CELLS]. */
const val TEMPLE_MAX_RADIUS = 16

/**
 * The seed and radius whose outline holds the most columns where [template] meets the ground at [groundRow]: all of
 * them when one can, so the island's own tapered rock is under the whole temple. Tries radii up to [TEMPLE_MAX_RADIUS].
 */
fun fitTemple(seed: Long, template: TemplateBlocks, groundRow: Int): Pair<Long, Int> {
    val mask = template.footprintMask(groundRow)
    val cols = ArrayList<IntArray>()
    var reach = 0.0
    for (z in 0 until template.sizeZ) for (x in 0 until template.sizeX) {
        if (!mask[x + z * template.sizeX]) continue
        val dx = lowOf(template.sizeX) + x
        val dz = lowOf(template.sizeZ) + z
        cols.add(intArrayOf(dx, dz))
        reach = max(reach, sqrt((dx * dx + dz * dz).toDouble()))
    }
    var s = seed
    var best = seed to TEMPLE_MAX_RADIUS
    var bestCount = -1
    val minRadius = min(TEMPLE_MAX_RADIUS, max(1, (reach / OUTLINE_GROWTH).toInt()))
    for (r in minRadius..TEMPLE_MAX_RADIUS) {
        repeat(HOUSE_FIT_TRIES) {
            val outline = FragmentOutline(s, r.toDouble())
            val count = cols.count { outline.contains(it[0], it[1]) }
            if (count == cols.size) return s to r
            if (count > bestCount) {
                bestCount = count
                best = s to r
            }
            s = mix64(s)
        }
    }
    return best
}

/** Most horizontal distance of a fragment block from its site column, at any yaw. */
fun houseClearRadius(radius: Int): Double = radius * OUTLINE_GROWTH + 1.0

/**
 * Up to [count] houses: [VILLAGE_INNER_HOUSES] on a ring round the temple, the rest beyond an inner house. Each
 * distance grows past its range when the outlines would come closer than [VILLAGE_GAP]; a house that finds no
 * clear place is left out.
 */
fun villageLayout(seed: Long, count: Int, templeReach: Double, footX: Int, footZ: Int): List<VillageHouse> =
    villageLayout(seed, List(count) { intArrayOf(footX, footZ) }, templeReach)

/** As above, with each member's own footprint ([sizeX, sizeZ]); [VillageHouse.index] names the footprint it took. */
fun villageLayout(seed: Long, footprints: List<IntArray>, templeReach: Double): List<VillageHouse> {
    val count = footprints.size
    require(templeReach >= 0.0 && footprints.all { it.size == 2 }) { "bad layout input" }
    val out = ArrayList<VillageHouse>(count)
    val angles = ArrayList<Double>(count)
    val clear = ArrayList<Double>(count)
    var h = seed
    fun next(): Double {
        h = mix64(h)
        return unitOf(h)
    }
    val inner = min(count, VILLAGE_INNER_HOUSES)
    val turn = next() * 2.0 * PI
    for (k in 0 until count) {
        val fit = fitHouse(mix64(h xor k.toLong()), footprints[k][0], footprints[k][1]) ?: continue
        val houseClear = houseClearRadius(fit.second)
        val isInner = k < inner
        val parent = if (isInner || out.isEmpty()) -1 else (k - inner) % min(out.size, inner)
        var placed: VillageHouse? = null
        for (attempt in 0 until PLACE_TRIES) {
            val dy = ((next() * 2.0 - 1.0) * VERTICAL_SCATTER).toInt()
            if (parent < 0) {
                val angle = turn + k * 2.0 * PI / max(inner, 1) + (next() * 2.0 - 1.0) * INNER_JITTER
                val dist = max(INNER_MIN + next() * (INNER_MAX - INNER_MIN), templeReach + houseClear + VILLAGE_GAP) + attempt * PLACE_STEP
                placed = candidate(angle, dist, 0, 0, dy, fit, k)
                if (clearOf(placed, houseClear, out, clear)) angles.add(angle) else placed = null
            } else {
                val p = out[parent]
                val angle = angles[parent] + (next() * 2.0 - 1.0) * OUTER_TURN
                val dist = max(OUTER_MIN + next() * (OUTER_MAX - OUTER_MIN), clear[parent] + houseClear + VILLAGE_GAP) + attempt * PLACE_STEP
                placed = candidate(angle, dist, p.dx, p.dz, dy, fit, k)
                val fromTemple = sqrt((placed.dx * placed.dx + placed.dz * placed.dz).toDouble())
                if (fromTemple >= templeReach + houseClear + VILLAGE_GAP && clearOf(placed, houseClear, out, clear)) angles.add(angle) else placed = null
            }
            if (placed != null) break
        }
        if (placed == null) continue
        out.add(placed)
        clear.add(houseClear)
    }
    return out
}

@Suppress("LongParameterList") // A polar offset from a parent, the scatter, the fit and the footprint index.
private fun candidate(angle: Double, dist: Double, fromX: Int, fromZ: Int, dy: Int, fit: Pair<Long, Int>, index: Int) =
    VillageHouse(fromX + (dist * cos(angle)).toInt(), dy, fromZ + (dist * sin(angle)).toInt(), fit.second, fit.first, index)

private fun clearOf(house: VillageHouse, houseClear: Double, others: List<VillageHouse>, clear: List<Double>): Boolean =
    others.indices.all { i ->
        val o = others[i]
        val dx = (o.dx - house.dx).toDouble()
        val dz = (o.dz - house.dz).toDouble()
        sqrt(dx * dx + dz * dz) >= houseClear + clear[i] + VILLAGE_GAP
    }

private fun FragmentSite.distanceTo(o: FragmentSite): Double {
    val dx = (x - o.x).toDouble()
    val dy = (y - o.y).toDouble()
    val dz = (z - o.z).toDouble()
    return sqrt(dx * dx + dy * dy + dz * dz)
}

/** True when a chain between two village members stays inside the link cap, by the conservative anchor estimate. */
fun villageEdgeFits(a: FragmentSite, b: FragmentSite): Boolean =
    !fragmentChainTooLong((a.distanceTo(b) - 2.0 * VILLAGE_ANCHOR_REACH).coerceAtLeast(0.0))

/** One key for an unordered couple of site seeds. */
fun villageEdgeKey(a: Long, b: Long): Long = hashOf(min(a, b), max(a, b))

/**
 * A spanning tree grown from the temple by the shortest edge that fits the cap, then the one shortest closing edge
 * that fits. Members the tree cannot reach get no edge, so [villageReach] leaves them out of the layout.
 */
fun villageEdges(sites: List<FragmentSite>, fits: (FragmentSite, FragmentSite) -> Boolean = ::villageEdgeFits): List<IntArray> {
    if (sites.size < 2) return emptyList()
    val root = sites.indexOfFirst { it.kind == SiteKind.TEMPLE }.coerceAtLeast(0)
    val inTree = BooleanArray(sites.size).also { it[root] = true }
    val edges = ArrayList<IntArray>()
    // Each round adds one member or stops; only sites.size - 1 members are outside the tree.
    for (round in 1 until sites.size) {
        var bestA = -1
        var bestB = -1
        var best = Double.MAX_VALUE
        for (a in sites.indices) {
            if (!inTree[a]) continue
            for (b in sites.indices) {
                if (inTree[b]) continue
                val d = sites[a].distanceTo(sites[b])
                if (d < best && fits(sites[a], sites[b])) {
                    best = d
                    bestA = a
                    bestB = b
                }
            }
        }
        if (bestB < 0) break
        inTree[bestB] = true
        edges.add(intArrayOf(bestA, bestB))
    }
    val used = edges.mapTo(HashSet()) { villageEdgeKey(sites[it[0]].seed, sites[it[1]].seed) }
    var loop: IntArray? = null
    var best = Double.MAX_VALUE
    for (a in sites.indices) for (b in a + 1 until sites.size) {
        if (!inTree[a] || !inTree[b] || villageEdgeKey(sites[a].seed, sites[b].seed) in used) continue
        val d = sites[a].distanceTo(sites[b])
        if (d < best && fits(sites[a], sites[b])) {
            best = d
            loop = intArrayOf(a, b)
        }
    }
    loop?.let(edges::add)
    return edges
}

/** The members that the tree reaches from the temple; the rest would hang alone. */
fun villageReach(sites: List<FragmentSite>, fits: (FragmentSite, FragmentSite) -> Boolean = ::villageEdgeFits): List<FragmentSite> {
    val edges = villageEdges(sites, fits)
    if (sites.size < 2) return sites
    val root = sites.indexOfFirst { it.kind == SiteKind.TEMPLE }.coerceAtLeast(0)
    val reached = BooleanArray(sites.size).also { it[root] = true }
    for (e in edges) {
        reached[e[0]] = true
        reached[e[1]] = true
    }
    return sites.filterIndexed { i, _ -> reached[i] }
}

/** The tree and loop as fragment pairs. */
fun villagePairs(sites: List<FragmentSite>): List<FragmentPair> =
    villageEdges(sites).map { e -> FragmentPair(FragmentEnd(sites[e[0]]), FragmentEnd(sites[e[1]])) }

/**
 * Edges that join the parts of a village again after a member is lost: the shortest fitting edge between two parts,
 * until one part is left or no edge fits. [edges] are seed couples that still hold; [refused] are edge keys that
 * failed before. At most [alive].size - 1 edges come back.
 */
fun relinkEdges(
    alive: List<FragmentSite>, edges: List<LongArray>, refused: Set<Long>,
    fits: (FragmentSite, FragmentSite) -> Boolean = ::villageEdgeFits,
): List<IntArray> {
    val index = HashMap<Long, Int>(alive.size * 2)
    for (i in alive.indices) index[alive[i].seed] = i
    val parent = IntArray(alive.size) { it }
    fun find(start: Int): Int {
        var i = start
        while (parent[i] != i) {
            parent[i] = parent[parent[i]]
            i = parent[i]
        }
        return i
    }
    fun join(a: Int, b: Int) {
        val ra = find(a)
        val rb = find(b)
        if (ra != rb) parent[max(ra, rb)] = min(ra, rb)
    }
    for (e in edges) {
        val a = index[e[0]] ?: continue
        val b = index[e[1]] ?: continue
        join(a, b)
    }
    val out = ArrayList<IntArray>()
    repeat(max(0, alive.size - 1)) {
        var bestA = -1
        var bestB = -1
        var best = Double.MAX_VALUE
        for (a in alive.indices) for (b in a + 1 until alive.size) {
            if (find(a) == find(b) || villageEdgeKey(alive[a].seed, alive[b].seed) in refused) continue
            val d = alive[a].distanceTo(alive[b])
            if (d < best && fits(alive[a], alive[b])) {
                best = d
                bestA = a
                bestB = b
            }
        }
        if (bestA < 0) return out
        join(bestA, bestB)
        out.add(intArrayOf(bestA, bestB))
    }
    return out
}
