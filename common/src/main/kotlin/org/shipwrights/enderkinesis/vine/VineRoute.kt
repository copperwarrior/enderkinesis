package org.shipwrights.enderkinesis.vine

import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sqrt

/** Sag of a new vine as a share of its span. */
internal const val VINE_SAG = 0.08
/** Blocks over the paid length for a way round blocks. Under one item, so a vine never gives back more than it cost. */
private const val ROUTE_SLACK = 0.5 * BLOCKS_PER_ITEM
/** Over this distance from an end, the free room grows from nothing to the rope radius: the ends are on a block. */
private const val END_ROOM = 0.4
/** A line check allows this share of the radius, because its points are at places that just have room. */
private const val LINE_ROOM = 0.9
private const val LINE_STEP = 0.12
/** Rule 2 cap; a longer line has its samples farther apart. */
private const val MAX_SAMPLES = 256
private const val SAG_POINTS = 9
private const val MIN_SAG_SPAN = 0.8
private const val MIN_LINE = 1e-6
/** The farthest that a sample can move off the line, in the order of the tries: a shorter route goes through more. */
private val MAX_SHIFTS = doubleArrayOf(4.0, 1.0, 0.3)
/** Rule 2 cap on the search for the farthest point in view; it doubles and halves its step, so it ends long before. */
private const val MAX_VIEW_STEPS = 40

// The places tried round a blocked sample.
private const val SHIFT_STEP = 0.11
private const val UP_STEPS = 36
private const val DOWN_STEPS = 9
private const val OTHER_COST = 1.5
private val SIDE_STEPS = intArrayOf(0, 1, -1, 3, -3, 6, -6, 11, -11)

/** Up and to the side in blocks, and the cost; the cheapest first. Up costs least, so a vine goes over a thing before round it. */
private val SHIFTS: Array<DoubleArray> = SIDE_STEPS.flatMap { side ->
    (-DOWN_STEPS..UP_STEPS).map { up ->
        val rise = up * SHIFT_STEP
        val aside = side * SHIFT_STEP
        doubleArrayOf(rise, aside, (if (rise < 0) -rise * OTHER_COST else rise) + abs(aside) * OTHER_COST)
    }
}.filter { it[2] > 0.0 }.sortedBy { it[2] }.toTypedArray()

/** The longest that a new vine between points [span] apart can be: what its items pay and a little, or the usual sag. */
internal fun newVineLength(span: Double): Double =
    maxOf(woggakVineCost(span) * BLOCKS_PER_ITEM + ROUTE_SLACK, span * (1.0 + sagExtra(VINE_SAG)))

/** The extra length of a parabola that sags by [fraction] of its span, as a share of the span. */
private fun sagExtra(fraction: Double): Double = 8.0 / 3.0 * fraction * fraction

/**
 * Lays a new vine clear of blocks: as a hanging curve when that is free, else as a line pulled tight over what is in
 * the way, which sags where it has room. One object is for one thread; it keeps its arrays.
 */
internal class VineRoute(private val blocks: VineObstacles) {
    /** The last [lay] result: [count] nodes at equal steps of at most the vine spacing, xyz per node. */
    var nodes = DoubleArray(0)
        private set
    var count = 0
        private set
    var length = 0.0
        private set

    private val a = Vector3d()
    private val b = Vector3d()
    private val rise = Vector3d()
    private val aside = Vector3d()
    private val at = Vector3d()
    private val from = Vector3d()
    private val to = Vector3d()
    private val probe = Vector3d()
    private val legStart = Vector3d()
    private val legEnd = Vector3d()
    private var testsLeft = 0
    private var points = DoubleArray(0)
    private var pointCount = 0
    private var line = DoubleArray(0)
    private var lineCount = 0

    /**
     * Lays the vine from [start] to [end], with a sag of [sag] of the span and at most [maxLength] long. When no free way
     * is that short, it goes through the blocks. After [maxTests] block tests all places count as free.
     */
    fun lay(start: Vector3dc, end: Vector3dc, sag: Double, maxLength: Double, maxTests: Int) {
        a.set(start); b.set(end)
        testsLeft = maxTests
        lineCount = 0
        val span = a.distance(b)
        addLine(a)
        if (!span.isFinite() || span < MIN_LINE) { count = 0; return }
        if (sags(a, b, sag) || !goAround(span, sag, maxLength)) {
            lineCount = 1
            addSag(a, b, sag)
        }
        cut()
    }

