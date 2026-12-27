package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.phys.AABB
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.valkyrienskies.core.api.chains.Chain
import org.valkyrienskies.core.api.chains.ChainId
import org.valkyrienskies.core.api.chains.ChainLifecycle
import org.valkyrienskies.core.api.chains.ChainStatus
import org.valkyrienskies.core.api.particles.ParticleId

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VinePassTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private class FakeChain(chain: Long, private val positions: DoubleArray) : Chain {
        override val id = ChainId(chain)
        override val dimension = "minecraft:overworld"
        override val status = ChainStatus(ChainLifecycle.ACTIVE, nodeCount = positions.size / 3)
        override val nodeIds = emptyList<ParticleId>()
        override fun copyNodePositions(output: DoubleArray, offset: Int): Int {
            if (output.size - offset >= positions.size) positions.copyInto(output, offset)
            return positions.size / 3
        }
    }

    /** Two vertical vines through the body box: chain 1 at x = 0, chain 2 at x = 0.2. */
    private val collider = VineCollider().apply {
        add(FakeChain(1, doubleArrayOf(0.0, 3.0, 0.0, 0.0, 0.0, 0.0)), 0).shouldBeTrue()
        add(FakeChain(2, doubleArrayOf(0.2, 3.0, 0.0, 0.2, 0.0, 0.0)), 0).shouldBeTrue()
    }
    private val body = AABB(-0.3, 0.5, -0.3, 0.3, 2.3, 0.3)
    private val away = AABB(10.0, 0.5, 10.0, 10.6, 2.3, 10.6)

    @Test
    fun `after the grace a vine stays passable until the body is clear of it`() {
        val hold = ClientVineHold()
        hold.startGrace(1L)
        repeat(VINE_PASS_GRACE_TICKS * 3) { hold.tickGrace(collider, body) }
        hold.passes(1L).shouldBeTrue()
        hold.tickGrace(collider, away)
        hold.passes(1L).shouldBeFalse()
    }
}
