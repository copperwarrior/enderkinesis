package org.shipwrights.enderkinesis.worldgen.fragment

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.world.level.block.FaceAttachedHorizontalDirectionalBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.AttachFace
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.body.GREAT_CHAIN_MAX_LINKS
import org.shipwrights.enderkinesis.body.GreatChainLinkMeasure
import org.shipwrights.enderkinesis.body.GREAT_CHAIN_LINK_MASS
import org.shipwrights.enderkinesis.body.GREAT_CHAIN_STAPLE_MASS
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.body.greatChainLayPitch
import org.shipwrights.enderkinesis.body.greatChainLeastLinks
import org.shipwrights.enderkinesis.registry.EKBlocks

/** A fragment chain hanging at rest is this many times as long as the straight anchor-to-anchor line. */
const val FRAGMENT_CHAIN_HANG = 1.1

/** The lay counts links at [greatChainLayPitch], but they hang at the wider maxPitch, so the lay slack is smaller. */
val FRAGMENT_CHAIN_SLACK: Double get() = FRAGMENT_CHAIN_HANG * greatChainLayPitch / GreatChainLinkMeasure.maxPitch

/** Extra on the chain share when concretions are counted: swing and contact loads on top of the weight at rest. */
private const val CHAIN_LOAD_MARGIN = 1.5

/** One side of a fragment chain: its site, and its ship and shipyard anchor pos once the fragment is built. */
class FragmentEnd(val site: FragmentSite) {
    var shipId = NO_SHIP
    var anchor: BlockPos? = null

    /** Shipyard floor cell above the anchor's host, where a walker steps onto the chain; null off the deck. */
    var stepOff: BlockPos? = null

    /** World centre of the anchor when it was placed; the ship drifts later, so a loaded ship's live pose wins. */
    val anchorWorld = Vector3d()

    fun save(): CompoundTag = CompoundTag().apply {
        put("Site", site.save())
        putLong("Ship", shipId)
        anchor?.let { putLong("Anchor", it.asLong()) }
        stepOff?.let { putLong("StepOff", it.asLong()) }
        putDouble("WorldX", anchorWorld.x)
        putDouble("WorldY", anchorWorld.y)
        putDouble("WorldZ", anchorWorld.z)
    }

    companion object {
        fun load(tag: CompoundTag): FragmentEnd = FragmentEnd(FragmentSite.load(tag.getCompound("Site"))).apply {
            shipId = tag.getLong("Ship")
            anchor = if (tag.contains("Anchor")) BlockPos.of(tag.getLong("Anchor")) else null
            stepOff = if (tag.contains("StepOff")) BlockPos.of(tag.getLong("StepOff")) else null
            anchorWorld.set(tag.getDouble("WorldX"), tag.getDouble("WorldY"), tag.getDouble("WorldZ"))
        }
    }
}

/** Fresh anchor cells a blocked village chain may take before its edge is refused. */
const val VILLAGE_REANCHORS = 4

/** Two fragments of one cluster that a Great Chain joins once both ships are built. */
class FragmentPair(val a: FragmentEnd, val b: FragmentEnd) {
    /** The chain will not be laid; the worldgen anchors come off, then the pair goes. */
    var strip = false

    /** A village edge made after its ships were built: its anchors go on in [VillageLinks.placeLateAnchors]. */
    var late = false

    /** A village chain that is laid. It stays in the list as the record of its step-off cells. */
    var laid = false

    /** Times a blocked village chain took fresh anchor cells; past [VILLAGE_REANCHORS] the pair is stripped. */
    var reanchors = 0

    /** The village of both ends, or 0. */
    val village: Long get() = a.site.village

    /** Crepusculights that hang on a village chain: 0, 1 or 2, fixed by the two site seeds. */
    val lamps: Int get() = if (village == 0L) 0 else Math.floorMod(villageEdgeKey(a.site.seed, b.site.seed), VILLAGE_MAX_LAMPS + 1)

    fun endOf(seed: Long): FragmentEnd? = when (seed) {
        a.site.seed -> a
        b.site.seed -> b
        else -> null
    }

    fun otherOf(end: FragmentEnd): FragmentEnd = if (end === a) b else a

    fun save(): CompoundTag = CompoundTag().apply {
        put("A", a.save())
        put("B", b.save())
        putBoolean("Strip", strip)
        putBoolean("Late", late)
        putBoolean("Laid", laid)
        putInt("Reanchors", reanchors)
    }

