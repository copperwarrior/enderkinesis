package org.shipwrights.enderkinesis.vine

import net.minecraft.core.BlockPos
import net.minecraft.network.FriendlyByteBuf
import org.joml.Matrix4dc
import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// A Ritual of Capturing strike as the server plans it and as each client draws it. Both lay a landed rope with
// StrikeRope.lay, so the drawn rope ends in the shape in which the real chain starts.

/** The ellipsoid round a box of half sizes h with semi-axes h * this holds the box's corners. */
private val WRAP_SCALE = sqrt(3.0)
/** Blocks of air between the ellipsoid and the hull box's corners. */
private const val WRAP_CLEARANCE = 1.0
private const val ARC_STEPS = 24
/** Points of the free stretch, from the ground to the first hull contact, both included. */
private const val FREE_POINTS = 9
/** Sag of the free stretch of a landed rope, as a share of its span. */
private const val LANDED_SAG = 0.012
private const val MAX_WRAP_POINTS = 256
private const val COORDINATES_EPS = 1e-9

private const val FLIGHT_BASE_SECONDS = 0.3
private const val FLIGHT_BLOCKS_PER_SECOND = 110.0
/** Share of the flight at which the tip reaches the hull; then it whips round it. */
internal const val STRIKE_REACH_SHARE = 0.55
// The slam: at this share of the flight the rope starts to drop flat, the tip last.
private const val SLAM_AT = 0.6
private const val SLAM_LAG = 0.18
private const val SLAM_TIME = 0.22
private const val ARCH_SHARE = 0.05
private const val ARCH_ON_HULL = 0.3
private const val WHIP_BLOCKS = 0.9
private const val WHIP_WAVES = 16.0
private const val WHIP_RATE = 26.0
private const val WHIP_CROSS_RATE = 0.9
private const val QUIVER_DECAY = 6.0
private const val QUIVER_RATE = 15.0
private const val QUIVER_MAX = 2.2
private const val QUIVER_SHARE = 0.035
private const val QUIVER_CROSS = 0.6
/** A last link shorter than this share of a link joins the link before it. */
private const val MIN_LAST_LINK = 0.25

/** The wrap ellipsoid round a ship's hull box, in shipyard space. */
internal class StrikeHull(val centre: Vector3dc, val radii: Vector3dc) {
    /** [point] in the scale where the ellipsoid is the unit sphere: tangents and great arcs map to tangents and arcs. */
    fun toUnit(point: Vector3dc, dest: Vector3d): Vector3d = dest.set(point).sub(centre).div(radii.x(), radii.y(), radii.z())

    fun fromUnit(unit: Vector3dc, dest: Vector3d): Vector3d = dest.set(unit).mul(radii).add(centre)

    companion object {
        fun of(centre: Vector3dc, half: Vector3dc) =
            StrikeHull(Vector3d(centre), Vector3d(half).mul(WRAP_SCALE).add(WRAP_CLEARANCE, WRAP_CLEARANCE, WRAP_CLEARANCE))
    }
}

/** The angle at the sphere's centre from a point [distance] out to its tangent on the unit sphere; 0 from inside. */
internal fun tangentAngle(distance: Double): Double = if (distance > 1.0) acos(1.0 / distance) else 0.0

/**
 * The wide route of a rope in flight, in shipyard space: from [from] on the tangent to the ellipsoid, then round it
 * toward the unit [side] (in ellipsoid scale) to [turn] radians from [from]'s own direction.
 */
internal class LooseArc(val from: Vector3dc, val side: Vector3dc, val turn: Double) {
    fun points(hull: StrikeHull, out: RopePath) {
        val a = hull.toUnit(from, Vector3d())
        val distance = a.length()
        if (distance > COORDINATES_EPS) a.div(distance)
        val start = min(tangentAngle(distance), turn)
        val p = Vector3d()
        out.clear()
        for (k in 0..ARC_STEPS) {
            val phi = start + (turn - start) * k / ARC_STEPS
            hull.fromUnit(p.set(a).mul(cos(phi)).fma(sin(phi), side), p)
            out.add(p.x, p.y, p.z)
        }
    }
}

