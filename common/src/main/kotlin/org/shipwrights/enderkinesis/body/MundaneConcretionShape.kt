@file:OptIn(VsBeta::class)

package org.shipwrights.enderkinesis.body

import org.joml.Matrix3d
import org.joml.Matrix3dc
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.shape.CompoundBodyShapeData
import org.valkyrienskies.mod.common.vsCore
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

private const val PX = 1.0 / 16.0
private const val GRID_STEP = 1.0 / 32.0

/** An oriented box in the body frame: centre relative to the centre of mass, half lengths, and axes as the columns of [axes]. */
class ConcretionBox(
    val cx: Double, val cy: Double, val cz: Double,
    val hx: Double, val hy: Double, val hz: Double,
    val axes: Matrix3dc,
) {
    /** Turn of the box in the body frame, for the VS child. */
    val turn: Quaterniondc = Quaterniond().setFromNormalized(axes)

    /** Coordinate along box axis 0 of the body-frame offset from the box centre. */
    fun localX(dx: Double, dy: Double, dz: Double): Double = axes.m00() * dx + axes.m01() * dy + axes.m02() * dz
    fun localY(dx: Double, dy: Double, dz: Double): Double = axes.m10() * dx + axes.m11() * dy + axes.m12() * dz
    fun localZ(dx: Double, dy: Double, dz: Double): Double = axes.m20() * dx + axes.m21() * dy + axes.m22() * dz

    fun contains(px: Double, py: Double, pz: Double): Boolean {
        val dx = px - cx
        val dy = py - cy
        val dz = pz - cz
        return abs(localX(dx, dy, dz)) <= hx && abs(localY(dx, dy, dz)) <= hy && abs(localZ(dx, dy, dz)) <= hz
    }
}

/** Uniform-density mass data of the union of the boxes. The body origin is the centre of mass, so the joint and forces need no offset. */
class ConcretionMassProperties(
    val boxes: List<ConcretionBox>,
    /** Centre of mass in the block frame of the model: origin at the big cube's centre, y up, x and y mirrored from the part frame. */
    val modelCentre: Vector3dc,
    /** About the centre of mass, in body axes. */
    val inertia: Matrix3dc,
    val boundingRadius: Double,
)

private class FrameBox(val centre: Vector3d, val axes: Matrix3d, val half: Double)

/** The block frame has y up and x mirrored: F = diag(-1, -1, 1), so a turn R becomes F R F. */
private fun frameBox(c: ClumpCube): FrameBox {
    val turn = Matrix3d().rotationZYX(c.rz.toDouble(), c.ry.toDouble(), c.rx.toDouble())
    val centre = turn.transform(Vector3d(0.0, c.centreYPx.toDouble(), 0.0))
        .add(c.x.toDouble(), c.y.toDouble() - CLUMP_ANCHOR_Y_PX, c.z.toDouble())
    centre.set(-centre.x, -centre.y, centre.z).mul(PX)
    turn.m02 = -turn.m02
    turn.m12 = -turn.m12
    turn.m20 = -turn.m20
    turn.m21 = -turn.m21
    return FrameBox(centre, turn, c.sizePx * 0.5 * PX)
}

