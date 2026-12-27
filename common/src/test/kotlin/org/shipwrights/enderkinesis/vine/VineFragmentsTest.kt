package org.shipwrights.enderkinesis.vine

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.joml.Vector3d
import org.junit.jupiter.api.Test

class VineFragmentsTest {

    private fun straight(nodes: Int, spacing: Double) = DoubleArray(nodes * 3) { i -> if (i % 3 == 0) (i / 3) * spacing else 0.0 }

    private fun length(path: List<Vector3d>): Double = path.zipWithNext { a, b -> a.distance(b) }.sum()

    @Test
    fun `each broken link splits, and no run bridges a gap`() {
        unbrokenRuns(10, setOf(2, 6)) shouldBe listOf(0..2, 3..6, 7..9)
    }

    @Test
    fun `every link broken gives no run`() {
        unbrokenRuns(4, setOf(0, 1, 2)) shouldBe emptyList()
    }

    @Test
    fun `the anchored end stays where it is`() {
        val positions = straight(6, 1.0)
        val first = restPath(positions, 0..5, 2.0, FragmentPivot.FIRST)!!
        first.first().distance(0.0, 0.0, 0.0) shouldBe (0.0 plusOrMinus 1e-12)
        val last = restPath(positions, 0..5, 2.0, FragmentPivot.LAST)!!
        last.last().distance(5.0, 0.0, 0.0) shouldBe (0.0 plusOrMinus 1e-12)
    }

    @Test
    fun `a sub-run uses only its own nodes`() {
        val path = restPath(straight(10, 1.0), 3..6, 1.2, FragmentPivot.CENTROID)!!
        path.size shouldBe 4
        length(path) shouldBe (1.2 plusOrMinus 1e-9)
    }
}
