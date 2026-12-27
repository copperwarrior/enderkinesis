package org.shipwrights.enderkinesis.vine

import java.util.Random
import net.minecraft.core.Direction
import org.joml.Matrix4dc
import org.joml.Vector2d
import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

// The plan of a Ritual of Capturing strike: where each vine starts, how it lies round the hull, and when it flies.

internal const val STRIKE_VINES = 16
/** Blocks from the ship's centre in which a direction must meet a block. */
internal const val STRIKE_RANGE = 64.0
/** Directions that one strike may draw in all; a missed one is drawn again until these run out. */
internal const val STRIKE_TRIES = 512
private const val BEAT_SECONDS = 0.3
private const val BEAT_JITTER = 0.06
/** The beat of each vine in ring order, so each beat takes vines from all sides. */
private val CROSSFIRE = intArrayOf(0, 2, 1, 3)

internal const val MIN_TRUNK_PX = 4
internal const val MAX_TRUNK_PX = 6
private const val MIN_BRANCH_PX = 2
/** How far a trunk's end can turn from straight across the ship. */
private const val TRUNK_SPREAD = 1.7
private const val MIN_TRUNK_WRAP = 0.6
/** Under half a turn: the plane of a wrap has no side past the point opposite its start. */
private const val MAX_TURN = PI - 0.05
private const val BRANCH_TURN_JITTER = 0.5
private const val BRANCH_LATE_SECONDS = 0.08
private const val BRANCH_LATE_SPREAD = 0.12
private const val BRANCH_GAP = 0.02

/** A branch leaves at [at] of the trunk's free stretch, wraps up to [wrap] radians, and has [thickness] of its width. */
internal class StrikeBranch(val at: Double, val wrap: Double, val thickness: Double)

internal val STRIKE_BRANCHES = listOf(StrikeBranch(0.3, 1.7, 0.7), StrikeBranch(0.6, 1.3, 0.55))
internal val MAX_STRIKE_ROPES = STRIKE_VINES * (1 + STRIKE_BRANCHES.size)

/** Shares of the wanted wrap to try when a full one meets terrain or another latch. */
private val WRAP_SHARES = doubleArrayOf(1.0, 0.75, 0.5, 0.25)
/** Blocks of the wrap between two looks at the hull. */
private const val LOOK_STEP = 0.5
private const val MIN_LOOKS = 8
private const val MAX_LOOKS = 96
/** Hull blocks that the looks missed and a route may take in after. */
private const val MAX_REFINES = 8
/** Air between the rope's face and the hull, so its nodes start with no contact. */
private const val HULL_AIR = 0.03
/** Two pinned nodes nearer than this would push on each other while their pins hold them; VS then blows up. */
internal const val MIN_LATCH_GAP = 0.6
private const val MIN_FREE_STRETCH = 0.5
private const val MIN_POINT_GAP = 1e-3
private const val PLAN_EPS = 1e-9

/** A hull block that a look met: the latch point on its [face], and the box of its shape. In shipyard space. */
internal class HullHit(val latch: VinePoint, val face: Direction, val boxMin: Vector3dc, val boxMax: Vector3dc)

/** What the plan can see. All points are in the shipyard space of the captured ship. */
internal interface StrikeField {
    /** The first hull block from [from] to [to], or null. */
    fun hull(from: Vector3dc, to: Vector3dc): HullHit?

    /** True when no block outside the ship is on the line from [from] to [to]. */
    fun isClear(from: Vector3dc, to: Vector3dc): Boolean
}

/** A block that a direction met: the vine's anchor on it, in the world at [world]. */
internal class StrikeGround(val anchor: VinePoint, val world: Vector3dc)

/** An even random direction. */
internal fun strikeDirection(random: Random): Vector3d {
    val y = random.nextDouble() * 2.0 - 1.0
    val angle = random.nextDouble() * 2.0 * PI
    val r = sqrt(max(0.0, 1.0 - y * y))
    return Vector3d(cos(angle) * r, y, sin(angle) * r)
}

/** Draws directions until [vines] of them give a [hit], or [tries] are drawn. */
internal fun <T : Any> drawHits(vines: Int, tries: Int, random: Random, hit: (Vector3dc) -> T?): List<T> {
    val out = ArrayList<T>(vines)
    for (i in 0 until tries) {
        if (out.size >= vines) break
        hit(strikeDirection(random))?.let(out::add)
    }
    return out
}

/** The beat of each vine from its azimuth round the ship. */
internal fun crossfireBeats(azimuths: List<Double>): IntArray {
    val beats = IntArray(azimuths.size)
    azimuths.indices.sortedBy { azimuths[it] }.forEachIndexed { ring, vine -> beats[vine] = CROSSFIRE[ring % CROSSFIRE.size] }
    return beats
}

