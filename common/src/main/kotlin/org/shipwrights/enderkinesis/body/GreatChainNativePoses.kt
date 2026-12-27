package org.shipwrights.enderkinesis.body

import org.joml.Matrix3d
import org.joml.Matrix4dc
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin

/** A staple in its anchor's own frame (world, or shipyard for a ship): hole centre and unit axes, as [StapleFrame] gives them. */
class LocalStaple(val hook: Vector3dc, val out: Vector3dc, val across: Vector3dc, val normal: Vector3dc)

/** A staple that a native chain hangs on, in world space. One owner per instance. */
class NativeChainEnd {
    var present = false
        private set

    /** The staple hole: where the end node is pinned. */
    val pin = Vector3d()

    /** The staple's top bar axis; the end link turns its thin axis along it. */
    val bar = Vector3d()

    /** The hole normal: the staple's own "thin" axis for the 90° rest of the end link. */
    val thin = Vector3d()

    /** From the plate through the staple. */
    val outward = Vector3d()

    /** From [local]; a ship anchor passes its ship-to-world [toWorld] and [rotation], a world anchor passes null. */
    fun setStaple(local: LocalStaple, toWorld: Matrix4dc?, rotation: Quaterniondc?): NativeChainEnd {
        pin.set(local.hook)
        bar.set(local.across)
        thin.set(local.normal)
        outward.set(local.out)
        toWorld?.transformPosition(pin)
        if (rotation != null) {
            rotation.transform(bar)
            rotation.transform(thin)
            rotation.transform(outward)
        }
        present = true
        return this
    }

    fun clear() {
        present = false
    }
}

/**
 * Link poses drawn on a native chain's nodes, kept from frame to frame. A node is a contact between two links (or a
 * staple hole), so link i is the segment from node i to node i + 1: centred between them, long axis (body Y) along it.
 * At the taut pitch each link's inner bar faces sit on its two nodes, so the end links interlock through the staples.
 * Each thin axis is carried from the last frame by the smallest turn from the old long axis to the new one, so a
 * change of shape never flips it.
 *
 * On top of that each link has one roll degree of freedom: a torsion spring to each neighbour with its rest at the 90°
 * alternation, driven by the swing of the neighbour nodes across the link, damped, with static stick so links come to
 * rest at varied angles, and limited to the real link's twist freedom (wider when slack). A staple is a fixed
 * neighbour: its end node sits on the hole, and the end link rests 90° to the staple bar.
 *
 * One owner per instance; the arrays and scratch are reused, so an update allocates nothing once the size is reached.
 */
class NativeLinkPoses(private val pitch: Double, private val minPitch: Double) {
    var count = 0
        private set
    private var seeded = false
    private var points = DoubleArray(0)
    private var centres = DoubleArray(0)
    private var prevCentres = DoubleArray(0)
    private var axes = DoubleArray(0)
    private var prevAxes = DoubleArray(0)
    private var thins = DoubleArray(0)
    private var omega = DoubleArray(0)
    private var twist = DoubleArray(0)
    private var rotations = DoubleArray(0)

    private val axis = Vector3d()
    private val thin = Vector3d()
    private val bars = Vector3d()
    private val prevThin = Vector3d()
    private val prevAxis = Vector3d()
    private val p = Vector3d()
    private val original = Vector3d()
    private val turnQ = Quaterniond()
    private val turn = Matrix3d()
    private val q = Quaterniond()

    /** The next [update] starts the frames again from the chain's shape. For a new, cut or reloaded chain. */
    fun reset() {
        seeded = false
    }

    /** A fresh pose with no history. */
    fun derive(nodes: DoubleArray, n: Int, a: NativeChainEnd? = null, b: NativeChainEnd? = null) {
        reset()
        update(nodes, n, a, b, 0.0)
    }