    /** Fills [line] with the free way; false when it is too long. */
    private fun goAround(span: Double, sag: Double, maxLength: Double): Boolean {
        findAxes()
        for (maxShift in MAX_SHIFTS) {
            shiftSamples(span, maxShift)
            pullTight()
            val tight = lineLength()
            if (tight <= maxLength) {
                slacken(sag, maxLength - tight)
                return true
            }
        }
        return false
    }

    /** [aside] is level and across the line; [rise] is up, or for a steep line the other level axis. */
    private fun findAxes() {
        val x = b.x - a.x; val z = b.z - a.z
        val level = sqrt(x * x + z * z)
        if (level < MIN_LINE) aside.set(1.0, 0.0, 0.0) else aside.set(-z / level, 0.0, x / level)
        if (abs(b.y - a.y) > level) rise.set(aside.z, 0.0, -aside.x) else rise.set(0.0, 1.0, 0.0)
    }

    /** Fills [points] with samples of the line, each moved to the cheapest free place within [maxShift]. */
    private fun shiftSamples(span: Double, maxShift: Double) {
        val links = ceil(span / VINE_TARGET_SPACING).toInt().coerceIn(2, MAX_SAMPLES)
        // Each sample can add one corner.
        if (points.size < (links + 1) * 6) points = DoubleArray((links + 1) * 6)
        pointCount = 0
        addPoint(a)
        var lastUp = 0.0; var lastAside = 0.0
        for (i in 1..links) {
            val t = i.toDouble() / links
            var up = 0.0; var side = 0.0
            if (i < links && !isFree(a.lerp(b, t, at), 1.0)) {
                for (shift in SHIFTS) {
                    if (shift[2] > maxShift) break
                    if (!isFree(moved(t, shift[0], shift[1]), 1.0)) continue
                    up = shift[0]; side = shift[1]
                    break
                }
            }
            if (up != lastUp || side != lastAside) addCorner((i - 1.0) / links, lastUp, lastAside, t, up, side)
            addPoint(if (i == links) b else moved(t, up, side))
            lastUp = up; lastAside = side
        }
    }

    /** Where the shift changes, a straight step can cut a block edge; the corner point goes up before it goes over. */
    @Suppress("LongParameterList") // Two samples: the share along and the two shifts of each.
    private fun addCorner(t0: Double, up0: Double, side0: Double, t1: Double, up1: Double, side1: Double) {
        from.set(moved(t0, up0, side0)); to.set(moved(t1, up1, side1))
        if (lineIsFree(from, to)) return
        val early = moved(t0, up1, side1)
        if (t0 > 0.0 && isFree(early, LINE_ROOM) && lineIsFree(early, to)) return addPoint(early)
        val late = moved(t1, up0, side0)
        if (t1 < 1.0 && isFree(late, LINE_ROOM)) addPoint(late)
    }

    private fun moved(t: Double, up: Double, side: Double): Vector3d = a.lerp(b, t, at).fma(up, rise).fma(side, aside)

    /** Fills [line] with only the points that are needed for each step to be free. */
    private fun pullTight() {
        lineCount = 0
        addLine(a)
        var i = 0
        while (i < pointCount - 1) {
            i = farthestInView(i)
            addLine(to.setPoint(i))
        }
    }

    private fun farthestInView(i: Int): Int {
        val last = pointCount - 1
        from.setPoint(i)
        var best = i + 1
        var step = 1
        var growing = true
        for (n in 0 until MAX_VIEW_STEPS) {
            if (best == last) break
            val next = minOf(best + step, last)
            if (lineIsFree(from, to.setPoint(next))) {
                best = next
                if (growing) step *= 2
            } else {
                growing = false
                if (step == 1) break
                step /= 2
            }
        }
        return best
    }

