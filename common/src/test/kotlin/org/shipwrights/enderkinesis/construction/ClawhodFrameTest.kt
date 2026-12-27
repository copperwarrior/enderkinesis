package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.joml.Matrix4d
import org.joml.Vector3d
import org.joml.Vector3dc
import org.junit.jupiter.api.Test

class ClawhodFrameTest {

    /** A ship with its shipyard far out, as VS2 has it: its place, turn, scale and its own motion (per second). */
    private class Deck(turn: Double, val scale: Double, val vel: Vector3dc, val omega: Vector3dc) {
        val centre = Vector3d(120.0, 90.0, -40.0)
        val toWorld: Matrix4d = Matrix4d().translation(centre).rotateY(turn).rotateX(turn / 3).scale(scale)
            .translate(-YARD_X, -122.0, -YARD_Z)
        val toShip: Matrix4d = Matrix4d(toWorld).invert()

        fun world(x: Double, y: Double, z: Double): Vector3d =
            toWorld.transformPosition(Vector3d(YARD_X + x, 122.0 + y, YARD_Z + z))

        /** The world velocity (per tick) of a gem at world point [at] that walks at [walk] (deck axes, per tick). */
        fun gemVelocity(at: Vector3dc, walk: Vector3dc): Vector3d =
            Vector3d(omega).cross(Vector3d(at).sub(centre)).add(vel).div(20.0).add(toWorld.transformDirection(Vector3d(walk)))

        /** The ship [ticks] later, moved and turned by its own motion. */
        fun after(ticks: Int): Matrix4d {
            val t = ticks / 20.0
            val turned = Matrix4d().translation(Vector3d(centre).fma(t, vel))
            if (omega.length() > 0.0) turned.rotate(omega.length() * t, Vector3d(omega).normalize())
            return turned.translate(Vector3d(centre).negate()).mul(toWorld)
        }
    }

    private val still = Deck(0.0, 1.0, Vector3d(), Vector3d())
    private val decks = listOf(
        Deck(0.0, 1.0, Vector3d(10.0, 0.0, -4.0), Vector3d()),
        Deck(2.1, 1.0, Vector3d(), Vector3d(0.0, 0.8, 0.0)),
        Deck(-1.2, 1.0, Vector3d(-6.0, 2.0, 12.0), Vector3d(0.2, 0.5, -0.1)),
        Deck(0.7, 0.5, Vector3d(9.0, 0.0, 9.0), Vector3d(0.0, -0.6, 0.0)),
        Deck(0.7, 2.0, Vector3d(9.0, 0.0, 9.0), Vector3d(0.0, -0.6, 0.0)),
    )

    private fun Deck.gemInDeck(at: Vector3dc, walk: Vector3dc): Vector3d =
        Vector3d().setDeckVelocity(at, gemVelocity(at, walk), vel, omega, centre)

    private fun Deck.picks(cellX: Double, cellZ: Double, walk: Vector3dc): Boolean {
        val gem = world(6.0, 1.0, 9.0)
        val cell = world(6.0 + cellX, 1.0, 9.0 + cellZ)
        val v = gemInDeck(gem, walk)
        return reachesWhileMoving(
            gem.x, gem.y, gem.z, v.x, v.y, v.z, cell.x, cell.y, cell.z, arrive = 16, dwell = 14,
            reach = CLAWHOD_REACH * scale, margin = MOVING_REACH_MARGIN * scale,
        )
    }

    @Test
    fun `a carrier that stands on a moving or turning deck does not move against its plan`() {
        for (deck in decks) deck.gemInDeck(deck.world(6.0, 1.0, 9.0), Vector3d()).length() shouldBe (0.0 plusOrMinus YARD_EPS)
    }

    @Test
    fun `a carrier picks the same cells on a moving, turning or scaled ship as on a still one`() {
        for (walk in listOf(Vector3d(), Vector3d(0.1, 0.0, 0.05))) {
            for (cx in -9..9) for (cz in -9..9) {
                // Off the half block, so no cell is exactly at the reach.
                val x = cx + 0.13
                val z = cz + 0.27
                val want = still.picks(x, z, walk)
                for (deck in decks) deck.picks(x, z, walk) shouldBe want
            }
        }
    }

    private companion object {
        const val EPS = 1.0e-9
        const val YARD_EPS = 1.0e-5
        const val YARD_X = -28641281.0
        const val YARD_Z = 12290039.0
    }
}
