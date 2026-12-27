package org.shipwrights.enderkinesis.body

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class GreatChainSignalLineTest {

    @Test
    fun `a change queues behind a front in transit`() {
        val line = GreatChainSignalLine(3)
        line.shift(5, 0)
        line.shift(11, 0)
        line.shift(0, 0)
        assertEquals(5, line.arrivingAtB)
        line.shift(0, 0)
        assertEquals(11, line.arrivingAtB)
        line.shift(0, 0)
        assertEquals(0, line.arrivingAtB)
    }

    @Test
    fun `two anchors that reflect into each other do not latch`() {
        // Each anchor sits by dust: the dust gives back its output less 2 (the dust hop and the read hop).
        val line = GreatChainSignalLine(3)
        var outA = 0
        var outB = 0
        for (step in 0 until 40) {
            val source = if (step < 4) 15 else 0
            val inA = GreatChainSignalLine.externalInput(maxOf(source, (outA - 2).coerceAtLeast(0)), outA)
            val inB = GreatChainSignalLine.externalInput((outB - 2).coerceAtLeast(0), outB)
            line.shift(inA, inB)
            outA = line.arrivingAtA
            outB = line.arrivingAtB
        }
        assertEquals(0, outA)
        assertEquals(0, outB)
        assertTrue(line.isDark())
    }
}