    /**
     * [nodes] holds x, y, z for each of [k] nodes, so there are k - 1 links; [a] holds node 0 and [b] the last node,
     * when present. [dt] in seconds.
     */
    fun update(nodes: DoubleArray, k: Int, a: NativeChainEnd?, b: NativeChainEnd?, dt: Double) {
        require(k >= 0 && nodes.size >= k * 3) { "nodes $k" }
        val n = maxOf(k - 1, 0)
        if (n != count) seeded = false
        ensure(n)
        if (points.size < k * 3) points = DoubleArray(k * 3)
        count = n
        if (n == 0) return
        nodes.copyInto(points, 0, 0, k * 3)
        val endA = a?.takeIf { it.present }
        val endB = b?.takeIf { it.present && !(endA != null && n == 1) }
        // The pinned end nodes sit on the drawn staples, whatever clock their own snapshot ran on.
        endA?.let { put(points, 0, it.pin) }
        endB?.let { put(points, k - 1, it.pin) }
        segmentPass(n)
        if (!seeded || !dt.isFinite()) {
            seed(n, endA, endB)
            omega.fill(0.0, 0, n)
            seeded = true
        } else {
            carryThins(n)
            val h = dt.coerceIn(0.0, MAX_DT)
            if (h > 0.0) step(n, endA, endB, h)
            limit(n, endA, endB)
        }
        for (i in 0 until n) twist[i] = if (i == 0 && endA == null) 0.0 else relative(i, endA)
        build(n)
        centres.copyInto(prevCentres, 0, 0, n * 3)
        axes.copyInto(prevAxes, 0, 0, n * 3)
    }

    private fun ensure(n: Int) {
        if (centres.size >= n * 3) return
        centres = DoubleArray(n * 3)
        prevCentres = DoubleArray(n * 3)
        axes = DoubleArray(n * 3)
        prevAxes = DoubleArray(n * 3)
        thins = DoubleArray(n * 3)
        omega = DoubleArray(n)
        twist = DoubleArray(n)
        rotations = DoubleArray(n * 4)
    }

    /** Link i runs from node i to node i + 1. */
    private fun segmentPass(n: Int) {
        axis.set(0.0, 1.0, 0.0)
        for (i in 0 until n) {
            val p = i * 3
            val q = p + 3
            centres[p] = (points[p] + points[q]) * 0.5
            centres[p + 1] = (points[p + 1] + points[q + 1]) * 0.5
            centres[p + 2] = (points[p + 2] + points[q + 2]) * 0.5
            val dx = points[q] - points[p]
            val dy = points[q + 1] - points[p + 1]
            val dz = points[q + 2] - points[p + 2]
            // Two nodes on one spot keep the last axis.
            if (dx * dx + dy * dy + dz * dz > EPS) axis.set(dx, dy, dz).normalize()
            put(axes, i, axis)
        }
    }

    /** Thin axes along the chain from staple A's bar, 90° apart, with the roll left at staple B spread evenly. */
    private fun seed(n: Int, a: NativeChainEnd?, b: NativeChainEnd?) {
        val normal = prevThin
        if (a != null) normal.set(a.bar) else normal.set(0.0, 0.0, 0.0)
        for (i in 0 until n) {
            get(axes, i, axis)
            square(normal, axis)
            if (i % 2 == 0) thin.set(normal) else axis.cross(normal, thin).normalize()
            put(thins, i, thin)
        }
        if (b == null) return
        val last = n - 1
        get(axes, last, axis)
        get(thins, last, thin)
        p.set(b.bar).fma(-b.bar.dot(axis), axis)
        if (p.lengthSquared() < EPS) return
        val spread = halfTurn(signedAngle(thin, p.normalize(), axis))
        for (i in 0 until n) rotateThin(i, if (n > 1) spread * i / (n - 1) else spread)
    }

    /** Each thin axis turns with its long axis by the smallest turn since the last frame. */
    private fun carryThins(n: Int) {
        for (i in 0 until n) {
            get(prevAxes, i, prevAxis)
            get(axes, i, axis)
            get(thins, i, thin)
            turnQ.rotationTo(prevAxis, axis).transform(thin)
            square(thin, axis)
            put(thins, i, thin)
        }
    }

