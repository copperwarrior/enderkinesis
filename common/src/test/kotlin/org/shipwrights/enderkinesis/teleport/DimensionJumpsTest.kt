package org.shipwrights.enderkinesis.teleport

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.joml.Quaterniond
import org.joml.Vector3d
import org.junit.jupiter.api.Test

class DimensionJumpsTest {

    private val eps = 1.0e-9

    @Test
    fun relativePoseIsKept() {
        val old = Quaterniond().rotateY(0.4)
        val new = Quaterniond().rotateY(1.9)
        val move = JumpMove(Vector3d(0.0, 70.0, 0.0), old, Vector3d(100.0, 40.0, 100.0), new, 1.0)
        val a = Vector3d(3.0, 71.0, -2.0)
        val b = Vector3d(-4.0, 65.0, 5.0)
        val before = a.distance(b)
        move.apply(a).distance(move.apply(b)) shouldBe (before plusOrMinus eps)
    }

    @Test
    fun rotationFollowsTheShipTurn() {
        // A quarter turn about +Y takes the ship's +X offset to -Z (JOML is CCW about +Y).
        val move = JumpMove(Vector3d(), Quaterniond(), Vector3d(), Quaterniond().rotateY(Math.PI / 2), 1.0)
        val p = move.apply(Vector3d(1.0, 0.0, 0.0))
        p.x shouldBe (0.0 plusOrMinus eps)
        p.z shouldBe (-1.0 plusOrMinus eps)
    }

    @Test
    fun nodeArrayMatchesOnePointMoves() {
        val move = JumpMove(Vector3d(5.0, 5.0, 5.0), Quaterniond().rotateZ(0.2), Vector3d(1.0, 1.0, 1.0), Quaterniond().rotateX(0.5), 1.0)
        val nodes = doubleArrayOf(1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 9.0, 9.0, 9.0)
        val out = move.applyNodes(nodes, 2)
        out.size shouldBe 6
        val second = move.apply(Vector3d(4.0, 5.0, 6.0))
        out[3] shouldBe (second.x plusOrMinus eps)
        out[4] shouldBe (second.y plusOrMinus eps)
        out[5] shouldBe (second.z plusOrMinus eps)
    }

    @Test
    fun splitHalvesDifferByAtMostOneLink() {
        for (nodes in 2..200) {
            val link = jumpSplitLink(nodes)
            val firstLinks = link
            val secondLinks = nodes - 2 - link
            (firstLinks >= 0 && secondLinks >= 0) shouldBe true
            (Math.abs(firstLinks - secondLinks) <= 1) shouldBe true
        }
    }

    @Test
    fun keptIdsDropsTheRefusedIds() {
        keptIds(longArrayOf(3L, 7L, 9L)) { it != 7L }.toList() shouldBe listOf(3L, 9L)
    }
}
