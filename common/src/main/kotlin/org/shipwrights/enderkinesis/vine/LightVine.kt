package org.shipwrights.enderkinesis.vine

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import org.joml.Vector3d
import org.joml.primitives.AABBd
import org.valkyrienskies.core.api.chains.ServerChain
import org.valkyrienskies.mod.common.getShipsIntersecting

// A light vine is an ordinary Woggak Vine with long links, so it costs fewer particles. Each long link counts as
// several fine links of about VINE_TARGET_SPACING, so cuts, fire, leaves and the drawn rope stay as on a normal vine.

/**
 * Blocks of air between two nodes of a light vine: the tuning value for particle count against shape. Under 1.0 no
 * link lies through a block-thick wall or mast; the rest is room for the solver's stretch, which let one through at 0.95.
 */
internal const val LIGHT_VINE_GAP = 0.9
private const val MIN_KNOT_GAP = 1e-3

internal fun lightVineSpacing(width: Double): Double = LIGHT_VINE_GAP + 2 * vineParticleRadius(width)

/** Fine links in one chain link of a vine with [spacing]; 1 for worldgen and player-made vines. */
internal fun fineParts(spacing: Double): Int =
    if (spacing > WORLDGEN_VINE_SPACING) (spacing / VINE_TARGET_SPACING).roundToInt() else 1

internal val WoggakVine.parts: Int get() = fineParts(spacing)

/**
 * The fine links that VS [broken] links lose. A lone break costs one fine link, as on a normal vine; a run of breaks
 * goes whole, so a shattered vine does not leave a chain for each node.
 */
internal fun fineBreaks(broken: Set<Int>, parts: Int): Set<Int> {
    if (parts == 1 || broken.isEmpty()) return broken
    val out = HashSet<Int>()
    for (link in broken) {
        if (link - 1 in broken || link + 1 in broken) for (j in 0 until parts) out.add(link * parts + j)
        else out.add(link * parts + parts / 2)
    }
    return out
}

/** Node values (x, y, z triples) of [count] chain nodes at the fine nodes between them. */
internal fun DoubleArray.toFine(count: Int, parts: Int, out: DoubleArray = DoubleArray(((count - 1) * parts + 1) * 3)): DoubleArray {
    require(count >= 2) { "A chain of $count nodes" }
    // From the end, so [out] can be this array.
    for (i in (count - 1) * parts downTo 0) {
        val link = min(i / parts, count - 2)
        val u = (i - link * parts).toDouble() / parts
        for (a in 0..2) {
            val from = this[link * 3 + a]
            out[i * 3 + a] = from + (this[link * 3 + 3 + a] - from) * u
        }
    }
    return out
}

/**
 * The point [u] of the way from [src] offset [k] to [next] on a centripetal Catmull-Rom curve, into [dest] at [out]. A
 * missing neighbour (-1) in [before] or [after] is mirrored, so the curve stays straight there.
 */
@Suppress("LongParameterList") // Four points, the fraction along and the output slot.
internal fun curvePoint(src: DoubleArray, before: Int, k: Int, next: Int, after: Int, u: Double, dest: DoubleArray, out: Int) {
    val g1 = src.knotGap(k, next)
    val t1 = if (before >= 0) src.knotGap(before, k) else g1
    val t2 = t1 + g1
    val t3 = t2 + if (after >= 0) src.knotGap(next, after) else g1
    val t = t1 + u * g1
    for (a in 0..2) {
        val p1 = src[k + a]
        val p2 = src[next + a]
        val p0 = if (before >= 0) src[before + a] else 2 * p1 - p2
        val p3 = if (after >= 0) src[after + a] else 2 * p2 - p1
        val a1 = ((t1 - t) * p0 + t * p1) / t1
        val a2 = ((t2 - t) * p1 + (t - t1) * p2) / g1
        val a3 = ((t3 - t) * p2 + (t - t2) * p3) / (t3 - t2)
        val b1 = ((t2 - t) * a1 + t * a2) / t2
        val b2 = ((t3 - t) * a2 + (t - t1) * a3) / (t3 - t1)
        dest[out + a] = ((t2 - t) * b1 + (t - t1) * b2) / g1
    }
}

private fun DoubleArray.knotGap(a: Int, b: Int): Double = max(MIN_KNOT_GAP, sqrt(gap(a, b)))

private fun DoubleArray.gap(a: Int, b: Int): Double {
    val dx = this[b] - this[a]; val dy = this[b + 1] - this[a + 1]; val dz = this[b + 2] - this[a + 2]
    return sqrt(dx * dx + dy * dy + dz * dz)
}

