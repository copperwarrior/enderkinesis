package org.shipwrights.enderkinesis.body

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.level.block.state.properties.AttachFace
import org.joml.Matrix3d
import org.joml.Vector3d
import org.joml.Vector3dc
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.shipwrights.enderkinesis.block.greatChainAnchorShape
import org.shipwrights.enderkinesis.block.stapleAxes
import kotlin.math.abs

class GreatChainPlanTest {

    @Test
    fun `the anchor block shape fits the VS2 terrain shape limits in every state`() {
        for (face in AttachFace.entries) for (facing in Direction.Plane.HORIZONTAL) {
            val boxes = ArrayList<IntArray>()
            greatChainAnchorShape(stapleAxes(face, facing)).forAllBoxes { x0, y0, z0, x1, y1, z1 ->
                boxes.add(intArrayOf(px16(x0), px16(y0), px16(z0), px16(x1) - 1, px16(y1) - 1, px16(z1) - 1))
            }
            assertTrue(VsTerrainBudget.fits(boxes)) { "$face $facing would collide as a full cube" }
        }
    }

    private fun px16(v: Double) = Math.round(v * 16.0).toInt()

    @Test
    fun `every lay is threaded with no box overlap, for many anchor pairs`() {
        val far = listOf(BlockPos(0, 6, 0), BlockPos(6, 0, 0), BlockPos(4, 3, -5))
        // Next to each other, a staple can face into the other anchor; only a made lay must hold there.
        val near = listOf(BlockPos(1, 0, 0))
        val states = AttachFace.entries.flatMap { face -> Direction.Plane.HORIZONTAL.map { face to it } }
        val pairs = states.flatMap { a -> states.map { b -> a to b } }
        // The solves take nearly all the time and share no state. Turned pairs stay in: rounding can give them other lays.
        pairs.parallelStream().forEach { (stateA, stateB) ->
            val a = staple(BlockPos.ZERO, stateA.first, stateA.second)
            for (offset in far + near) {
                val b = staple(offset, stateB.first, stateB.second)
                val result = planGreatChain(a, b)
                if (offset in near && result is ChainPlanResult.Failed) continue
                val where = "${stateA.first} ${stateA.second} to ${stateB.first} ${stateB.second} at $offset"
                assertTrue(result is ChainPlanResult.Made) { "$where: ${(result as? ChainPlanResult.Failed)?.reason}" }
                assertThreadedAndClear(result as ChainPlanResult.Made, a, b, where)
            }
        }
    }

    @Test
    fun `the interlock limits always thread two links and keep links two apart clear`() {
        val random = java.util.Random(7)
        val numbers = DoubleArray(GreatChainInterlock.PARAMS)
        val one = LinkPose()
        val two = LinkPose()
        val both = LinkPose()
        val free = DoubleArray(2 * GreatChainInterlock.PARAMS)
        repeat(4000) { sample ->
            // Large free numbers reach the edge of the limits.
            val reach = if (sample % 2 == 0) 8.0 else 1.5
            for (k in free.indices) free[k] = (random.nextDouble() * 2.0 - 1.0) * reach
            GreatChainInterlock.limited(free, 0, numbers)
            GreatChainInterlock.local(numbers[0], numbers[1], numbers[2], numbers[3], one, Vector3d())
            GreatChainInterlock.limited(free, GreatChainInterlock.PARAMS, numbers)
            GreatChainInterlock.local(numbers[0], numbers[1], numbers[2], numbers[3], two, Vector3d())
            both.setThen(one, two, Vector3d())
            val origin = LinkPose()
            assertTrue(pairThreaded(origin, one)) { "free numbers ${free.toList()} do not thread" }
            assertFalse(boxesMeet(linkBoxes(origin.centre, origin.turn, 0.0), linkBoxes(one.centre, one.turn, 0.0)))
            assertFalse(boxesMeet(linkBoxes(origin.centre, origin.turn, 0.0), linkBoxes(both.centre, both.turn, 0.0))) {
                "links two apart meet at ${free.toList()}"
            }
        }
    }

    @Test
    fun `only a span past the link cap is refused`() {
        val far = planGreatChain(
            staple(BlockPos(0, 0, 0), AttachFace.FLOOR, Direction.NORTH),
            staple(BlockPos(0, 200, 0), AttachFace.CEILING, Direction.NORTH),
        )
        assertEquals(ChainPlanFailure.TOO_LONG, (far as ChainPlanResult.Failed).reason)
    }

    @Test
    fun `the safety joints act only past a real interlock`() {
        val m = GreatChainLinkMeasure
        assertTrue(GreatChainJointReach.link > m.maxPitch)
        val a = staple(BlockPos(0, 0, 0), AttachFace.FLOOR, Direction.NORTH)
        val plan = made(a, staple(BlockPos(3, 2, 5), AttachFace.WALL, Direction.SOUTH))
        assertTrue(plan.centres.first().distance(a.hook) < GreatChainJointReach.anchor)
    }

    @Test
    fun `a split keeps each unbroken run`() {
        val runs = ArrayList<Pair<Int, Int>>()
        val kept = booleanArrayOf(true, true, false, true, false, false, true)
        forEachRun(kept.size, { kept[it] }) { from, to -> runs.add(from to to) }
        assertEquals(listOf(0 to 2, 3 to 4, 6 to 7), runs)
        runs.clear()
        forEachRun(3, { false }) { from, to -> runs.add(from to to) }
        assertTrue(runs.isEmpty())
    }

