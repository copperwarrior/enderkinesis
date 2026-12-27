package org.shipwrights.enderkinesis.body

import org.joml.Matrix3d
import org.joml.Matrix3dc
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

private const val PX = 1.0 / 16.0

/** A chain is never longer than this many links: each link is one VS body. */
const val GREAT_CHAIN_MAX_LINKS = 64

/** Link boxes shrink by this for the block and other-chain tests, so faces that only touch do not count. */
const val GREAT_CHAIN_PLACE_SHRINK = 0.25 * PX

/** Link counts tried past the straight-line least: a span between staples that face away loops out and back. */
private const val EXTRA_LINKS = 32

/**
 * One anchor's staple in a frame: [hook] is the centre of the staple hole, [out] points from the plate through the
 * staple, [across] runs along the staple's top bar, and [normal] is the hole normal. All unit vectors are orthogonal.
 */
class StapleFrame(val hook: Vector3dc, val out: Vector3dc, val across: Vector3dc, val normal: Vector3dc)

/** The staple of an anchor whose block centre is [blockCentre], with the axes of its state. */
fun stapleFrameAt(blockCentre: Vector3dc, out: Vector3dc, across: Vector3dc, normal: Vector3dc): StapleFrame {
    val o = GreatChainStapleMeasure.hookOffset
    val hook = Vector3d(blockCentre).fma(o.x(), normal).fma(o.y(), out).fma(o.z(), across)
    return StapleFrame(hook, out, across, normal)
}

enum class ChainPlanFailure { TOO_LONG, BLOCKED }

sealed interface ChainPlanResult {
    /** Link i has its centre at centres[i] and turns link body axes to the frame of the staples by rotations[i]. */
    class Made(val centres: List<Vector3dc>, val rotations: List<Quaterniondc>) : ChainPlanResult {
        val count: Int get() = centres.size
    }

    class Failed(val reason: ChainPlanFailure) : ChainPlanResult
}

/** Item cost of a chain: one Great Chain for each link. */
fun greatChainCost(links: Int): Int {
    require(links >= 0)
    return links
}

/** Link spacing that the lay counts with: the tightest interlock gap. Links at rest hang wider, at [GreatChainLinkMeasure.maxPitch]. */
val greatChainLayPitch: Double get() = 2.0 * GreatChainLinkMeasure.barToCentre - GreatChainInterlock.MIN_GAP

/** The fewest links for a hook-to-hook [distance] with [slack] times the straight line in lay pitches. */
fun greatChainLeastLinks(distance: Double, slack: Double = 1.0): Int {
    require(distance >= 0.0 && distance.isFinite()) { "distance $distance" }
    require(slack > 0.0 && slack.isFinite()) { "slack $slack" }
    return max(1, floor(distance * slack / greatChainLayPitch).toInt())
}

/**
 * Lays links from staple [a] to staple [b], threaded as a real chain: each bar passes through the hole of the next
 * link, the end bars pass through the staple holes, and no two boxes meet, so contacts hold the chain from the first
 * tick. The fewest links that close and are clear win, and [accept] tests each lay against the world.
 */
fun planGreatChain(a: StapleFrame, b: StapleFrame, slack: Double = 1.0, accept: (ChainPlanResult.Made) -> Boolean = { true }): ChainPlanResult {
    val least = greatChainLeastLinks(a.hook.distance(b.hook), slack)
    if (least > GREAT_CHAIN_MAX_LINKS) return ChainPlanResult.Failed(ChainPlanFailure.TOO_LONG)
    val start = stapleAsLink(a, goal = false)
    val goal = stapleAsLink(b, goal = true)
    for (links in least..min(GREAT_CHAIN_MAX_LINKS, least + EXTRA_LINKS)) {
        val poses = ChainLaySolver(start, goal, links).solve() ?: continue
        val lay = ChainPlanResult.Made(poses.map { it.centre }, poses.map { Quaterniond().setFromNormalized(it.turn) })
        if (layIsClear(lay, a, b) && accept(lay)) return lay
    }
    return ChainPlanResult.Failed(ChainPlanFailure.BLOCKED)
}