    private fun step(n: Int, a: NativeChainEnd?, b: NativeChainEnd?, h: Double) {
        for (i in 0 until n) twist[i] = if (i == 0 && a == null) 0.0 else relative(i, a)
        val twistB = if (b != null) relativeB(n, b) else 0.0
        val damping = exp(-DAMPING * h)
        for (i in 0 until n) {
            var torque = -SPRING * twist[i]
            torque += SPRING * (if (i < n - 1) twist[i + 1] else twistB)
            torque += DRIVE * shear(i, n, h)
            if (abs(omega[i]) < STICK_SPEED && abs(torque) < STICK_TORQUE) {
                omega[i] = 0.0
                continue
            }
            omega[i] = (omega[i] + torque * h) * damping
        }
        for (i in 0 until n) if (omega[i] != 0.0) rotateThin(i, omega[i] * h)
    }

    /** The swing of the neighbour nodes across link [i]'s bar plane, in radians per second. */
    private fun shear(i: Int, n: Int, h: Double): Double {
        val prev = maxOf(i - 1, 0) * 3
        val next = minOf(i + 1, n - 1) * 3
        if (prev == next) return 0.0
        get(axes, i, axis)
        get(thins, i, thin)
        thin.cross(axis, bars)
        val dvx = (centres[next] - prevCentres[next]) - (centres[prev] - prevCentres[prev])
        val dvy = (centres[next + 1] - prevCentres[next + 1]) - (centres[prev + 1] - prevCentres[prev + 1])
        val dvz = (centres[next + 2] - prevCentres[next + 2]) - (centres[prev + 2] - prevCentres[prev + 2])
        val dx = centres[next] - centres[prev]
        val dy = centres[next + 1] - centres[prev + 1]
        val dz = centres[next + 2] - centres[prev + 2]
        val span = Math.sqrt(dx * dx + dy * dy + dz * dz)
        if (span < EPS) return 0.0
        return (dvx * bars.x + dvy * bars.y + dvz * bars.z) / (h * span)
    }

    /** Clamps each link's twist to its neighbour from end A out, then from end B back. */
    private fun limit(n: Int, a: NativeChainEnd?, b: NativeChainEnd?) {
        for (i in 0 until n) {
            if (i == 0 && a == null) continue
            val e = relative(i, a)
            val lim = limitOf(i)
            if (abs(e) <= lim) continue
            rotateThin(i, Math.copySign(lim, e) - e)
            omega[i] = if (i > 0) omega[i - 1] else 0.0
        }
        if (b == null) return
        val eB = relativeB(n, b)
        if (abs(eB) > LIMIT_TAUT) {
            rotateThin(n - 1, eB - Math.copySign(LIMIT_TAUT, eB))
            omega[n - 1] = 0.0
        }
        for (i in n - 1 downTo 1) {
            val e = relative(i, a)
            val lim = limitOf(i)
            if (abs(e) <= lim) continue
            rotateThin(i - 1, e - Math.copySign(lim, e))
            omega[i - 1] = omega[i]
        }
    }

    /** The real link's twist freedom: narrow when taut, wider as the pitch closes up. */
    private fun limitOf(i: Int): Double {
        if (i == 0) return LIMIT_TAUT
        val dx = centres[i * 3] - centres[i * 3 - 3]
        val dy = centres[i * 3 + 1] - centres[i * 3 - 2]
        val dz = centres[i * 3 + 2] - centres[i * 3 - 1]
        val slack = ((pitch - Math.sqrt(dx * dx + dy * dy + dz * dz)) / (pitch - minPitch)).coerceIn(0.0, 1.0)
        return LIMIT_TAUT + (LIMIT_SLACK - LIMIT_TAUT) * slack
    }

    /** Link [i]'s roll from 90° to its predecessor (staple A for link 0), in (-90°, 90°]. */
    private fun relative(i: Int, a: NativeChainEnd?): Double {
        if (i == 0) {
            checkNotNull(a) { "link 0 has no staple A" }
            prevThin.set(a.thin)
            prevAxis.set(a.outward)
        } else {
            get(thins, i - 1, prevThin)
            get(axes, i - 1, prevAxis)
        }
        get(axes, i, axis)
        get(thins, i, thin)
        return rollFrom(prevThin, prevAxis, thin, axis)
    }