/** Samples the union on a grid of [GRID_STEP] cells; a box has no overlap-free formula once it turns. */
fun concretionMassProperties(cubes: List<ClumpCube>, mass: Double): ConcretionMassProperties {
    require(cubes.isNotEmpty() && mass > 0.0)
    val frames = cubes.map { frameBox(it) }
    val boxes = frames.map { ConcretionBox(it.centre.x, it.centre.y, it.centre.z, it.half, it.half, it.half, it.axes) }
    val lo = Vector3d(Double.MAX_VALUE)
    val hi = Vector3d(-Double.MAX_VALUE)
    val corner = Vector3d()
    for (b in boxes) for (i in 0..7) {
        corner.set(if (i and 1 == 0) -b.hx else b.hx, if (i and 2 == 0) -b.hy else b.hy, if (i and 4 == 0) -b.hz else b.hz)
        b.axes.transform(corner).add(b.cx, b.cy, b.cz)
        lo.min(corner)
        hi.max(corner)
    }
    val cells = ArrayList<Vector3d>()
    var x = lo.x + GRID_STEP * 0.5
    while (x < hi.x) {
        var y = lo.y + GRID_STEP * 0.5
        while (y < hi.y) {
            var z = lo.z + GRID_STEP * 0.5
            while (z < hi.z) {
                if (boxes.any { it.contains(x, y, z) }) cells.add(Vector3d(x, y, z))
                z += GRID_STEP
            }
            y += GRID_STEP
        }
        x += GRID_STEP
    }
    check(cells.isNotEmpty()) { "the clump has no volume" }
    val com = Vector3d()
    for (c in cells) com.add(c)
    com.div(cells.size.toDouble())
    val cellMass = mass / cells.size
    // A cell of side s has m s²/12 per squared coordinate.
    val own = cellMass * GRID_STEP * GRID_STEP / 12.0
    val inertia = Matrix3d().zero()
    for (c in cells) {
        val rx = c.x - com.x
        val ry = c.y - com.y
        val rz = c.z - com.z
        inertia.m00 += cellMass * (ry * ry + rz * rz) + 2.0 * own
        inertia.m11 += cellMass * (rx * rx + rz * rz) + 2.0 * own
        inertia.m22 += cellMass * (rx * rx + ry * ry) + 2.0 * own
        inertia.m01 -= cellMass * rx * ry
        inertia.m02 -= cellMass * rx * rz
        inertia.m12 -= cellMass * ry * rz
    }
    inertia.m10 = inertia.m01
    inertia.m20 = inertia.m02
    inertia.m21 = inertia.m12
    val relative = boxes.map { b ->
        ConcretionBox(b.cx - com.x, b.cy - com.y, b.cz - com.z, b.hx, b.hy, b.hz, b.axes)
    }
    var radius = 0.0
    for (b in relative) for (i in 0..7) {
        corner.set(if (i and 1 == 0) -b.hx else b.hx, if (i and 2 == 0) -b.hy else b.hy, if (i and 4 == 0) -b.hz else b.hz)
        b.axes.transform(corner).add(b.cx, b.cy, b.cz)
        radius = max(radius, corner.length())
    }
    return ConcretionMassProperties(relative, com, inertia, radius)
}

/** kg. A free lump's resistance and hold scale with it, and it makes the lump hard to push. */
const val CONCRETION_MASS = 20000.0

val CONCRETION: ConcretionMassProperties = concretionMassProperties(MUNDANE_CLUMP_CUBES, CONCRETION_MASS)

/** The VS collision shape: one box child for each cuboid. Physics, entity collision and the renderer all come from [CONCRETION]. */
val concretionBodyShape: CompoundBodyShapeData by lazy {
    vsCore.newCompoundBodyShape(
        CONCRETION.boxes.map { b ->
            CompoundBodyShapeData.Child(
                shape = vsCore.newBoxBodyShape(Vector3d(b.hx * 2.0, b.hy * 2.0, b.hz * 2.0)),
                position = Vector3d(b.cx, b.cy, b.cz),
                rotation = b.turn,
            )
        },
    )
}

/**
 * Counts the cells within [margin] of any box of the lump that pass [probe]. [rotation] turns body axes into the
 * frame of the centre. At most 125 cells, since the bounding radius plus margin is under 2.
 */
fun countCellsTouching(cx: Double, cy: Double, cz: Double, rotation: Matrix3dc, margin: Double, probe: CellProbe): Int =
    cellsTouching(cx, cy, cz, rotation, margin, probe, firstOnly = false)

/** [countCellsTouching] > 0, but stops at the first cell. */
fun anyCellTouching(cx: Double, cy: Double, cz: Double, rotation: Matrix3dc, margin: Double, probe: CellProbe): Boolean =
    cellsTouching(cx, cy, cz, rotation, margin, probe, firstOnly = true) > 0