    companion object {
        fun load(tag: CompoundTag) = FragmentPair(FragmentEnd.load(tag.getCompound("A")), FragmentEnd.load(tag.getCompound("B"))).apply {
            strip = tag.getBoolean("Strip")
            late = tag.getBoolean("Late")
            laid = tag.getBoolean("Laid")
            reanchors = tag.getInt("Reanchors")
        }
    }
}

private fun FragmentSite.distSq(other: FragmentSite): Long {
    val dx = (x - other.x).toLong()
    val dy = (y - other.y).toLong()
    val dz = (z - other.z).toLong()
    return dx * dx + dy * dy + dz * dz
}

/** Each site with its nearest other site of the cluster, one pair for each unordered couple. Ties go to the lower index. */
fun clusterPairs(sites: List<FragmentSite>): List<FragmentPair> {
    if (sites.size < 2) return emptyList()
    val out = ArrayList<FragmentPair>()
    val seen = HashSet<Long>()
    for (i in sites.indices) {
        var nearest = -1
        var best = Long.MAX_VALUE
        for (j in sites.indices) {
            if (j == i) continue
            val d = sites[i].distSq(sites[j])
            if (d < best) {
                best = d
                nearest = j
            }
        }
        val lo = min(i, nearest)
        val hi = max(i, nearest)
        if (seen.add(lo.toLong() * sites.size + hi)) out.add(FragmentPair(FragmentEnd(sites[lo]), FragmentEnd(sites[hi])))
    }
    return out
}

const val VILLAGE_MAX_LAMPS = 2

/** Links that a chain of [links] links carries [count] lamps under: the middle for one, the thirds for two. */
fun lampLinks(count: Int, links: Int): IntArray {
    require(count >= 0 && links >= 0)
    if (links == 0) return IntArray(0)
    return IntArray(count) { i -> (links * (i + 1) / (count + 1)).coerceIn(0, links - 1) }
}

/**
 * Kg that the chains of [pairs] hang on the fragment with [seed]: half of each chain, half of its lamps at [lampKg]
 * each, and one staple, with margin. The site centres are further apart than the anchors, so the estimate is high.
 */
fun chainLoadOn(pairs: List<FragmentPair>, seed: Long, lampKg: Double = 0.0): Double {
    var kg = 0.0
    for (pair in pairs) {
        val end = pair.endOf(seed) ?: continue
        val links = greatChainLeastLinks(sqrt(end.site.distSq(pair.otherOf(end).site).toDouble()), FRAGMENT_CHAIN_SLACK)
        kg += links * GREAT_CHAIN_LINK_MASS / 2.0 + pair.lamps * lampKg / 2.0 + GREAT_CHAIN_STAPLE_MASS
    }
    return kg * CHAIN_LOAD_MARGIN
}

/** The unit of a fragment cluster that is only itself. Seeds come from the world seed, so the key is stable. */
fun fragmentUnitKey(seed: Long): String = "ygann_fragment:$seed"

/**
 * The unit key of each site: sites that [pairs] join, directly or through others, share one unit, keyed by the
 * lowest seed among them. Pairs whose ends are not in [sites] are ignored.
 */
fun fragmentUnitKeys(sites: List<FragmentSite>, pairs: List<FragmentPair>): Map<Long, String> {
    val index = HashMap<Long, Int>(sites.size * 2)
    for (i in sites.indices) index[sites[i].seed] = i
    val parent = IntArray(sites.size) { it }
    // Path halving bounds each find by the site count; no recursion.
    fun find(start: Int): Int {
        var i = start
        while (parent[i] != i) {
            parent[i] = parent[parent[i]]
            i = parent[i]
        }
        return i
    }
    for (pair in pairs) {
        val a = index[pair.a.site.seed] ?: continue
        val b = index[pair.b.site.seed] ?: continue
        val ra = find(a)
        val rb = find(b)
        if (ra != rb) parent[maxOf(ra, rb)] = minOf(ra, rb)
    }
    val lowest = HashMap<Int, Long>()
    for (i in sites.indices) {
        val root = find(i)
        val seed = sites[i].seed
        lowest[root] = lowest[root]?.let { minOf(it, seed) } ?: seed
    }
    val out = HashMap<Long, String>(sites.size * 2)
    for (i in sites.indices) out[sites[i].seed] = fragmentUnitKey(lowest.getValue(find(i)))
    return out
}

