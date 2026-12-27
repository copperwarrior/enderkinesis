package org.shipwrights.enderkinesis.physics

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.doubles.shouldBeGreaterThanOrEqual
import io.kotest.matchers.doubles.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class FootForceSolverTest {

    private val corners = arrayOf(
        doubleArrayOf(-0.45, -0.3, 0.45), doubleArrayOf(0.45, -0.3, 0.45),
        doubleArrayOf(0.45, -0.3, -0.45), doubleArrayOf(-0.45, -0.3, -0.45),
    )

    private fun solver(vararg stance: Int): FootForceSolver {
        val s = FootForceSolver()
        for (i in 0 until FootForceSolver.FEET) {
            val c = corners[i]
            s.setFoot(i, c[0], c[1], c[2], if (i in stance) 1.0 else 0.0)
        }
        return s
    }

    @Test
    fun `four feet share the weight evenly`() {
        val s = solver(0, 1, 2, 3)
        s.solve(0.0, 4000.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, true, 1.0)
        for (i in 0 until 4) s.force[i * 3 + 1] shouldBe (1000.0 plusOrMinus 20.0)
    }

    @Test
    fun `feet never pull on flat ground`() {
        val s = solver(0, 1, 2, 3)
        s.solve(0.0, 500.0, 0.0, 3000.0, 0.0, 0.0, 0.0, 1.0, 0.0, true, 1.0)
        for (i in 0 until 4) s.force[i * 3 + 1] shouldBeGreaterThanOrEqual 0.0
    }

    @Test
    fun `sideways force stays inside the friction cone`() {
        val s = solver(0, 1, 2, 3)
        s.solve(4000.0, 2000.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, true, 0.8)
        for (i in 0 until 4) {
            val fn = s.force[i * 3 + 1]
            Math.hypot(s.force[i * 3], s.force[i * 3 + 2]) shouldBeLessThanOrEqual 0.8 * fn + 1e-6
        }
    }
}
