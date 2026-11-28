package org.shipwrights.enderkinesis.spell

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class GasFreeTest {

    private fun pool(): FreeParcels = FreeParcels(GasJetParcels(GasFree.CAP))

    @Test
    fun `light gas drifts up to its terminal speed and heavy gas sinks`() {
        val drake = pool()
        val i = drake.add(1, 0.0, 400.0, 0.0, 0.0, 0.0, 0.0, 1.0, 2f)
        repeat(200) { GasFree.drift(GasKind.DRAKE_BREATH, drake.p, i) }
        val drakeA = GasJetTuning.BUOYANCY_G * (1.0 - GasKind.DRAKE_BREATH.airDensityRatio)
        drake.p.vy[i] shouldBe (drakeA / (1.0 - GasKind.DRAKE_BREATH.flowDrag)).plusOrMinus(1.0e-3)

        val miasma = pool()
        val j = miasma.add(1, 0.0, 400.0, 0.0, 0.0, 0.0, 0.0, 1.0, 2f)
        GasFree.drift(GasKind.MIASMA, miasma.p, j)
        (miasma.p.vy[j] < 0.0) shouldBe true
    }

    @Test
    fun `sideways speed dies out with the flow drag`() {
        val pool = pool()
        val i = pool.add(1, 0.0, 400.0, 0.0, 1.0, 0.0, 0.0, 1.0, 2f)
        GasFree.drift(GasKind.MIASMA, pool.p, i)
        pool.p.vx[i] shouldBe GasKind.MIASMA.flowDrag.toDouble().plusOrMinus(1.0e-9)
    }

    @Test
    fun `a drifting parcel grows to the radius cap and thins out within a bounded time`() {
        val pool = pool()
        val i = pool.add(1, 0.0, 400.0, 0.0, 0.0, 0.0, 0.0, GasJetTuning.R0, GasField.MAX_AMOUNT)
        var ticks = 0
        while (GasFree.drift(GasKind.DRAKE_BREATH, pool.p, i)) {
            ticks++
            check(ticks < 10_000) { "never thinned out" }
        }
        pool.p.r[i] shouldBe GasJetTuning.RADIUS_CAP
        (ticks in 100..400) shouldBe true
    }

    @Test
    fun `the wire rounds velocity and radius so both sides drift alike`() {
        val server = pool()
        val s = server.add(7, 1.0, 400.0, 2.0, 0.1, 0.2, 0.3, 0.7, 1f)
        val client = pool()
        val c = client.add(
            7, server.p.x[s], server.p.y[s], server.p.z[s],
            server.p.vx[s].toFloat().toDouble(), server.p.vy[s].toFloat().toDouble(), server.p.vz[s].toFloat().toDouble(),
            server.p.r[s].toFloat().toDouble(), server.p.held[s],
        )
        repeat(50) {
            GasFree.drift(GasKind.DRAKE_BREATH, server.p, s)
            GasFree.drift(GasKind.DRAKE_BREATH, client.p, c)
        }
        client.p.y[c] shouldBe server.p.y[s]
        client.p.held[c] shouldBe server.p.held[s]
        client.p.r[c] shouldBe server.p.r[s]
    }

    @Test
    fun `remove keeps ids with their parcels`() {
        val pool = pool()
        pool.add(10, 0.0, 400.0, 0.0, 0.0, 0.0, 0.0, 1.0, 1f)
        pool.add(11, 5.0, 400.0, 0.0, 0.0, 0.0, 0.0, 1.0, 1f)
        pool.add(12, 9.0, 400.0, 0.0, 0.0, 0.0, 0.0, 1.0, 1f)
        pool.removeAt(0)
        pool.p.n shouldBe 2
        pool.p.x[pool.indexOf(12)] shouldBe 9.0
        pool.p.x[pool.indexOf(11)] shouldBe 5.0
        pool.indexOf(10) shouldBe -1
    }

    @Test
    fun `radius keeps the volume and stays within the jet bounds`() {
        GasFree.radius(GasFree.volume(1.0)) shouldBe (1.0).plusOrMinus(1.0e-9)
        GasFree.radius(0.0) shouldBe GasJetTuning.R0
        GasFree.radius(1.0e6) shouldBe GasJetTuning.RADIUS_CAP
    }
}