/** Lays the fine nodes of a light vine: a curve through its chain nodes that goes round the block edges they span. */
internal class FineRope {
    /** The result of the last [lay], as world x, y, z triples; can be longer than the rope. */
    var nodes = DoubleArray(0)
        private set
    // The chain nodes, then the bend point of each link.
    private var knots = DoubleArray(0)
    private var bent = BooleanArray(0)
    private val at = Vector3d()

    /** Lays [count] chain nodes of [p]; [broken] has a flag for each fine link. Returns the fine node count. */
    fun lay(p: DoubleArray, count: Int, parts: Int, broken: BooleanArray?, bends: VineBends?): Int {
        require(count >= 2 && parts >= 1) { "A rope of $count nodes in $parts parts" }
        val links = count - 1
        val total = links * parts + 1
        if (nodes.size < total * 3) nodes = DoubleArray(total * 3)
        if (knots.size < (count + links) * 3) { knots = DoubleArray((count + links) * 3); bent = BooleanArray(links) }
        System.arraycopy(p, 0, knots, 0, count * 3)
        for (i in 0 until links) {
            bent[i] = !isBroken(broken, i, parts) && bends != null && bends.bend(i, p, at)
            if (bent[i]) knots.put((count + i) * 3, at)
        }
        for (i in 0 until links) layLink(i, count, parts, broken)
        val last = links * 3
        for (a in 0..2) nodes[(total - 1) * 3 + a] = p[last + a]
        return total
    }

    private fun layLink(i: Int, count: Int, parts: Int, broken: BooleanArray?) {
        val k = i * 3
        val first = i * parts * 3
        if (bent[i]) return layBent(k, (count + i) * 3, first, parts)
        val cut = isBroken(broken, i, parts)
        val before = if (cut || i == 0 || isBroken(broken, i - 1, parts)) -1 else if (bent[i - 1]) (count + i - 1) * 3 else k - 3
        val after = if (cut || i == count - 2 || isBroken(broken, i + 1, parts)) -1 else if (bent[i + 1]) (count + i + 1) * 3 else k + 6
        for (j in 0 until parts) curvePoint(knots, before, k, k + 3, after, j.toDouble() / parts, nodes, first + j * 3)
    }

    /** Straight to the bend and on: the rope lies flat on both faces there. One fine node takes the bend itself. */
    private fun layBent(k: Int, bend: Int, first: Int, parts: Int) {
        val toBend = knots.gap(k, bend)
        val whole = toBend + knots.gap(bend, k + 3)
        val at = (toBend / whole * parts).roundToInt().coerceIn(1, max(1, parts - 1))
        for (j in 0 until parts) {
            val from = if (j < at) k else bend
            val to = if (j < at) bend else k + 3
            val u = if (j < at) j.toDouble() / at else (j - at).toDouble() / (parts - at)
            for (a in 0..2) nodes[first + j * 3 + a] = knots[from + a] + (knots[to + a] - knots[from + a]) * u
        }
    }

    private fun isBroken(broken: BooleanArray?, link: Int, parts: Int): Boolean = broken != null && broken[link * parts + parts / 2]

    private fun DoubleArray.put(k: Int, v: Vector3d) {
        this[k] = v.x; this[k + 1] = v.y; this[k + 2] = v.z
    }
}

/**
 * The fine nodes of [vine], whose [count] chain nodes are [p], for a new chain: laid straight, a long link would put
 * its new nodes inside the hull that it goes round. Returns [p] for a normal vine.
 */
internal fun ServerLevel.fineNodes(vine: WoggakVine, p: DoubleArray, count: Int): DoubleArray {
    val parts = vine.parts
    if (parts == 1) return p
    val box = AABBd(p[0], p[1], p[2], p[0], p[1], p[2])
    for (n in 1 until count) box.union(p[n * 3], p[n * 3 + 1], p[n * 3 + 2])
    val held = vine.end.point?.shipId ?: vine.start.point?.shipId
    val ship = getShipsIntersecting(box).let { ships -> ships.firstOrNull { it.id == held } ?: ships.firstOrNull() }
    val bends = VineBends(vine.width) { pos ->
        chunkSource.getChunkNow(SectionPos.blockToSectionCoord(pos.x), SectionPos.blockToSectionCoord(pos.z))
            ?.getBlockState(pos)?.getCollisionShape(this, pos)
    }
    bends.moveTo(ship?.worldToShip, ship?.shipToWorld, 0L)
    return FineRope().run {
        check(lay(p, count, parts, null, bends) * 3 == nodes.size) { "Fine nodes of Woggak Vine ${vine.id}" }
        nodes
    }
}

/** The velocities that go with [fineNodes]; null when one is not finite. */
internal fun ServerLevel.fineVelocities(vine: WoggakVine, chain: ServerChain, count: Int): DoubleArray? =
    nodeVelocities(chain, count)?.let { if (vine.parts == 1) it else it.toFine(count, vine.parts) }