/** Hook-to-hook length of [links] hanging at rest: an end bar in each staple hole, bars touching between links. */
fun chainHangingLength(links: Int): Double {
    require(links >= 1) { "links $links" }
    val m = GreatChainLinkMeasure
    return 2.0 * m.barToCentre + (links - 1) * m.maxPitch
}

/** True when a chain between anchor centres [distance] apart needs more links than a Great Chain may have. */
fun fragmentChainTooLong(distance: Double): Boolean = when {
    // A NaN pose comes from a broken ship; link() decides for it.
    distance.isNaN() -> false
    distance == Double.POSITIVE_INFINITY -> true
    else -> greatChainLeastLinks(distance.coerceAtLeast(0.0), FRAGMENT_CHAIN_SLACK) > GREAT_CHAIN_MAX_LINKS
}

/** No block of the fragment at [site] is further than this from the site centre, at any yaw. */
fun fragmentReach(site: FragmentSite): Double {
    val outline = FragmentOutline(site.seed, site.radius.toDouble())
    val up = max(outline.maxDepth, FragmentHarvest.MAX_HEADROOM).toDouble()
    return sqrt(2.0 * outline.reach * outline.reach + up * up)
}

/** An anchor in the empty grid cell ([x], [y], [z]); [out] points away from its host block. The cell may be just outside the grid. */
class AnchorSpot(val x: Int, val y: Int, val z: Int, val out: Direction)

/**
 * The anchor spot on the outer face that is furthest along [toward] (grid axes). Faces that look most along [toward]
 * go first. The cells in front of the anchor are empty to the grid edge, and the anchor keeps off each concretion.
 */
fun FragmentGrid.pickAnchorSpot(toward: Vector3dc, avoid: List<ConcretionSpot>, isHost: (Int, Direction) -> Boolean): AnchorSpot? {
    val outside = outsideAir()
    val faces = Direction.entries.sortedByDescending { it.stepX * toward.x() + it.stepY * toward.y() + it.stepZ * toward.z() }
    for (face in faces) {
        var best: AnchorSpot? = null
        var bestScore = Double.NEGATIVE_INFINITY
        for (i in cells.indices) {
            val x = xOf(i) + face.stepX
            val y = yOf(i) + face.stepY
            val z = zOf(i) + face.stepZ
            if (!isOutside(outside, x, y, z) || !isHost(i, face)) continue
            if (!clearAhead(x, y, z, face) || nearConcretion(avoid, x, y, z)) continue
            val score = x * toward.x() + y * toward.y() + z * toward.z()
            if (score > bestScore) {
                bestScore = score
                best = AnchorSpot(x, y, z, face)
            }
        }
        if (best != null) return best
    }
    return null
}

/** Bounded by the grid size along [face]. */
internal fun FragmentGrid.clearAhead(x: Int, y: Int, z: Int, face: Direction): Boolean {
    var cx = x + face.stepX
    var cy = y + face.stepY
    var cz = z + face.stepZ
    while (inside(cx, cy, cz)) {
        if (cells[index(cx, cy, cz)] != CELL_EMPTY) return false
        cx += face.stepX
        cy += face.stepY
        cz += face.stepZ
    }
    return true
}

// A concretion sits half in the air cell in front of its host; a link there would start inside its body.
internal fun FragmentGrid.nearConcretion(avoid: List<ConcretionSpot>, x: Int, y: Int, z: Int): Boolean = avoid.any { s ->
    abs(xOf(s.cell) + s.outX - x) <= 1 && abs(yOf(s.cell) + s.outY - y) <= 1 && abs(zOf(s.cell) + s.outZ - z) <= 1
}

/** A wall anchor faces [out]; a floor or ceiling anchor turns its top bar along the larger horizontal part of [toward]. */
fun greatChainAnchorState(out: Direction, toward: Vector3dc): BlockState {
    val base = EKBlocks.GREAT_CHAIN_ANCHOR.get().defaultBlockState()
    val horizontal = if (abs(toward.x()) >= abs(toward.z())) {
        if (toward.x() >= 0.0) Direction.EAST else Direction.WEST
    } else {
        if (toward.z() >= 0.0) Direction.SOUTH else Direction.NORTH
    }
    val (face, facing) = when (out) {
        Direction.UP -> AttachFace.FLOOR to horizontal
        Direction.DOWN -> AttachFace.CEILING to horizontal
        else -> AttachFace.WALL to out
    }
    return base
        .setValue(FaceAttachedHorizontalDirectionalBlock.FACE, face)
        .setValue(FaceAttachedHorizontalDirectionalBlock.FACING, facing)
}
