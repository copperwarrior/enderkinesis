package org.shipwrights.enderkinesis.body

import kotlin.math.asinh
import kotlin.math.cosh
import kotlin.math.sinh
import kotlin.math.sqrt
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc

private const val CATENARY_BISECTIONS = 100
private const val MIN_SPAN = 1.0e-3

/**
 * [segments] + 1 points spaced evenly along the hanging catenary of arc [length] from [a] to [b], down being -Y: the
 * rest shape of a chain of that length. Null when [length] is not longer than the straight line or the ends are one
 * above the other.
 */
internal fun catenaryPath(a: Vector3dc, b: Vector3dc, length: Double, segments: Int): List<Vector3dc>? {
    require(segments >= 1) { "segments $segments" }
    val dx = b.x() - a.x()
    val dz = b.z() - a.z()
    val h = sqrt(dx * dx + dz * dz)
    val v = b.y() - a.y()
    if (!length.isFinite() || h < MIN_SPAN || length * length <= h * h + v * v) return null
    // sqrt(L² − v²) = 2c·sinh(h / 2c) falls with c, so a log bisection finds c.
    val target = sqrt(length * length - v * v)
    var lo = h * 1.0e-3
    var hi = h * 1.0e6
    repeat(CATENARY_BISECTIONS) {
        val mid = sqrt(lo * hi)
        if (2.0 * mid * sinh(h / (2.0 * mid)) > target) lo = mid else hi = mid
    }
    val c = sqrt(lo * hi)
    // y(x) = c·cosh((x − x0) / c) + k through (0, 0) and (h, v); s(x) is the arc from x = 0.
    val x0 = h / 2.0 - c * asinh(v / (2.0 * c * sinh(h / (2.0 * c))))
    val s0 = sinh(-x0 / c)
    val y0 = c * cosh(-x0 / c)
    val ux = dx / h
    val uz = dz / h
    return List(segments + 1) { i ->
        when (i) {
            0 -> Vector3d(a)
            segments -> Vector3d(b)
            else -> {
                val x = x0 + c * asinh(length * i / segments / c + s0)
                Vector3d(a.x() + ux * x, a.y() + c * cosh((x - x0) / c) - y0, a.z() + uz * x)
            }
        }
    }
}

/**
 * A plan whose links sit on the rest catenary between the staples, for a chain that [GreatChainNative] creates hanging.
 * It needs no lay solve, as the lay shape is not used; the least link count for [slack] is kept. Falls back to
 * [planGreatChain] when there is no catenary.
 */
fun planHangingGreatChain(a: StapleFrame, b: StapleFrame, slack: Double, accept: (ChainPlanResult.Made) -> Boolean): ChainPlanResult {
    val links = greatChainLeastLinks(a.hook.distance(b.hook), slack)
    if (links > GREAT_CHAIN_MAX_LINKS) return ChainPlanResult.Failed(ChainPlanFailure.TOO_LONG)
    val path = catenaryPath(a.hook, b.hook, links * GreatChainLinkMeasure.maxPitch, links)
        ?: return planGreatChain(a, b, slack, accept)
    val centres = ArrayList<Vector3dc>(links)
    val rotations = ArrayList<Quaterniondc>(links)
    val dir = Vector3d()
    for (i in 0 until links) {
        centres.add(Vector3d(path[i]).add(path[i + 1]).mul(0.5))
        path[i + 1].sub(path[i], dir).normalize()
        // A link's long axis is +Y; each next link turns a quarter about it to interlock.
        val turn = Quaterniond().rotationTo(0.0, 1.0, 0.0, dir.x, dir.y, dir.z)
        if (i % 2 == 1) turn.rotateY(Math.PI / 2)
        rotations.add(turn)
    }
    val made = ChainPlanResult.Made(centres, rotations)
    return if (accept(made)) made else ChainPlanResult.Failed(ChainPlanFailure.BLOCKED)
}
