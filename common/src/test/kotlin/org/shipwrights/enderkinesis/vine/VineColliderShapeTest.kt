package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.shapes.VoxelShape
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.valkyrienskies.core.api.chains.Chain
import org.valkyrienskies.core.api.chains.ChainId
import org.valkyrienskies.core.api.chains.ChainLifecycle
import org.valkyrienskies.core.api.chains.ChainStatus
import org.valkyrienskies.core.api.particles.ParticleId
import kotlin.math.sqrt

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VineColliderShapeTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private class FakeChain(private val positions: DoubleArray) : Chain {
        override val id = ChainId(1)
        override val dimension = "minecraft:overworld"
        override val status = ChainStatus(ChainLifecycle.ACTIVE, nodeCount = positions.size / 3)
        override val nodeIds = emptyList<ParticleId>()
        override fun copyNodePositions(output: DoubleArray, offset: Int): Int {
            if (output.size - offset >= positions.size) positions.copyInto(output, offset)
            return positions.size / 3
        }
    }

    private fun collider(joinedEnds: Int, vararg nodes: Double) =
        VineCollider().apply { add(FakeChain(nodes), joinedEnds).shouldBeTrue() }

    private fun shapes(collider: VineCollider): List<AABB> =
        collider.withShapes(AABB(-100.0, -100.0, -100.0, 100.0, 100.0, 100.0), emptyList<VoxelShape>()).map { it.bounds() }

    private fun AABB.holds(x: Double, y: Double, z: Double): Boolean =
        x >= minX && x <= maxX && y >= minY && y <= maxY && z >= minZ && z <= maxZ

    @Test
    fun `a long diagonal link is solid along its whole length`() {
        for (length in doubleArrayOf(0.4, 3.0, 7.9)) {
            val u = length / sqrt(3.0)
            val boxes = shapes(collider(0, 0.0, 0.0, 0.0, u, u, u))
            for (s in 0..1000) {
                val t = u * s / 1000
                boxes.any { it.holds(t, t, t) }.shouldBeTrue()
            }
            for (i in 0 until boxes.size - 1) boxes[i].intersects(boxes[i + 1]).shouldBeTrue()
        }
    }

    @Test
    fun `a steep vine through the box does not lift it`() {
        val vine = collider(0, 1.0, -1.0, 0.0, 1.0, 3.0, 0.0)
        vine.platformMove(AABB(0.7, 0.0, -0.3, 1.3, 1.8, 0.3), standing = false).shouldBeNull()
    }
}