/** A polyline with its length; the buffers are kept, so a rope laid each frame does not allocate. */
internal class RopePath {
    private var points = DoubleArray(0)
    private var along = DoubleArray(0)
    // The segment of the last [at]; samples mostly go forward.
    private var cursor = 0
    internal val scratch = Vector3d()
    var count = 0
        private set
    val length: Double get() = if (count == 0) 0.0 else along[count - 1]

    fun clear() {
        count = 0
        cursor = 0
    }

    fun add(x: Double, y: Double, z: Double) {
        if (along.size <= count) {
            along = along.copyOf(max(ARC_STEPS + 1, count * 2))
            points = points.copyOf(along.size * 3)
        }
        val k = count * 3
        points[k] = x; points[k + 1] = y; points[k + 2] = z
        along[count] = if (count == 0) 0.0 else {
            val dx = x - points[k - 3]; val dy = y - points[k - 2]; val dz = z - points[k - 1]
            along[count - 1] + sqrt(dx * dx + dy * dy + dz * dz)
        }
        count++
    }

    /** The share of the length from the start to point [index]. */
    fun shareOf(index: Int): Double = if (length > 0.0) along[index] / length else 0.0

    fun point(index: Int, dest: Vector3d): Vector3d = dest.set(points[index * 3], points[index * 3 + 1], points[index * 3 + 2])

    /** The point at [share] (0..1) of the length. */
    fun at(share: Double, dest: Vector3d): Vector3d {
        check(count >= 2) { "A rope path of $count points" }
        val d = share.coerceIn(0.0, 1.0) * length
        if (along[cursor] > d) cursor = 0
        while (cursor < count - 2 && along[cursor + 1] < d) cursor++
        val span = along[cursor + 1] - along[cursor]
        val t = if (span > 0.0) ((d - along[cursor]) / span).coerceIn(0.0, 1.0) else 0.0
        val k = cursor * 3
        return dest.set(
            points[k] + (points[k + 3] - points[k]) * t,
            points[k + 1] + (points[k + 4] - points[k + 1]) * t,
            points[k + 2] + (points[k + 5] - points[k + 2]) * t,
        )
    }

    fun toList(): List<Vector3dc> = List(count) { point(it, Vector3d()) }
}

/** The links VS lays along a path of [length]; its nodes are at even steps of the length. */
internal fun strikeLinks(length: Double, spacing: Double): Int = ceil(length / spacing).toInt().coerceAtLeast(1)

/** The trunk node where a branch at [split] of the trunk's length leaves it: never an end, which an anchor holds. */
internal fun splitNode(split: Double, links: Int): Int = (split * links).roundToInt().coerceIn(1, max(1, links - 1))

internal fun strikeFlight(length: Double): Double = FLIGHT_BASE_SECONDS + length / FLIGHT_BLOCKS_PER_SECOND

/**
 * One rope of a strike. A trunk has an [anchor] block; a branch has the index of its [trunk] and leaves it at [split]
 * of the trunk's landed length. [wrap] holds the landed rope from its first hull contact to its [latch], as shipyard
 * x, y, z triples. [start] and [flight] are seconds from the start of the strike.
 */