@Suppress("LongParameterList") // The lump pose, the margin, the probe and the stop rule.
private fun cellsTouching(
    cx: Double, cy: Double, cz: Double, rotation: Matrix3dc, margin: Double, probe: CellProbe, firstOnly: Boolean,
): Int {
    require(margin in 0.0..0.5) { "margin must be in 0..0.5, was $margin" }
    val reach = CONCRETION.boundingRadius + margin
    var count = 0
    // The lump turn times each box turn does not depend on the cell, so it is done once for each box.
    val turns = boxTurns.get()
    for (i in turns.indices) rotation.mul(CONCRETION.boxes[i].axes, turns[i])
    for (x in floor(cx - reach).toInt()..floor(cx + reach).toInt()) {
        for (y in floor(cy - reach).toInt()..floor(cy + reach).toInt()) {
            for (z in floor(cz - reach).toInt()..floor(cz + reach).toInt()) {
                if (boxesOverlapCell(cx, cy, cz, rotation, turns, x, y, z, margin) && probe.test(x, y, z)) {
                    count++
                    if (firstOnly) return count
                }
            }
        }
    }
    return count
}

/** True when a box of the lump overlaps the cell grown by [margin] on each side. */
fun lumpOverlapsCell(cx: Double, cy: Double, cz: Double, rotation: Matrix3dc, x: Int, y: Int, z: Int, margin: Double): Boolean {
    val turns = boxTurns.get()
    for (i in turns.indices) rotation.mul(CONCRETION.boxes[i].axes, turns[i])
    return boxesOverlapCell(cx, cy, cz, rotation, turns, x, y, z, margin)
}

/** [turns] holds the lump turn times each box turn, in the cell frame. */
private fun boxesOverlapCell(
    cx: Double, cy: Double, cz: Double, rotation: Matrix3dc, turns: Array<Matrix3d>, x: Int, y: Int, z: Int, margin: Double,
): Boolean {
    for (i in turns.indices) {
        val b = CONCRETION.boxes[i]
        val tx = cx + rotation.m00() * b.cx + rotation.m10() * b.cy + rotation.m20() * b.cz - (x + 0.5)
        val ty = cy + rotation.m01() * b.cx + rotation.m11() * b.cy + rotation.m21() * b.cz - (y + 0.5)
        val tz = cz + rotation.m02() * b.cx + rotation.m12() * b.cy + rotation.m22() * b.cz - (z + 0.5)
        if (boxOverlapsCube(tx, ty, tz, turns[i], b.hx, b.hy, b.hz, 0.5 + margin)) return true
    }
    return false
}

// Physics and server threads both call the cell test; a ThreadLocal keeps the product matrix off the heap each call.
private val boxTurns: ThreadLocal<Array<Matrix3d>> = ThreadLocal.withInitial { Array(CONCRETION.boxes.size) { Matrix3d() } }

private const val SAT_EPSILON = 1.0e-9

/**
 * Separating-axis test of an oriented box against an axis-aligned cube of half size [a] (Ericson, RTCD 4.4.1).
 * t is the box centre minus the cube centre; the box axes are the columns of [r].
 */
@Suppress("CyclomaticComplexMethod", "ReturnCount") // The 15 SAT axes read best as one flat list.
internal fun boxOverlapsCube(tx: Double, ty: Double, tz: Double, r: Matrix3dc, b0: Double, b1: Double, b2: Double, a: Double): Boolean {
    // rIJ: world axis I against box axis J.
    val r00 = r.m00()
    val r01 = r.m10()
    val r02 = r.m20()
    val r10 = r.m01()
    val r11 = r.m11()
    val r12 = r.m21()
    val r20 = r.m02()
    val r21 = r.m12()
    val r22 = r.m22()
    val a00 = abs(r00) + SAT_EPSILON
    val a01 = abs(r01) + SAT_EPSILON
    val a02 = abs(r02) + SAT_EPSILON
    val a10 = abs(r10) + SAT_EPSILON
    val a11 = abs(r11) + SAT_EPSILON
    val a12 = abs(r12) + SAT_EPSILON
    val a20 = abs(r20) + SAT_EPSILON
    val a21 = abs(r21) + SAT_EPSILON
    val a22 = abs(r22) + SAT_EPSILON
    if (abs(tx) > a + b0 * a00 + b1 * a01 + b2 * a02) return false
    if (abs(ty) > a + b0 * a10 + b1 * a11 + b2 * a12) return false
    if (abs(tz) > a + b0 * a20 + b1 * a21 + b2 * a22) return false
    if (abs(tx * r00 + ty * r10 + tz * r20) > a * (a00 + a10 + a20) + b0) return false
    if (abs(tx * r01 + ty * r11 + tz * r21) > a * (a01 + a11 + a21) + b1) return false
    if (abs(tx * r02 + ty * r12 + tz * r22) > a * (a02 + a12 + a22) + b2) return false
    if (abs(tz * r10 - ty * r20) > a * (a20 + a10) + b1 * a02 + b2 * a01) return false
    if (abs(tz * r11 - ty * r21) > a * (a21 + a11) + b0 * a02 + b2 * a00) return false
    if (abs(tz * r12 - ty * r22) > a * (a22 + a12) + b0 * a01 + b1 * a00) return false
    if (abs(tx * r20 - tz * r00) > a * (a20 + a00) + b1 * a12 + b2 * a11) return false
    if (abs(tx * r21 - tz * r01) > a * (a21 + a01) + b0 * a12 + b2 * a10) return false
    if (abs(tx * r22 - tz * r02) > a * (a22 + a02) + b0 * a11 + b1 * a10) return false
    if (abs(ty * r00 - tx * r10) > a * (a10 + a00) + b1 * a22 + b2 * a21) return false
    if (abs(ty * r01 - tx * r11) > a * (a11 + a01) + b0 * a22 + b2 * a20) return false
    if (abs(ty * r02 - tx * r12) > a * (a12 + a02) + b0 * a21 + b1 * a20) return false
    return true
}