    /** Staple B's roll from 90° to the last link. */
    private fun relativeB(n: Int, b: NativeChainEnd): Double {
        get(thins, n - 1, prevThin)
        get(axes, n - 1, prevAxis)
        // The way the chain runs at B: into the staple.
        axis.set(b.outward).negate()
        return rollFrom(prevThin, prevAxis, b.thin, axis)
    }

    /**
     * Signed roll of [thinNow] about [axisNow] from [thinBefore] laid square to [axisNow] and turned 90°. Laying it square
     * holds for any angle between the axes; a turn from [axisBefore] would pick an arbitrary axis when they are opposite,
     * as for a chain that hangs below a floor staple.
     */
    private fun rollFrom(thinBefore: Vector3d, axisBefore: Vector3dc, thinNow: Vector3dc, axisNow: Vector3dc): Double {
        original.set(thinBefore)
        thinBefore.fma(-thinBefore.dot(axisNow), axisNow)
        if (thinBefore.lengthSquared() < SQUARE_EPS) turnQ.rotationTo(axisBefore, axisNow).transform(thinBefore.set(original))
        thinBefore.normalize()
        axisNow.cross(thinBefore, p)
        return halfTurn(signedAngle(p, thinNow, axisNow))
    }

    private fun rotateThin(i: Int, angle: Double) {
        get(axes, i, axis)
        get(thins, i, thin)
        // The thin axis is square to the long axis, so this turns it about the long axis.
        axis.cross(thin, bars)
        thin.mul(cos(angle)).fma(sin(angle), bars).normalize()
        put(thins, i, thin)
    }

    private fun build(n: Int) {
        for (i in 0 until n) {
            get(axes, i, axis)
            get(thins, i, thin)
            thin.cross(axis, bars).normalize()
            turn.set(thin, axis, bars)
            q.setFromNormalized(turn).normalize()
            rotations[i * 4] = q.x
            rotations[i * 4 + 1] = q.y
            rotations[i * 4 + 2] = q.z
            rotations[i * 4 + 3] = q.w
        }
    }

    /** [v] less its part along [along], made unit; along [along] it falls back to the world axis least along it. */
    private fun square(v: Vector3d, along: Vector3dc) {
        v.fma(-v.dot(along), along)
        if (v.lengthSquared() > EPS) {
            v.normalize()
            return
        }
        val ax = abs(along.x())
        val ay = abs(along.y())
        val az = abs(along.z())
        when {
            ax <= ay && ax <= az -> v.set(1.0, 0.0, 0.0)
            ay <= az -> v.set(0.0, 1.0, 0.0)
            else -> v.set(0.0, 0.0, 1.0)
        }
        v.fma(-v.dot(along), along).normalize()
    }

    private fun signedAngle(from: Vector3dc, to: Vector3dc, about: Vector3dc): Double {
        val cx = from.y() * to.z() - from.z() * to.y()
        val cy = from.z() * to.x() - from.x() * to.z()
        val cz = from.x() * to.y() - from.y() * to.x()
        return atan2(cx * about.x() + cy * about.y() + cz * about.z(), from.dot(to))
    }

    /** A link looks the same turned 180° about its long axis, so a roll counts in (-90°, 90°]. */
    private fun halfTurn(angle: Double): Double {
        var a = angle
        if (a > PI / 2) a -= PI
        if (a <= -PI / 2) a += PI
        return a
    }

    private fun put(array: DoubleArray, i: Int, v: Vector3dc) {
        array[i * 3] = v.x()
        array[i * 3 + 1] = v.y()
        array[i * 3 + 2] = v.z()
    }

    private fun get(array: DoubleArray, i: Int, out: Vector3d): Vector3d = out.set(array[i * 3], array[i * 3 + 1], array[i * 3 + 2])

    fun centreX(i: Int) = centres[i * 3]
    fun centreY(i: Int) = centres[i * 3 + 1]
    fun centreZ(i: Int) = centres[i * 3 + 2]

    fun rotation(i: Int, out: Quaterniond): Quaterniond =
        out.set(rotations[i * 4], rotations[i * 4 + 1], rotations[i * 4 + 2], rotations[i * 4 + 3])

