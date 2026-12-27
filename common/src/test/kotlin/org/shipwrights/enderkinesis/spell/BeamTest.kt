package org.shipwrights.enderkinesis.spell

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import net.minecraft.world.phys.Vec3
import org.junit.jupiter.api.Test
import org.shipwrights.enderkinesis.item.BeamSegment
import org.shipwrights.enderkinesis.item.BeamTrace
import org.shipwrights.enderkinesis.item.SunderingBeamTrace

class BeamTest {

    private fun seg(from: Vec3, to: Vec3): BeamSegment {
        val d = to.subtract(from)
        return BeamSegment(from, d.normalize(), to, d.length())
    }

    @Test
    fun `a beam sent straight back loops at the reflection`() {
        val out = seg(Vec3(0.0, 0.0, 0.0), Vec3(10.0, 0.0, 0.0))
        val back = seg(Vec3(10.0, 0.0, 0.0), Vec3(0.0, 0.0, 0.0))
        val trace = SunderingBeamTrace.truncateAtLoop(BeamTrace(listOf(out, back), null), 0.5)
        trace.loopPoint.shouldNotBeNull().x shouldBe (10.0 plusOrMinus 1e-9)
        trace.segments.size shouldBe 1
    }

    @Test
    fun `a beam crossing an earlier segment loops there`() {
        val a = seg(Vec3(0.0, 0.0, 0.0), Vec3(10.0, 0.0, 0.0))
        val b = seg(Vec3(10.0, 0.0, 0.0), Vec3(10.0, 0.0, 10.0))
        val c = seg(Vec3(10.0, 0.0, 10.0), Vec3(5.0, 0.0, -5.0))
        val trace = SunderingBeamTrace.truncateAtLoop(BeamTrace(listOf(a, b, c), null), 0.5)
        // c crosses a at z = 0, two thirds of the way along.
        val loop = trace.loopPoint.shouldNotBeNull()
        loop.x shouldBe (20.0 / 3.0 plusOrMinus 1e-6)
        loop.z shouldBe (0.0 plusOrMinus 1e-6)
        trace.segments.size shouldBe 3
        trace.segments.last().length shouldBe (c.length * 2.0 / 3.0 plusOrMinus 1e-6)
    }
}
