package org.shipwrights.enderkinesis.spell

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class GasFreeTest {

    private fun pool(): FreeParcels = FreeParcels(GasJetParcels(GasFree.CAP))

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
}
