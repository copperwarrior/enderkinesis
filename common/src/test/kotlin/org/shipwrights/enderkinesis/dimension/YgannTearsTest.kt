package org.shipwrights.enderkinesis.dimension

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class YgannTearsTest {

    private val abyssSeaY = ygannSeaWorldY(-64)

    /** The server builds from the event seed and the region index; the client builds from the seed it gets. */
    private fun serverPlan(seed: Long, region: Int) = TearPlan().apply {
        build(tearRegionSeed(seed, region), 1200.0, -300.0, 0.6, 0.8, abyssSeaY)
    }

    private fun clientPlan(regionSeed: Long) = TearPlan().apply { build(regionSeed, 1200.0, -300.0, 0.6, 0.8, abyssSeaY) }

    @Test
    fun `a server plan and a client plan put every tear at the same place`() {
        val seed = 0x1234_5678_9ABCL
        for (region in 0 until TEAR_REGIONS_MAX) {
            val server = serverPlan(seed, region)
            val client = clientPlan(tearRegionSeed(seed, region))
            client.count shouldBe server.count
            val a = TearState()
            val b = TearState()
            // The client samples frames in a different order than the server ticks; the plan keeps no state.
            for (step in 400 downTo 0) {
                val phase = step / 400.0
                val elapsed = phase * YgannSeaEvent.LANTERN_RISE.durationSec
                for (i in 0 until server.count) {
                    val out = server.state(i, phase, elapsed, a)
                    client.state(i, phase, elapsed, b) shouldBe out
                    if (!out) continue
                    b.x shouldBe a.x
                    b.y shouldBe a.y
                    b.z shouldBe a.z
                    b.intensity shouldBe a.intensity
                }
            }
        }
    }
}
