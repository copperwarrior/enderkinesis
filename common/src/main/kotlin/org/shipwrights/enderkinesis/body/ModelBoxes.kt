package org.shipwrights.enderkinesis.body

import org.joml.Matrix3d
import org.joml.Matrix3dc
import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val PX = 1.0 / 16.0
private const val EPSILON = 1.0e-9

/** An axis-aligned box in a body frame: centre relative to the centre of mass, and half lengths, in blocks. */
class ModelBox(val cx: Double, val cy: Double, val cz: Double, val hx: Double, val hy: Double, val hz: Double)

/** Uniform-density mass data of a model made of cuboids that do not overlap. The body origin is [modelCentre]. */
class BoxMassProperties(
    val boxes: List<ModelBox>,
    /** Centre of mass in model block units. */
    val modelCentre: Vector3dc,
    /** About the centre of mass, in body axes. */
    val inertia: Matrix3dc,
    val boundingRadius: Double,
    /** Cubic blocks. */
    val volume: Double,
)

/** Cuboids in model pixels (from x, y, z, to x, y, z). Exact for disjoint cuboids at any pixel range. */
fun cuboidMassProperties(cuboidsPx: List<DoubleArray>, density: Double): BoxMassProperties {
    require(cuboidsPx.isNotEmpty() && density > 0.0)
    for (c in cuboidsPx) require(c.size == 6 && c[0] < c[3] && c[1] < c[4] && c[2] < c[5])
    for (i in cuboidsPx.indices) for (j in i + 1 until cuboidsPx.size) {
        require(!cuboidsOverlap(cuboidsPx[i], cuboidsPx[j])) { "cuboids $i and $j overlap" }
    }
    var volume = 0.0
    val com = Vector3d()
    for (c in cuboidsPx) {
        val v = (c[3] - c[0]) * (c[4] - c[1]) * (c[5] - c[2]) * PX * PX * PX
        volume += v
        com.add((c[0] + c[3]) * 0.5 * PX * v, (c[1] + c[4]) * 0.5 * PX * v, (c[2] + c[5]) * 0.5 * PX * v)
    }
    com.div(volume)
    val inertia = Matrix3d().zero()
    var bound = 0.0
    val boxes = cuboidsPx.map { c ->
        val box = ModelBox(
            (c[0] + c[3]) * 0.5 * PX - com.x, (c[1] + c[4]) * 0.5 * PX - com.y, (c[2] + c[5]) * 0.5 * PX - com.z,
            (c[3] - c[0]) * 0.5 * PX, (c[4] - c[1]) * 0.5 * PX, (c[5] - c[2]) * 0.5 * PX,
        )
        val m = density * 8.0 * box.hx * box.hy * box.hz
        // A box of sides a, b, c has m (b² + c²) / 12 about its own x axis; the rest is the parallel-axis term.
        inertia.m00 += m * ((box.hy * box.hy + box.hz * box.hz) / 3.0 + box.cy * box.cy + box.cz * box.cz)
        inertia.m11 += m * ((box.hx * box.hx + box.hz * box.hz) / 3.0 + box.cx * box.cx + box.cz * box.cz)
        inertia.m22 += m * ((box.hx * box.hx + box.hy * box.hy) / 3.0 + box.cx * box.cx + box.cy * box.cy)
        inertia.m01 -= m * box.cx * box.cy
        inertia.m02 -= m * box.cx * box.cz
        inertia.m12 -= m * box.cy * box.cz
        val fx = abs(box.cx) + box.hx
        val fy = abs(box.cy) + box.hy
        val fz = abs(box.cz) + box.hz
        bound = max(bound, sqrt(fx * fx + fy * fy + fz * fz))
        box
    }
    inertia.m10 = inertia.m01
    inertia.m20 = inertia.m02
    inertia.m21 = inertia.m12
    return BoxMassProperties(boxes, com, inertia, bound, volume)
}

