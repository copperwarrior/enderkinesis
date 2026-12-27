package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Vector3d
import org.joml.Vector3dc
import org.junit.jupiter.api.Test

class VineRouteTest {

    private var reads = 0
    private fun solid(at: (BlockPos) -> Boolean): (BlockPos) -> VoxelShape? = { if (at(it)) Shapes.block() else null }

    private class Laid(val route: VineRoute, val blocks: VineObstacles, val span: Double) {
        fun node(i: Int) = Vector3d(route.nodes[i * 3], route.nodes[i * 3 + 1], route.nodes[i * 3 + 2])
        /** Nodes other than the ends, and those one link from them, that are in a block. */
        fun buried(): Int = (2 until route.count - 2).count { blocks.blocks(node(it), PARTICLE_RADIUS * 0.75) }
        fun lowest() = (0 until route.count).minOf { node(it).y }
        fun highest() = (0 until route.count).maxOf { node(it).y }
    }

    private fun lay(a: Vector3dc, b: Vector3dc, tests: Int = 40_000, shapeAt: (BlockPos) -> VoxelShape?): Laid {
        reads = 0
        val blocks = VineObstacles { reads++; shapeAt(it) }
        val route = VineRoute(blocks)
        val span = a.distance(b)
        route.lay(a, b, VINE_SAG, newVineLength(span), tests)
        return Laid(route, blocks, span).also { check(it, a, b) }
    }

    private fun check(laid: Laid, a: Vector3dc, b: Vector3dc) {
        val route = laid.route
        laid.node(0).distance(a) shouldBeLessThan EPS
        laid.node(route.count - 1).distance(b) shouldBeLessThan EPS
        route.length shouldBeLessThan newVineLength(laid.span) + EPS
        for (i in 1 until route.count) {
            val step = laid.node(i).distance(laid.node(i - 1))
            step shouldBeLessThan VINE_TARGET_SPACING + EPS
            step shouldBeGreaterThan 0.0
        }
    }

    private val ground = solid { it.y < 0 }

    @Test
    fun `it lies on flat ground, at short and long spans`() {
        for (span in doubleArrayOf(1.0, 2.0, 4.0, 6.3, 20.0, 64.0)) {
            val laid = lay(Vector3d(0.5, 0.0, 0.5), Vector3d(0.5 + span, 0.0, 0.5), shapeAt = ground)
            laid.buried() shouldBe 0
            laid.highest() shouldBeLessThan 0.2
        }
    }

    @Test
    fun `from low ground to the side of a one-block step, as in the report`() {
        val step = solid { it.y < 0 || (it.y == 0 && it.x >= 5) }
        val laid = lay(Vector3d(0.5, 0.0, 0.5), Vector3d(5.0, 0.5, 2.5), shapeAt = step)
        laid.buried() shouldBe 0
        laid.lowest() shouldBeGreaterThan -EPS
    }

    @Test
    fun `it goes over the edge of a step`() {
        val step = solid { it.y < 0 || (it.y == 0 && it.x >= 3) }
        val laid = lay(Vector3d(0.5, 0.0, 0.5), Vector3d(6.5, 1.0, 0.5), shapeAt = step)
        laid.buried() shouldBe 0
    }

    @Test
    fun `behind a wall that is too high it goes through, but still lies on the ground`() {
        val wall = solid { it.y < 0 || (it.y < 9 && it.x == 4) }
        val laid = lay(Vector3d(0.5, 0.0, 0.5), Vector3d(8.5, 0.0, 0.5), shapeAt = wall)
        laid.lowest() shouldBeGreaterThan -EPS
        laid.buried() shouldBeLessThan 5
    }

    @Test
    fun `the block reads have a limit`() {
        val rough = solid { it.y < 0 || (it.y == 0 && (it.x + it.z) % 3 == 0) || it.x % 11 == 0 }
        lay(Vector3d(0.5, 0.0, 0.5), Vector3d(60.5, 0.0, 20.5), 2000, rough)
        println("rough: $reads reads")
        (reads <= 2000 * 8).shouldBeTrue()
        lay(Vector3d(0.5, 0.0, 0.5), Vector3d(8.5, 0.0, 0.5), 2000, ground)
        println("flat 8: $reads reads")
        val step = solid { it.y < 0 || (it.y == 0 && it.x >= 3) }
        lay(Vector3d(0.5, 0.0, 0.5), Vector3d(6.5, 1.0, 0.5), 2000, step)
        println("step 6: $reads reads")
        lay(Vector3d(0.5, 0.0, 0.5), Vector3d(60.5, 0.0, 20.5), shapeAt = rough)
        println("rough, server: $reads reads")
    }

    private companion object {
        const val EPS = 1e-6
    }
}