    /**
     * Each neighbour pair is linked: the far bar of one crosses the ring plane of the next inside its hole, and the
     * near bar of the next crosses the ring plane of the one before inside its hole. Each end bar crosses its staple
     * hole, and the staple's top bar crosses the end link's hole. No link box meets another or a staple box.
     */
    private fun assertThreadedAndClear(plan: ChainPlanResult.Made, a: StapleFrame, b: StapleFrame, where: String) {
        val poses = plan.centres.indices.map { LinkPose(Vector3d(plan.centres[it]), Matrix3d().set(plan.rotations[it])) }
        for (i in 0 until plan.count - 1) assertTrue(pairThreaded(poses[i], poses[i + 1])) { "$where: links $i and ${i + 1} are not linked" }
        assertTrue(stapleThreaded(a, poses.first(), -1.0)) { "$where: the first link is not in staple A" }
        assertTrue(stapleThreaded(b, poses.last(), 1.0)) { "$where: the last link is not in staple B" }
        assertTrue(layIsClear(plan, a, b)) { "$where: boxes meet" }
        val boxes = poses.map { linkBoxes(it.centre, it.turn, 0.0) }
        for (i in boxes.indices) for (j in i + 1 until boxes.size) {
            assertFalse(boxesMeet(boxes[i], boxes[j])) { "$where: links $i and $j meet" }
        }
        for (i in boxes.indices) assertFalse(boxesMeet(boxes[i], stapleBoxes(a) + stapleBoxes(b))) { "$where: link $i meets a staple" }
    }

    private fun pairThreaded(one: LinkPose, next: LinkPose): Boolean {
        val m = GreatChainLinkMeasure
        val far = Vector3d(one.centre).fma(m.barToCentre, one.turn.getColumn(1, Vector3d()))
        val near = Vector3d(next.centre).fma(-m.barToCentre, next.turn.getColumn(1, Vector3d()))
        return pierces(far, one.turn.getColumn(2, Vector3d()), next, linkHoleHalfLong(), linkHoleHalfWide()) &&
            pierces(near, next.turn.getColumn(2, Vector3d()), one, linkHoleHalfLong(), linkHoleHalfWide())
    }

    /** [side] -1 for the near bar (staple A), 1 for the far bar (staple B). */
    private fun stapleThreaded(s: StapleFrame, link: LinkPose, side: Double): Boolean {
        val m = GreatChainLinkMeasure
        val sm = GreatChainStapleMeasure
        val bar = Vector3d(link.centre).fma(side * m.barToCentre, link.turn.getColumn(1, Vector3d()))
        val staple = LinkPose(Vector3d(s.hook), Matrix3d(s.normal, s.out, s.across))
        val top = Vector3d(s.hook).fma(sm.topBarOut, s.out)
        return pierces(bar, link.turn.getColumn(2, Vector3d()), staple, sm.holeHalfOut, sm.holeHalfAcross) &&
            pierces(top, s.across, link, linkHoleHalfLong(), linkHoleHalfWide())
    }

    /**
     * True when the bar from [centre] along [axis] (the link bar length) crosses the ring plane (body X = 0) of [host]
     * at a point inside its hole: |Y| < [halfLong] and |Z| < [halfWide].
     */
    private fun pierces(centre: Vector3dc, axis: Vector3dc, host: LinkPose, halfLong: Double, halfWide: Double): Boolean {
        val back = Matrix3d(host.turn).transpose()
        val at = back.transform(Vector3d(centre).sub(host.centre))
        val along = back.transform(Vector3d(axis))
        if (abs(along.x) < 1e-6) return false
        val t = -at.x / along.x
        if (abs(t) > barHalfLength()) return false
        return abs(at.y + t * along.y) < halfLong && abs(at.z + t * along.z) < halfWide
    }

    private fun barHalfLength() = GREAT_CHAIN_LINK.boxes.maxOf { it.cy + it.hy }.let { top -> GREAT_CHAIN_LINK.boxes.first { it.cy + it.hy == top }.hz }

    private fun linkHoleHalfLong() = GreatChainLinkMeasure.halfLength - GreatChainLinkMeasure.barThickness

    /** Half the gap between the two side posts of a link. */
    private fun linkHoleHalfWide() = GREAT_CHAIN_LINK.boxes.filter { abs(it.cy) < 1e-9 }.minOf { abs(it.cz) - it.hz }

    private fun staple(pos: BlockPos, face: AttachFace, facing: Direction): StapleFrame {
        val axes = stapleAxes(face, facing)
        return stapleFrameAt(Vector3d(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5), axes.out.toVector(), axes.across.toVector(), axes.normal.toVector())
    }

    private fun Direction.toVector() = Vector3d(stepX.toDouble(), stepY.toDouble(), stepZ.toDouble())

    private fun made(a: StapleFrame, b: StapleFrame): ChainPlanResult.Made {
        val result = planGreatChain(a, b)
        assertTrue(result is ChainPlanResult.Made) { "plan failed: ${(result as? ChainPlanResult.Failed)?.reason}" }
        return result as ChainPlanResult.Made
    }
}
