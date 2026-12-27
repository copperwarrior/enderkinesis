package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import io.netty.buffer.Unpooled
import java.util.Random
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.network.FriendlyByteBuf
import org.joml.Matrix4d
import org.joml.Vector3d
import org.joml.Vector3dc
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.floor

class StrikePlanTest {
    /** A solid box hull at 0, and flat ground at [GROUND_Y]. The ship's frame is the world's, moved by [shipToWorld]. */
    private class BoxField(val half: Vector3d) : StrikeField {
        private val lo = Vector3d(half).negate()

        override fun hull(from: Vector3dc, to: Vector3dc): HullHit? {
            val a = Vector3d(from)
            if (!clipToBox(a, Vector3d(to), lo, half)) return null
            val axis = (0..2).minByOrNull { abs(half.get(it) - abs(a.get(it))) }!!
            val positive = a.get(axis) > 0
            val block = BlockPos.containing(a.x.inside(half.x), a.y.inside(half.y), a.z.inside(half.z))
            val face = Direction.fromAxisAndDirection(
                Direction.Axis.VALUES[axis], if (positive) Direction.AxisDirection.POSITIVE else Direction.AxisDirection.NEGATIVE,
            )
            val min = Vector3d(block.x.toDouble(), block.y.toDouble(), block.z.toDouble())
            return HullHit(VinePoint(block, a, SHIP), face, min, Vector3d(min).add(1.0, 1.0, 1.0))
        }

        private fun Double.inside(h: Double) = coerceIn(-h + 0.01, h - 0.01)

        override fun isClear(from: Vector3dc, to: Vector3dc): Boolean = minOf(from.y(), to.y()) >= GROUND_Y - EPS
    }

    private val half = Vector3d(6.0, 3.0, 9.0)
    private val shipToWorld = Matrix4d()

    private fun ground(direction: Vector3dc): StrikeGround? {
        if (direction.y() >= 0) return null
        val t = GROUND_Y / direction.y()
        if (t > STRIKE_RANGE) return null
        val p = Vector3d(direction).mul(t).also { it.y = GROUND_Y }
        return StrikeGround(VinePoint(BlockPos(floor(p.x).toInt(), GROUND_Y.toInt() - 1, floor(p.z).toInt()), p, null), p)
    }

    private fun hull() = StrikeHull.of(Vector3d(), half)

    private fun plan(seed: Long = 7L) =
        StrikePlanner(hull(), BoxField(half), Random(seed), shipToWorld, Matrix4d(shipToWorld).invert()).plan(::ground)

    private fun StrikeRope.start(ropes: List<StrikeRope>): Vector3d = anchor?.let { Vector3d(it.local) } ?: run {
        val path = RopePath().also { ropes[trunk].lay(ropes[trunk].start(ropes), shipToWorld, it) }
        path.at(splitNode(split, strikeLinks(path.length, ropes[trunk].spacing)).toDouble() / strikeLinks(path.length, ropes[trunk].spacing), Vector3d())
    }

    @Test
    fun `the same recipe draws the same shape after a trip over the network`() {
        val sent = StrikeRecipe(5L, SHIP, hull(), plan())
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeStrike(sent)
        val got = buf.readStrike()
        buf.readableBytes() shouldBe 0
        got.id shouldBe sent.id
        got.shipId shouldBe sent.shipId
        got.ropes.map { it.vineId } shouldBe sent.ropes.map { it.vineId }
        for ((i, rope) in sent.ropes.withIndex()) {
            val from = rope.start(sent.ropes)
            val a = StrikeShape(rope, sent.hull)
            val b = StrikeShape(got.ropes[i], got.hull)
            for (share in listOf(0.2, 0.55, 0.8, 1.0, 1.3)) {
                val t = rope.start + rope.flight * share
                a.fill(t, from, shipToWorld); b.fill(t, from, shipToWorld)
                b.count shouldBe a.count
                for (k in 0 until a.count * 3) b.nodes[k] shouldBe (a.nodes[k] plusOrMinus 1e-3)
            }
        }
    }

    @Test
    fun `the tick budget caps chains and nodes, but one large tree still goes first`() {
        val budget = VineBuildBudget(STRIKE_NODES_PER_TICK, STRIKE_CHAINS_PER_TICK)
        budget.take(100, 4) shouldBe true
        budget.take(100, 4) shouldBe true
        budget.take(1, 1) shouldBe false
        budget.reset()
        budget.take(STRIKE_NODES_PER_TICK * 3, 4) shouldBe true
        budget.take(10, 1) shouldBe false
    }

    private companion object {
        const val SHIP = 42L
        const val GROUND_Y = -14.0
        const val EPS = 1e-6
    }
}