/** Ray parameter where the body-frame ray first meets a box, 0 from inside, or -1 on a miss. */
fun concretionRayEnter(ox: Double, oy: Double, oz: Double, dx: Double, dy: Double, dz: Double): Double {
    var best = -1.0
    for (b in CONCRETION.boxes) {
        val px = ox - b.cx
        val py = oy - b.cy
        val pz = oz - b.cz
        val t = rayBoxEnter(
            b.localX(px, py, pz), b.localY(px, py, pz), b.localZ(px, py, pz),
            b.localX(dx, dy, dz), b.localY(dx, dy, dz), b.localZ(dx, dy, dz),
            b.hx, b.hy, b.hz,
        )
        if (t >= 0.0 && (best < 0.0 || t < best)) best = t
    }
    return best
}

/** Slab test against a box centred at the origin. */
private fun rayBoxEnter(ox: Double, oy: Double, oz: Double, dx: Double, dy: Double, dz: Double, hx: Double, hy: Double, hz: Double): Double {
    val nx = slabNear(ox, dx, hx)
    val ny = slabNear(oy, dy, hy)
    val nz = slabNear(oz, dz, hz)
    val fx = slabFar(ox, dx, hx)
    val fy = slabFar(oy, dy, hy)
    val fz = slabFar(oz, dz, hz)
    val near = max(0.0, max(nx, max(ny, nz)))
    val far = min(fx, min(fy, fz))
    return if (near <= far) near else -1.0
}

// A ray parallel to a slab is inside it for all t, or never.
private fun slabNear(o: Double, d: Double, h: Double): Double = when {
    abs(d) >= SAT_EPSILON -> min((-h - o) / d, (h - o) / d)
    abs(o) <= h -> Double.NEGATIVE_INFINITY
    else -> Double.POSITIVE_INFINITY
}

private fun slabFar(o: Double, d: Double, h: Double): Double = when {
    abs(d) >= SAT_EPSILON -> max((-h - o) / d, (h - o) / d)
    abs(o) <= h -> Double.POSITIVE_INFINITY
    else -> Double.NEGATIVE_INFINITY
}

/** Distance from a body-frame point to the nearest box surface, 0 inside. */
fun concretionDistance(px: Double, py: Double, pz: Double): Double {
    var best = Double.MAX_VALUE
    for (b in CONCRETION.boxes) {
        val dx = px - b.cx
        val dy = py - b.cy
        val dz = pz - b.cz
        val gx = max(0.0, abs(b.localX(dx, dy, dz)) - b.hx)
        val gy = max(0.0, abs(b.localY(dx, dy, dz)) - b.hy)
        val gz = max(0.0, abs(b.localZ(dx, dy, dz)) - b.hz)
        best = min(best, sqrt(gx * gx + gy * gy + gz * gz))
    }
    return best
}