@Suppress("LongParameterList") // One synced rope: its vine, its two ends, its shape and its timing.
internal class StrikeRope(
    val vineId: Long, val width: Double, val anchor: VinePoint?, val trunk: Int, val split: Double, val latch: VinePoint,
    val loose: LooseArc, val wrap: DoubleArray, val start: Double, val flight: Double, val phase: Double,
    /** Blocks from the trunk's node to the first node of a branch: on top of it, their contacts push both apart. */
    val gap: Double,
) {
    init {
        require(validVineWidth(width)) { "Strike rope width $width" }
        require((anchor == null) == (trunk >= 0)) { "A strike rope needs an anchor or a trunk" }
        require(wrap.size >= 6 && wrap.size % 3 == 0 && wrap.size <= MAX_WRAP_POINTS * 3) { "Strike rope wrap of ${wrap.size}" }
        require(start >= 0.0 && start.isFinite() && flight > 0.0 && flight.isFinite()) { "Strike rope flight $start $flight" }
    }

    val isTrunk: Boolean get() = trunk < 0
    val spacing: Double get() = lightVineSpacing(width)
    val lands: Double get() = start + flight

    /** Lays the landed rope in the world into [path], from [from] (its anchor, or the trunk's node now) to the latch. */
    fun lay(from: Vector3dc, shipToWorld: Matrix4dc, path: RopePath) {
        path.clear()
        val contact = shipToWorld.transformPosition(path.scratch.set(wrap[0], wrap[1], wrap[2]))
        val span = from.distance(contact)
        val lead = if (span > gap * 2) gap / span else 0.0
        val sag = span * LANDED_SAG
        for (i in 0 until FREE_POINTS) {
            val t = i / (FREE_POINTS - 1.0)
            val s = lead + (1.0 - lead) * t
            path.add(
                from.x() + (contact.x - from.x()) * s,
                from.y() + (contact.y - from.y()) * s - 4.0 * sag * t * (1.0 - t),
                from.z() + (contact.z - from.z()) * s,
            )
        }
        for (k in 3 until wrap.size step 3) {
            val p = shipToWorld.transformPosition(path.scratch.set(wrap[k], wrap[k + 1], wrap[k + 2]))
            path.add(p.x, p.y, p.z)
        }
    }
}

/** The share of a path from [StrikeRope.lay] that hangs free, from the start to the first hull contact. */
internal val RopePath.freeShare: Double get() = shareOf(FREE_POINTS - 1)

/** A strike as the clients get it. */
internal class StrikeRecipe(val id: Long, val shipId: Long, val hull: StrikeHull, val ropes: List<StrikeRope>) {
    init {
        for ((i, rope) in ropes.withIndex()) {
            require(rope.trunk < i && (rope.isTrunk || ropes[rope.trunk].isTrunk)) { "Strike branch $i has trunk ${rope.trunk}" }
        }
    }
}

private fun ease(x: Double): Double {
    val t = x.coerceIn(0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)
}

/**
 * The drawn shape of one [rope]: the tip flies to the hull with the rope in a whip behind it, goes round the hull on
 * the loose arc, and the rope slams down flat into its landed shape, where the free stretch quivers out.
 */
internal class StrikeShape(val rope: StrikeRope, hull: StrikeHull) {
    /** World x, y, z triples of the last [fill]. */
    var nodes = DoubleArray(0)
        private set
    var count = 0
        private set
    /** Links of the landed rope, taken once, so the nodes keep their place on the rope while it flies. */
    var links = 0
        private set
    val restLength: Double get() = path.length
    private val path = RopePath()
    private val arc = RopePath().also { rope.loose.points(hull, it) }
    private val flat = Vector3d()
    private val wide = Vector3d()
    private val end = Vector3d()

    // The pose of this fill: ages in seconds, shares of the flight and of the rope.
    private var age = 0.0
    private var flown = 0.0
    private var grown = 0.0
    private var free = 0.0

    val landed: Boolean get() = count > 0 && flown >= 1.0

    /** Shows nothing until the next [fill]. */
    fun hide() {
        count = 0
    }