/** An oriented box: centre, axes as matrix columns, half lengths. */
internal class OrientedBox(val centre: Vector3dc, val turn: Matrix3dc, val half: Vector3dc)

/** The staple's boxes as VS2 builds them from the block shape: the anchor model cuboids turned to the staple. */
internal fun stapleBoxes(staple: StapleFrame): List<OrientedBox> {
    val turn = Matrix3d(staple.normal, staple.out, staple.across)
    val blockCentre = Vector3d(staple.hook).sub(turn.transform(Vector3d(GreatChainStapleMeasure.hookOffset)))
    return GREAT_CHAIN_ANCHOR_CUBOIDS_PX.map { c ->
        val local = Vector3d((c[0] + c[3]) * 0.5 - 8.0, (c[1] + c[4]) * 0.5 - 8.0, (c[2] + c[5]) * 0.5 - 8.0).mul(PX)
        OrientedBox(
            turn.transform(local).add(blockCentre), turn,
            Vector3d((c[3] - c[0]) * 0.5, (c[4] - c[1]) * 0.5, (c[5] - c[2]) * 0.5).mul(PX),
        )
    }
}

/** The link boxes of a link at [centre] turned by [turn], each shrunk by [shrink]. */
internal fun linkBoxes(centre: Vector3dc, turn: Matrix3dc, shrink: Double): List<OrientedBox> = GREAT_CHAIN_LINK.boxes.map { b ->
    OrientedBox(turn.transform(Vector3d(b.cx, b.cy, b.cz)).add(centre), turn, Vector3d(b.hx - shrink, b.hy - shrink, b.hz - shrink))
}

internal fun boxesMeet(one: List<OrientedBox>, other: List<OrientedBox>): Boolean =
    one.any { x -> other.any { y -> orientedBoxesOverlap(x.centre, x.turn, x.half, y.centre, y.turn, y.half) } }

/** True when two links with these poses overlap by more than [GREAT_CHAIN_PLACE_SHRINK]. Allocates. */
internal fun linksOverlap(ca: Vector3dc, ra: Quaterniondc, cb: Vector3dc, rb: Quaterniondc): Boolean {
    if (ca.distance(cb) >= 2.0 * GREAT_CHAIN_LINK.boundingRadius) return false
    return boxesMeet(
        linkBoxes(ca, Matrix3d().set(ra), GREAT_CHAIN_PLACE_SHRINK),
        linkBoxes(cb, Matrix3d().set(rb), GREAT_CHAIN_PLACE_SHRINK),
    )
}

/** True when no two links meet and no link meets a staple, so every contact can be on from the first tick. Allocates. */
internal fun layIsClear(lay: ChainPlanResult.Made, a: StapleFrame, b: StapleFrame): Boolean {
    val staples = stapleBoxes(a) + stapleBoxes(b)
    val boxes = List(lay.count) { linkBoxes(lay.centres[it], Matrix3d().set(lay.rotations[it]), 0.0) }
    val reach = 2.0 * GREAT_CHAIN_LINK.boundingRadius
    for (i in 0 until lay.count) {
        if (boxesMeet(boxes[i], staples)) return false
        for (j in i + 1 until lay.count) {
            if (lay.centres[i].distance(lay.centres[j]) < reach && boxesMeet(boxes[i], boxes[j])) return false
        }
    }
    return true
}

/** Calls [run] with each maximal index range [from, to) of 0 until [size] whose indices all [keep]: the pieces of a split chain. */
internal inline fun forEachRun(size: Int, keep: (Int) -> Boolean, run: (Int, Int) -> Unit) {
    var from = -1
    for (i in 0..size) {
        val kept = i < size && keep(i)
        if (kept && from < 0) from = i
        if (!kept && from >= 0) {
            run(from, i)
            from = -1
        }
    }
}