/** Whole pixels, so each rope face shows its texture column at a whole-pixel size. */
internal fun branchPixels(trunkPx: Int, thickness: Double): Int = max(MIN_BRANCH_PX, (trunkPx * thickness).roundToInt())

/**
 * The rope pulled tight from [start] round [points] to [end], counterclockwise round the origin; it stays outside each
 * point between the two. Null when [end] is not on the counterclockwise side of [start].
 */
internal fun tautAround(start: Vector2d, points: List<Vector2d>, end: Vector2d): List<Vector2d>? {
    val from = atan2(start.y, start.x)
    fun angle(p: Vector2d): Double = (atan2(p.y, p.x) - from).let { if (it < -PI) it + 2 * PI else if (it > PI) it - 2 * PI else it }
    val last = angle(end)
    if (last <= 0.0) return null
    val stack = arrayListOf(start)
    for (p in points.filter { angle(it) in 0.0..last }.sortedBy(::angle) + end) {
        while (stack.size >= 2 && !turnsLeft(stack[stack.size - 2], stack[stack.size - 1], p)) stack.removeAt(stack.lastIndex)
        stack.add(p)
    }
    return stack
}

private fun turnsLeft(a: Vector2d, b: Vector2d, c: Vector2d): Boolean = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x) > 0.0

/** The plane of one wrap: through the hull's [centre], with x toward the rope's start and y toward the side it wraps to. */
private class WrapPlane(val centre: Vector3dc, toStart: Vector3dc, toSide: Vector3dc) {
    private val x = Vector3d(toStart).normalize()
    private val y = Vector3d(toSide).fma(-toSide.dot(x), x).normalize()
    private val normal = Vector3d(x).cross(y)
    val isValid get() = x.isFinite && y.isFinite

    private fun offset(p: Vector3dc): Vector3d = Vector3d(p).sub(centre)
    fun height(p: Vector3dc): Double = offset(p).dot(normal)
    fun flat(p: Vector3dc): Vector2d = offset(p).let { Vector2d(it.dot(x), it.dot(y)) }
    fun lift(p: Vector2d): Vector3d = Vector3d(centre).fma(p.x, x).fma(p.y, y)

    /** Adds the corners of the plane's cut through the box [lo]..[hi], grown by [grow] on each side. */
    fun cut(lo: Vector3dc, hi: Vector3dc, grow: Double, out: MutableList<Vector2d>) {
        val corners = Array(8) { c ->
            Vector3d(
                if (c and 1 == 0) lo.x() - grow else hi.x() + grow,
                if (c and 2 == 0) lo.y() - grow else hi.y() + grow,
                if (c and 4 == 0) lo.z() - grow else hi.z() + grow,
            )
        }
        val heights = DoubleArray(8) { height(corners[it]) }
        for (c in 0 until 8) for (bit in intArrayOf(1, 2, 4)) {
            if (c and bit != 0) continue
            val d = c or bit
            if (heights[c] < 0.0 == heights[d] < 0.0) continue
            out.add(flat(Vector3d(corners[c]).lerp(corners[d], heights[c] / (heights[c] - heights[d]))))
        }
    }
}

/** A planned way round the hull. [points] go from the first hull contact to the latch, in shipyard space. */
internal class StrikeRoute(val loose: LooseArc, val points: List<Vector3dc>, val latch: VinePoint, val width: Double)

private class LaidNode(val point: Vector3dc, val radius: Double)

/** Finds the ways of one strike's ropes round the hull. Each new rope keeps clear of the ropes that are laid. */
internal class StrikeRouter(private val hull: StrikeHull, private val field: StrikeField, private val random: Random) {
    private val latches = ArrayList<Vector3dc>()
    private val laid = ArrayList<LaidNode>()

    /** A trunk from [from], across the ship to a random place on its far side. */
    fun trunk(from: Vector3dc, width: Double): StrikeRoute? {
        val a = unitFrom(from) ?: return null
        fun swerve() = (random.nextDouble() - 0.5) * TRUNK_SPREAD
        val across = Vector3d(a).negate().add(swerve(), swerve(), swerve()).normalize()
        val cos = a.dot(across).coerceIn(-1.0, 1.0)
        val turn = max(acos(cos), startAngle(from) + MIN_TRUNK_WRAP)
        return route(from, sideOf(a, across), turn, width)
    }

    /** A branch from [from] that goes round the other way by [roll] radians from its trunk's [trunkSide]. */
    fun branch(from: Vector3dc, trunkSide: Vector3dc, roll: Double, wrap: Double, width: Double): StrikeRoute? {
        val a = unitFrom(from) ?: return null
        val side = sideOf(a, trunkSide).rotateAxis(roll, a.x, a.y, a.z)
        return route(from, side, startAngle(from) + wrap, width)
    }

    private fun startAngle(from: Vector3dc) = tangentAngle(hull.toUnit(from, Vector3d()).length())

