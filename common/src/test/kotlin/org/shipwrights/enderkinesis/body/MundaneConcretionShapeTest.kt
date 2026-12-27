package org.shipwrights.enderkinesis.body

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class MundaneConcretionShapeTest {

    private val unitCube = ClumpCube(0f, CLUMP_ANCHOR_Y_PX, 0f, 0f, 0f, 0f, 16f, 0f, 0, 0)
    @Test
    fun `overlapping cubes count one time`() {
        val one = concretionMassProperties(listOf(unitCube), 10.0)
        val twice = concretionMassProperties(listOf(unitCube, unitCube), 10.0)
        assertEquals(one.inertia.m00(), twice.inertia.m00(), 1e-12)
        assertEquals(2, twice.boxes.size)
    }

    private companion object {
        const val HEAVY = Double.POSITIVE_INFINITY
    }
}