    /** Fills [nodes] for [seconds] into the strike; [count] is under 2 before the rope shows. */
    fun fill(seconds: Double, from: Vector3dc, shipToWorld: Matrix4dc) {
        count = 0
        age = seconds - rope.start
        if (age <= 0.0) return
        rope.lay(from, shipToWorld, path)
        if (links == 0) {
            links = strikeLinks(path.length, rope.spacing)
            nodes = DoubleArray((links + 1) * 3)
        }
        free = path.freeShare.coerceIn(COORDINATES_EPS, 1.0 - COORDINATES_EPS)
        flown = min(1.0, age / rope.flight)
        grown = if (flown < STRIKE_REACH_SHARE) flown / STRIKE_REACH_SHARE * free
        else free + (1.0 - free) * (flown - STRIKE_REACH_SHARE) / (1.0 - STRIKE_REACH_SHARE)
        for (i in 0 until links) {
            val s = i.toDouble() / links
            if (s >= grown - MIN_LAST_LINK / links) break
            node(s, shipToWorld)
        }
        node(grown, shipToWorld)
        // The joint draws a branch's end on the trunk's node, as the renderer does for a joined vine.
        if (!rope.isTrunk) { nodes[0] = from.x(); nodes[1] = from.y(); nodes[2] = from.z() }
    }

    /** The point where a branch at [split] leaves this rope now, or its tip while it is shorter. */
    fun splitPoint(split: Double, dest: Vector3d): Vector3d {
        check(count > 0) { "A trunk that does not show has no split" }
        val k = min(splitNode(split, links), count - 1) * 3
        return dest.set(nodes[k], nodes[k + 1], nodes[k + 2])
    }

    private fun node(s: Double, shipToWorld: Matrix4dc) {
        path.at(s, flat)
        val onHull = s > free
        // How far along its own stretch the node is, from the hull contact: -1 at the start, 1 at the tip.
        val behind = if (onHull) (s - free) / (1.0 - free) else (s - free) / free
        val down = if (flown >= 1.0) 1.0 else ease((flown - SLAM_AT - behind * SLAM_LAG) / SLAM_TIME)
        if (down < 1.0) {
            if (onHull) {
                shipToWorld.transformPosition(arc.at(behind, wide))
            } else {
                shipToWorld.transformPosition(arc.point(0, end))
                path.point(0, wide).lerp(end, s / free)
            }
            wide.lerp(flat, down, flat)
        }
        if (flown < 1.0) whip(s, if (onHull) 1.0 - down else 1.0, onHull) else if (!onHull) quiver(s / free)
        val k = count++ * 3
        nodes[k] = flat.x; nodes[k + 1] = flat.y; nodes[k + 2] = flat.z
    }

    /** Lifts the rope into an arch and runs a wave down it from the tip; [loose] falls to 0 as the rope lies on the hull. */
    private fun whip(s: Double, loose: Double, onHull: Boolean) {
        val fly = (1.0 - flown) * min(1.0, grown * 5.0) * loose
        val toTip = min(1.0, s / max(grown, 0.01))
        val wave = s * WHIP_WAVES - age * WHIP_RATE + rope.phase
        val swing = fly * WHIP_BLOCKS * min(1.0, toTip * 2.0) * min(1.0, grown * 3.0)
        flat.y += sin(PI * toTip) * fly * path.length * ARCH_SHARE * (if (onHull) ARCH_ON_HULL else 1.0)
        flat.x += sin(wave) * swing
        flat.z += cos(wave * WHIP_CROSS_RATE) * swing
    }

    /** The free stretch rings after the slam; zero at the landing and soon after it, so the real chain takes over at rest. */
    private fun quiver(share: Double) {
        val after = age - rope.flight
        val swing = exp(-QUIVER_DECAY * after) * sin(QUIVER_RATE * after) * sin(PI * share) *
            min(QUIVER_MAX, path.length * QUIVER_SHARE)
        flat.y += swing
        flat.z += swing * QUIVER_CROSS
    }
}