    /** Hangs each straight part of [line] that has room under it, with at most [spare] more length in all. */
    private fun slacken(sag: Double, spare: Double) {
        if (sag <= 0.0) return
        if (points.size < lineCount * 3) points = DoubleArray(lineCount * 3)
        System.arraycopy(line, 0, points, 0, lineCount * 3)
        pointCount = lineCount
        lineCount = 0
        addLine(a)
        var left = spare
        for (i in 1 until pointCount) {
            val start = legStart.setPoint(i - 1)
            val end = legEnd.setPoint(i)
            val span = start.distance(end)
            var fraction = sag
            val fits = span >= MIN_SAG_SPAN && (0..1).any {
                if (it > 0) fraction *= 0.5
                span * sagExtra(fraction) <= left && sags(start, end, fraction)
            }
            if (fits) {
                left -= span * sagExtra(fraction)
                addSag(start, end, fraction)
            } else {
                addLine(end)
            }
        }
    }

    /** True when the hanging curve from [p] to [q] is free. */
    private fun sags(p: Vector3dc, q: Vector3dc, fraction: Double): Boolean {
        from.set(p)
        for (i in 1 until SAG_POINTS) {
            to.setSag(p, q, fraction, i)
            if (!lineIsFree(from, to)) return false
            from.set(to)
        }
        return true
    }

    private fun addSag(p: Vector3dc, q: Vector3dc, fraction: Double) {
        for (i in 1 until SAG_POINTS) addLine(at.setSag(p, q, fraction, i))
    }

    private fun Vector3d.setSag(p: Vector3dc, q: Vector3dc, fraction: Double, i: Int): Vector3d {
        val t = i / (SAG_POINTS - 1.0)
        val drop = 4.0 * fraction * p.distance(q) * t * (1.0 - t)
        return p.lerp(q, t, this).sub(0.0, drop, 0.0)
    }

    private fun lineIsFree(p: Vector3dc, q: Vector3dc): Boolean {
        val steps = ceil(p.distance(q) / LINE_STEP).toInt().coerceAtLeast(1)
        for (i in 0..steps) {
            if (testsLeft <= 0) return true
            if (!isFree(p.lerp(q, i.toDouble() / steps, probe), LINE_ROOM)) return false
        }
        return true
    }

    private fun isFree(p: Vector3dc, share: Double): Boolean {
        if (testsLeft <= 0) return true
        testsLeft--
        val room = minOf(sqrt(minOf(p.distanceSquared(a), p.distanceSquared(b))) / END_ROOM, 1.0)
        return !blocks.blocks(p, PARTICLE_RADIUS * room * share)
    }

    private fun Vector3d.setPoint(i: Int): Vector3d = set(points[i * 3], points[i * 3 + 1], points[i * 3 + 2])

    private fun addPoint(p: Vector3dc) {
        val k = pointCount++ * 3
        points[k] = p.x(); points[k + 1] = p.y(); points[k + 2] = p.z()
    }

    private fun addLine(p: Vector3dc) {
        if (line.size < (lineCount + 1) * 3) line = line.copyOf((lineCount + 1) * 6)
        val k = lineCount++ * 3
        line[k] = p.x(); line[k + 1] = p.y(); line[k + 2] = p.z()
    }

    private fun lineLength(): Double {
        var sum = 0.0
        for (i in 1 until lineCount) sum += step(i)
        return sum
    }

    private fun step(i: Int): Double {
        val k = i * 3
        val dx = line[k] - line[k - 3]; val dy = line[k + 1] - line[k - 2]; val dz = line[k + 2] - line[k - 1]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /** Cuts [line] into equal steps, as VS does with its nodes, into [nodes]. */
    private fun cut() {
        length = lineLength()
        val links = ceil(length / VINE_TARGET_SPACING).toInt().coerceAtLeast(1)
        count = links + 1
        if (nodes.size < count * 3) nodes = DoubleArray(count * 3)
        var seg = 1
        var before = 0.0
        for (n in 0 until links) {
            val want = length * n / links
            while (seg < lineCount - 1 && before + step(seg) < want) before += step(seg++)
            val span = step(seg)
            val s = if (span > 0.0) ((want - before) / span).coerceIn(0.0, 1.0) else 0.0
            for (c in 0 until 3) nodes[n * 3 + c] = line[seg * 3 - 3 + c] + (line[seg * 3 + c] - line[seg * 3 - 3 + c]) * s
        }
        System.arraycopy(line, (lineCount - 1) * 3, nodes, links * 3, 3)
    }

    fun toPath(): List<Vector3dc> = List(count) { Vector3d(nodes[it * 3], nodes[it * 3 + 1], nodes[it * 3 + 2]) }
}
