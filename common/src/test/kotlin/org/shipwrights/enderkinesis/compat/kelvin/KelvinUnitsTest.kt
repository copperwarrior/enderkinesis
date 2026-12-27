package org.shipwrights.enderkinesis.compat.kelvin

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.shipwrights.enderkinesis.spell.GasKind

class KelvinUnitsTest {

    @Test
    fun `amount to kg and back is exact for each kind and scale`() {
        for (kind in GasKind.entries) for (scale in listOf(1.0, 0.5, 2.0, 0.125, 3.7)) for (amount in listOf(0.0, 1e-6, 0.37, 1.0, 2.0)) {
            kind.kgToAmount(kind.amountToKg(amount, scale), scale) shouldBe (amount plusOrMinus 1e-12)
        }
    }

    @Test
    fun `a ship cell holds the cube of the ship scale in world mass`() {
        for (kind in GasKind.entries) {
            kind.amountToKg(1.0, 0.5) shouldBe (kind.kelvinDensity() / 8.0 plusOrMinus 1e-12)
            kind.amountToKg(1.0, 2.0) shouldBe (kind.kelvinDensity() * 8.0 plusOrMinus 1e-12)
        }
    }

    @Test
    fun `gas moved from a scaled ship into a node keeps its world mass`() {
        // 2 cell units on a half-scale ship are 0.25 m³; the same kg read back at scale 1 is 0.25 world cells.
        for (kind in GasKind.entries) {
            val kg = kind.amountToKg(2.0, 0.5)
            kind.kgToAmount(kg, 1.0) shouldBe (0.25 plusOrMinus 1e-12)
            kind.kgToAmount(kg, 2.0) shouldBe (0.25 / 8.0 plusOrMinus 1e-12)
        }
    }
}