internal fun FriendlyByteBuf.writeStrike(strike: StrikeRecipe) {
    writeLong(strike.id)
    writeLong(strike.shipId)
    val centre = strike.hull.centre
    writeDouble(centre.x()); writeDouble(centre.y()); writeDouble(centre.z())
    writeOffset(strike.hull.radii, ORIGIN)
    writeVarInt(strike.ropes.size)
    for (rope in strike.ropes) writeRope(rope, centre)
}

internal fun FriendlyByteBuf.readStrike(): StrikeRecipe {
    val id = readLong()
    val shipId = readLong()
    val centre = Vector3d(readDouble(), readDouble(), readDouble())
    val radii = readOffset(ORIGIN)
    require(centre.isFinite && radii.isFinite && radii.x > 0 && radii.y > 0 && radii.z > 0) { "Bad Woggak Vine strike hull" }
    val count = readVarInt()
    require(count in 1..MAX_STRIKE_ROPES) { "Bad Woggak Vine strike of $count ropes" }
    return StrikeRecipe(id, shipId, StrikeHull(centre, radii), List(count) { readRope(centre) })
}

// Shipyard coordinates are too large for floats, so points go as float offsets from the hull centre.
private val ORIGIN: Vector3dc = Vector3d()

private fun FriendlyByteBuf.writeOffset(p: Vector3dc, origin: Vector3dc) {
    writeFloat((p.x() - origin.x()).toFloat()); writeFloat((p.y() - origin.y()).toFloat()); writeFloat((p.z() - origin.z()).toFloat())
}

private fun FriendlyByteBuf.readOffset(origin: Vector3dc): Vector3d =
    Vector3d(readFloat().toDouble(), readFloat().toDouble(), readFloat().toDouble()).add(origin)

private fun FriendlyByteBuf.writeRope(rope: StrikeRope, centre: Vector3dc) {
    writeLong(rope.vineId)
    writeDouble(rope.width)
    writeVarInt(rope.trunk + 1)
    rope.anchor?.let { writePoint(it) }
    writeDouble(rope.split)
    writePoint(rope.latch)
    writeOffset(rope.loose.from, centre)
    writeOffset(rope.loose.side, ORIGIN)
    writeDouble(rope.loose.turn)
    writeVarInt(rope.wrap.size / 3)
    for (k in rope.wrap.indices step 3) writeOffset(Vector3d(rope.wrap[k], rope.wrap[k + 1], rope.wrap[k + 2]), centre)
    writeDouble(rope.start); writeDouble(rope.flight); writeDouble(rope.phase); writeDouble(rope.gap)
}

private fun FriendlyByteBuf.readRope(centre: Vector3dc): StrikeRope {
    val id = readLong()
    val width = readDouble()
    val trunk = readVarInt() - 1
    val anchor = if (trunk < 0) readPoint() else null
    val split = readDouble()
    val latch = readPoint()
    val loose = LooseArc(readOffset(centre), readOffset(ORIGIN), readDouble())
    val points = readVarInt()
    require(points in 2..MAX_WRAP_POINTS) { "Bad Woggak Vine strike wrap of $points points" }
    val wrap = DoubleArray(points * 3)
    for (i in 0 until points) readOffset(centre).let { wrap[i * 3] = it.x; wrap[i * 3 + 1] = it.y; wrap[i * 3 + 2] = it.z }
    return StrikeRope(id, width, anchor, trunk, split, latch, loose, wrap, readDouble(), readDouble(), readDouble(), readDouble())
}

private fun FriendlyByteBuf.writePoint(point: VinePoint) {
    writeLong(point.block.asLong())
    writeDouble(point.local.x()); writeDouble(point.local.y()); writeDouble(point.local.z())
    writeBoolean(point.shipId != null)
    point.shipId?.let { writeLong(it) }
}

private fun FriendlyByteBuf.readPoint(): VinePoint {
    val block = BlockPos.of(readLong())
    val local = Vector3d(readDouble(), readDouble(), readDouble())
    return VinePoint(block, local, if (readBoolean()) readLong() else null)
}