    private fun unitFrom(from: Vector3dc): Vector3d? =
        hull.toUnit(from, Vector3d()).takeIf { it.lengthSquared() > PLAN_EPS }?.normalize()

    /** The unit direction toward [v] at right angles to the unit [a]. */
    private fun sideOf(a: Vector3dc, v: Vector3dc): Vector3d {
        val side = Vector3d(v).fma(-v.dot(a), a)
        if (side.lengthSquared() < PLAN_EPS) {
            (if (abs(a.y()) < 0.9) side.set(0.0, 1.0, 0.0) else side.set(1.0, 0.0, 0.0)).cross(a)
        }
        return side.normalize()
    }

    private fun route(from: Vector3dc, side: Vector3dc, wantedTurn: Double, width: Double): StrikeRoute? {
        val start = startAngle(from)
        val wrap = min(wantedTurn, MAX_TURN) - start
        for (share in WRAP_SHARES) {
            val loose = LooseArc(Vector3d(from), side, start + wrap * share)
            val route = tautRoute(loose, width) ?: continue
            keep(route)
            return route
        }
        return null
    }

    /** The rope of [loose] pulled tight on the hull; null when it has no free latch or meets a block on its way. */
    private fun tautRoute(loose: LooseArc, width: Double): StrikeRoute? {
        val from = loose.from
        val plane = WrapPlane(hull.centre, Vector3d(from).sub(hull.centre), Vector3d(loose.side).mul(hull.radii))
        if (!plane.isValid) return null
        val clear = width * 0.5 + HULL_AIR
        val obstacles = ArrayList<Vector2d>()
        val tip = look(loose, plane, clear, obstacles) ?: return null
        val latch = tip.latch
        if (latches.any { it.distance(latch.local) < MIN_LATCH_GAP }) return null
        val radius = vineParticleRadius(width)
        for (node in laid) {
            val reach = radius + node.radius
            if (abs(plane.height(node.point)) < reach) plane.flat(node.point).let { obstacles.add(it.mul(1.0 + reach / it.length())) }
        }
        val over = Vector3d(latch.local).add(tip.face.stepX * clear, tip.face.stepY * clear, tip.face.stepZ * clear)
        repeat(MAX_REFINES) {
            val corners = tautAround(plane.flat(from), obstacles, plane.flat(over)) ?: return null
            val points = corners.subList(1, corners.size - 1).mapTo(ArrayList<Vector3dc>(), plane::lift)
            points += over
            val missed = firstHull(from, points)
            if (missed == null) {
                points += latch.local
                return StrikeRoute(loose, spread(points), latch, width).takeIf { isOpen(from, it.points) }
            }
            plane.cut(missed.boxMin, missed.boxMax, clear, obstacles)
        }
        return null
    }

    /** Looks at the hull from all along the arc, adds the cut of each block it sees, and returns the last one. */
    private fun look(loose: LooseArc, plane: WrapPlane, clear: Double, obstacles: MutableList<Vector2d>): HullHit? {
        val a = unitFrom(loose.from) ?: return null
        val widest = max(hull.radii.x(), max(hull.radii.y(), hull.radii.z()))
        val steps = ceil(loose.turn * widest / LOOK_STEP).toInt().coerceIn(MIN_LOOKS, MAX_LOOKS)
        val p = Vector3d()
        var last: HullHit? = null
        for (k in 0..steps) {
            val phi = loose.turn * k / steps
            hull.fromUnit(p.set(a).mul(cos(phi)).fma(sin(phi), loose.side), p)
            val hit = field.hull(p, hull.centre) ?: continue
            if (hit.latch.block != last?.latch?.block) plane.cut(hit.boxMin, hit.boxMax, clear, obstacles)
            last = hit
        }
        return last
    }

    private fun firstHull(from: Vector3dc, points: List<Vector3dc>): HullHit? {
        var previous = from
        for (p in points) {
            field.hull(previous, p)?.let { return it }
            previous = p
        }
        return null
    }

    /** True when the free stretch has some length and no terrain is on the way; the latch itself lies on the hull. */
    private fun isOpen(from: Vector3dc, points: List<Vector3dc>): Boolean {
        if (from.distance(points[0]) < MIN_FREE_STRETCH) return false
        var previous = from
        for (i in 0 until points.size - 1) {
            if (!field.isClear(previous, points[i])) return false
            previous = points[i]
        }
        return true
    }

    /** Drops points on top of the one before them, as VS refuses a path with an empty segment; the latch stays. */
    private fun spread(points: List<Vector3dc>): List<Vector3dc> {
        val out = ArrayList<Vector3dc>(points.size)
        for (p in points) if (out.isEmpty() || out.last().distance(p) > MIN_POINT_GAP) out.add(p)
        return out
    }