    /** Link [i]'s roll away from the 90° alternation with its predecessor, after the last update, in radians. */
    fun twistOf(i: Int): Double = twist[i]

    /** Link [i]'s roll speed in radians per second. */
    fun rollSpeedOf(i: Int): Double = omega[i]

    companion object {
        private const val EPS = 1.0e-12
        private const val SQUARE_EPS = 1.0e-6

        /** A frame longer than this counts as this long: steps stay stable at a low frame rate. */
        const val MAX_DT = 0.05

        /** Torsion spring to each neighbour, per unit roll inertia (1/s²): a slow, heavy swing, about 2.5 s. */
        const val SPRING = 6.0

        /** Roll damping (1/s): a rattle calms in a few seconds. */
        const val DAMPING = 0.8

        /** Roll push from the neighbours' swing across the link (1/s): a swing of a few tenths of a radian per second breaks the stick. */
        const val DRIVE = 8.0

        /** Below both, a link sticks where it is: iron links rest at varied angles, not exactly 90°. */
        const val STICK_SPEED = 0.12
        val STICK_TORQUE = SPRING * Math.toRadians(8.0)

        /** Twist freedom of the link model: taut and at the closest pitch. */
        val LIMIT_TAUT = Math.toRadians(22.0)
        val LIMIT_SLACK = Math.toRadians(37.0)
    }
}

/**
 * Node ranges that stay when link [link] of a [nodes]-node chain goes (the link joins nodes link and link + 1); a piece
 * with no link left (one node) goes with it.
 */
internal fun nativeCutLink(nodes: Int, link: Int): Pair<IntRange?, IntRange?> {
    require(link in 0 until nodes - 1) { "link $link of ${nodes - 1}" }
    val before = (0..link).takeIf { link >= 1 }
    val after = (link + 1 until nodes).takeIf { nodes - 1 - link >= 2 }
    return before to after
}

/**
 * The pieces left when links [cuts] (rising, each in 0 until [nodes] - 1) go from a chain of [nodes] nodes: each run of
 * nodes between two cuts that still has a link. No piece holds a cut link.
 */
internal fun nativeCutLinks(nodes: Int, cuts: IntArray): List<IntRange> {
    require(nodes >= 2 && cuts.isNotEmpty()) { "nodes $nodes, ${cuts.size} cuts" }
    val out = ArrayList<IntRange>(cuts.size + 1)
    var from = 0
    for (k in cuts.indices) {
        val link = cuts[k]
        require(link in 0 until nodes - 1 && (k == 0 || link > cuts[k - 1])) { "cut $link of ${nodes - 1}" }
        if (link > from) out.add(from..link)
        from = link + 1
    }
    if (nodes - 1 > from) out.add(from until nodes)
    return out
}

/**
 * The node positions of [range] in [positions], with each gap at least [minGap] long. The nodes are laid from the pinned
 * end ([fromEnd] for the last node): each gap keeps its direction and grows only when it is too short.
 */
internal fun nativePiecePath(positions: DoubleArray, range: IntRange, minGap: Double, fromEnd: Boolean): List<Vector3d> {
    require(minGap > 0.0 && range.first >= 0 && (range.last + 1) * 3 <= positions.size) { "bad piece $range" }
    val n = range.last - range.first + 1
    val out = ArrayList<Vector3d>(n)
    val dir = Vector3d(0.0, -1.0, 0.0)
    for (k in 0 until n) {
        val i = if (fromEnd) range.last - k else range.first + k
        val at = Vector3d(positions[i * 3], positions[i * 3 + 1], positions[i * 3 + 2])
        if (k > 0) {
            val prev = out[k - 1]
            val gap = at.distance(prev)
            // A gap of zero keeps the last direction, so the node does not land on its neighbour.
            if (gap > 1.0e-9) dir.set(at).sub(prev).div(gap)
            if (gap < minGap) at.set(dir).mul(minGap).add(prev)
        }
        out.add(at)
    }
    if (fromEnd) out.reverse()
    return out
}