private fun cuboidsOverlap(a: DoubleArray, b: DoubleArray): Boolean =
    a[0] < b[3] && b[0] < a[3] && a[1] < b[4] && b[1] < a[4] && a[2] < b[5] && b[2] < a[5]

/**
 * Separating-axis test of two oriented boxes (Ericson, RTCD 4.4.1). Box axes are the columns of [ar] and [br].
 * Boxes that only touch do not overlap. Not for hot paths: it allocates.
 */
@Suppress("ReturnCount") // One exit for each of the 15 axes reads best.
fun orientedBoxesOverlap(
    ac: Vector3dc, ar: Matrix3dc, ah: Vector3dc,
    bc: Vector3dc, br: Matrix3dc, bh: Vector3dc,
): Boolean {
    val a = doubleArrayOf(ah.x(), ah.y(), ah.z())
    val b = doubleArrayOf(bh.x(), bh.y(), bh.z())
    val aAxes = Array(3) { ar.getColumn(it, Vector3d()) }
    val bAxes = Array(3) { br.getColumn(it, Vector3d()) }
    val r = Array(3) { i -> DoubleArray(3) { j -> aAxes[i].dot(bAxes[j]) } }
    val absR = Array(3) { i -> DoubleArray(3) { j -> abs(r[i][j]) + EPSILON } }
    val d = Vector3d(bc).sub(ac)
    val t = DoubleArray(3) { aAxes[it].dot(d) }
    for (i in 0..2) {
        if (abs(t[i]) >= a[i] + b[0] * absR[i][0] + b[1] * absR[i][1] + b[2] * absR[i][2]) return false
    }
    for (j in 0..2) {
        val proj = t[0] * r[0][j] + t[1] * r[1][j] + t[2] * r[2][j]
        if (abs(proj) >= a[0] * absR[0][j] + a[1] * absR[1][j] + a[2] * absR[2][j] + b[j]) return false
    }
    for (i in 0..2) {
        val i1 = (i + 1) % 3
        val i2 = (i + 2) % 3
        for (j in 0..2) {
            val j1 = (j + 1) % 3
            val j2 = (j + 2) % 3
            val ra = a[i1] * absR[i2][j] + a[i2] * absR[i1][j]
            val rb = b[j1] * absR[i][j2] + b[j2] * absR[i][j1]
            if (abs(t[i2] * r[i1][j] - t[i1] * r[i2][j]) >= ra + rb) return false
        }
    }
    return true
}

/** Ray parameter where a body-frame ray first meets one of [boxes], 0 from inside, or -1 on a miss. */
fun rayEnterBoxes(boxes: List<ModelBox>, ox: Double, oy: Double, oz: Double, dx: Double, dy: Double, dz: Double): Double {
    var best = -1.0
    for (b in boxes) {
        val near = max(0.0, max(slabNear(ox - b.cx, dx, b.hx), max(slabNear(oy - b.cy, dy, b.hy), slabNear(oz - b.cz, dz, b.hz))))
        val far = min(slabFar(ox - b.cx, dx, b.hx), min(slabFar(oy - b.cy, dy, b.hy), slabFar(oz - b.cz, dz, b.hz)))
        if (near <= far && (best < 0.0 || near < best)) best = near
    }
    return best
}

// A ray parallel to a slab is inside it for all t, or never.
private fun slabNear(o: Double, d: Double, h: Double): Double = when {
    abs(d) >= EPSILON -> min((-h - o) / d, (h - o) / d)
    abs(o) <= h -> Double.NEGATIVE_INFINITY
    else -> Double.POSITIVE_INFINITY
}

private fun slabFar(o: Double, d: Double, h: Double): Double = when {
    abs(d) >= EPSILON -> max((-h - o) / d, (h - o) / d)
    abs(o) <= h -> Double.POSITIVE_INFINITY
    else -> Double.NEGATIVE_INFINITY
}
