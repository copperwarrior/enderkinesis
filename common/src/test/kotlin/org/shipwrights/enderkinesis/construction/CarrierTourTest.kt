package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.shouldBe
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.server.Bootstrap
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CarrierTourTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    /** Spots at gem x positions on the line y 0, z 0; [ranks] defaults to all 0. */
    private fun spotsAt(xs: DoubleArray, ranks: IntArray = IntArray(xs.size)): TourSpots {
        val out = TourSpots(xs.size)
        for (i in xs.indices) {
            out.spots[i] = BlockPos.asLong(xs[i].toInt(), 0, 0)
            out.faces[i] = FLOOR_FACE.toByte()
            out.ranks[i] = ranks[i]
            out.gems[i * 3] = xs[i]
        }
        return out
    }

    /** A source that offers the same spots round every point. */
    private fun source(from: TourSpots) = TourSpotSource { _, _, _, out ->
        for (i in 0 until from.capacity) {
            out.spots[i] = from.spots[i]
            out.faces[i] = from.faces[i]
            out.ranks[i] = from.ranks[i]
            out.gems[i * 3] = from.gems[i * 3]
            out.gems[i * 3 + 1] = from.gems[i * 3 + 1]
            out.gems[i * 3 + 2] = from.gems[i * 3 + 2]
        }
        from.capacity
    }

    private fun tourOf(vararg cells: Pair<Double, Int>): CarrierTour {
        val tour = CarrierTour()
        for ((i, c) in cells.withIndex()) tour.addCell(c.first, 0.0, 0.0, c.second, i.toLong(), i.toLong())
        return tour
    }

    private fun plan(tour: CarrierTour, spots: TourSpots, startX: Double) {
        tour.begin(startX, 0.0, 0.0, CLAWHOD_REACH, WORK_SPOT_MARGIN)
        val scratch = TourSpots(spots.capacity)
        val src = source(spots)
        var steps = 0
        while (!tour.step(src, scratch)) check(++steps < 100) { "the plan did not end" }
    }

    @Test
    fun `solids get their stops before attached cells, even when those are nearer`() {
        val tour = tourOf(10.0 to CellKind.ATTACHED.toInt(), 30.0 to CellKind.SOLID.toInt())
        plan(tour, spotsAt(doubleArrayOf(10.0, 30.0)), startX = 0.0)
        tour.stopCount shouldBe 2
        tour.stopKeys[0] shouldBe CellKind.SOLID.toInt()
        tour.stopGems[0] shouldBe 30.0
    }

    @Test
    fun `a cell no spot reaches is dropped and the plan still ends`() {
        val tour = tourOf(100.0 to 1, 200.0 to 1, 10.0 to 1)
        plan(tour, spotsAt(doubleArrayOf(10.0)), startX = 0.0)
        tour.stopCount shouldBe 1
        tour.dropped shouldBe 2
        tour.coverBy[0] shouldBe TOUR_DROPPED
    }

    @Test
    fun `the walk order is short inside a phase and keeps the phases in turn`() {
        // Stops on a line at 3, 1, 4, 2 (phase 1) and 0.5 (phase 3), from 0.
        val gems = doubleArrayOf(3.0, 0.0, 0.0, 1.0, 0.0, 0.0, 4.0, 0.0, 0.0, 2.0, 0.0, 0.0, 0.5, 0.0, 0.0)
        val keys = intArrayOf(1, 1, 1, 1, 3)
        val order = IntArray(5)
        orderTour(gems, keys, 5, 0.0, 0.0, 0.0, order)
        order.toList() shouldBe listOf(1, 3, 0, 2, 4)
    }
}