    private fun keep(route: StrikeRoute) {
        latches.add(route.latch.local)
        val path = RopePath()
        for (p in route.points) path.add(p.x(), p.y(), p.z())
        val radius = vineParticleRadius(route.width)
        // Closer than the nodes, so a later rope does not dip in between two of them.
        val steps = strikeLinks(path.length, radius)
        for (i in 0..steps) laid.add(LaidNode(path.at(i.toDouble() / steps, Vector3d()), radius))
    }
}

/** Plans whole strikes: the trunks from the ground, their beats, and the branches on each. */
internal class StrikePlanner(
    hull: StrikeHull, field: StrikeField, private val random: Random, private val shipToWorld: Matrix4dc, private val worldToShip: Matrix4dc,
) {
    private class Trunk(val ground: StrikeGround, val px: Int, val route: StrikeRoute)

    private val router = StrikeRouter(hull, field, random)
    private val centre = shipToWorld.transformPosition(hull.centre, Vector3d())
    private val ropes = ArrayList<StrikeRope>()
    private val path = RopePath()
    private val measured = RopePath()

    /** The ropes of a strike, each trunk right before its branches; empty when no direction gives a vine. */
    fun plan(ground: (Vector3dc) -> StrikeGround?): List<StrikeRope> {
        val anchors = ArrayList<Vector3dc>()
        val trunks = drawHits(STRIKE_VINES, STRIKE_TRIES, random) { direction ->
            ground(direction)?.takeIf { hit -> anchors.none { it.distance(hit.world) < MIN_LATCH_GAP } }?.let { hit ->
                val px = MIN_TRUNK_PX + random.nextInt(MAX_TRUNK_PX - MIN_TRUNK_PX + 1)
                val from = worldToShip.transformPosition(hit.world, Vector3d())
                router.trunk(from, px / 16.0)?.let { anchors += hit.world; Trunk(hit, px, it) }
            }
        }
        val beats = crossfireBeats(trunks.map { atan2(it.ground.world.z() - centre.z, it.ground.world.x() - centre.x) })
        trunks.forEachIndexed { i, trunk -> addTree(trunk, beats[i] * BEAT_SECONDS + random.nextDouble() * BEAT_JITTER) }
        return ropes
    }

    private fun addTree(trunk: Trunk, start: Double) {
        val index = ropes.size
        val landed = wrapOf(trunk.route)
        val width = trunk.route.width
        val length = lengthOf(trunk.ground.world, trunk.route.points)
        val rope = StrikeRope(
            newVineId(), width, trunk.ground.anchor, -1, 0.0, trunk.route.latch, trunk.route.loose, landed, start,
            strikeFlight(length), phase(), 0.0,
        )
        ropes += rope
        rope.lay(trunk.ground.world, shipToWorld, path)
        for ((i, branch) in STRIKE_BRANCHES.withIndex()) addBranch(rope, index, trunk.px, i, branch)
    }

    private fun addBranch(trunk: StrikeRope, trunkIndex: Int, trunkPx: Int, i: Int, branch: StrikeBranch) {
        val links = strikeLinks(path.length, trunk.spacing)
        val split = splitNode(path.freeShare * branch.at, links).toDouble() / links
        val world = path.at(split, Vector3d())
        val width = branchPixels(trunkPx, branch.thickness) / 16.0
        val roll = 2.0 * PI * (i + 1) / (STRIKE_BRANCHES.size + 1) + (random.nextDouble() - 0.5) * BRANCH_TURN_JITTER
        val from = worldToShip.transformPosition(world, Vector3d())
        val route = router.branch(from, trunk.loose.side, roll, branch.wrap, width) ?: return
        // The tip of the trunk passes the split at this share of its flight, and the branch leaves there.
        val leaves = STRIKE_REACH_SHARE * split / path.freeShare
        ropes += StrikeRope(
            newVineId(), width, null, trunkIndex, split, route.latch, route.loose, wrapOf(route), trunk.start + leaves * trunk.flight,
            (1.0 - leaves) * trunk.flight + BRANCH_LATE_SECONDS + random.nextDouble() * BRANCH_LATE_SPREAD, phase(),
            vineParticleRadius(width) + vineParticleRadius(trunk.width) + BRANCH_GAP,
        )
    }

    private fun phase() = random.nextDouble() * 2.0 * PI

    /** World length of a rope from [from] along the shipyard [points]. */
    private fun lengthOf(from: Vector3dc, points: List<Vector3dc>): Double {
        measured.clear()
        measured.add(from.x(), from.y(), from.z())
        for (p in points) shipToWorld.transformPosition(p, Vector3d()).let { measured.add(it.x, it.y, it.z) }
        return measured.length
    }

    private fun wrapOf(route: StrikeRoute) = DoubleArray(route.points.size * 3) { route.points[it / 3].get(it % 3) }
}
