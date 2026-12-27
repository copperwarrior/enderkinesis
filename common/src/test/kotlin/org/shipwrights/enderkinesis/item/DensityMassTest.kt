package org.shipwrights.enderkinesis.item

import io.kotest.matchers.doubles.plusOrMinus
import io.kotest.matchers.shouldBe
import org.joml.Matrix3d
import org.joml.Vector3d
import org.junit.jupiter.api.Test
import org.valkyrienskies.core.impl.game.ships.ShipInertiaDataImpl

class DensityMassTest {

    private fun emptyShip() = ShipInertiaDataImpl(Vector3d(), 0.0, Matrix3d())

    private fun row(blocks: Int, x: Int = X) = emptyShip().apply {
        for (i in 0 until blocks) onSetBlock(x + i, 64, 0, 0.0, BLOCK)
    }

    private fun ShipInertiaDataImpl.reconcile(att: DensityAttachment) {
        val change = extraMassChange(mass, att.appliedExtraMass, att.currentMultiplier) ?: return
        addMassAtCenter(change)
        att.appliedExtraMass += change
    }

    private fun attachment(multiplier: Double) = DensityAttachment().apply {
        currentMultiplier = multiplier
        appliedExtraMass = 0.0
    }

    @Test
    fun theChangeIsAppliedOnce() {
        extraMassChange(100.0, 0.0, 2.0) shouldBe 100.0
        extraMassChange(200.0, 100.0, 2.0) shouldBe 0.0
        extraMassChange(200.0, 100.0, 1.0) shouldBe -100.0
        extraMassChange(100.0, 0.0, 0.5) shouldBe -50.0
    }

    @Test
    fun bothPartsOfASplitKeepTheDensity() {
        for (multiplier in listOf(0.5, 2.0)) {
            val source = row(10)
            val sourceAtt = attachment(multiplier)
            source.reconcile(sourceAtt)

            source.addMassAtCenter(-sourceAtt.appliedExtraMass)
            sourceAtt.appliedExtraMass = 0.0
            for (i in 0 until 8) source.onSetBlock(X + i, 64, 0, BLOCK, 0.0)
            val piece = row(8, X + 4096)
            val pieceAtt = sourceAtt.forPiece()
            source.reconcile(sourceAtt)
            piece.reconcile(pieceAtt)
            piece.reconcile(pieceAtt)

            source.mass shouldBe (2 * BLOCK * multiplier plusOrMinus TOLERANCE)
            piece.mass shouldBe (8 * BLOCK * multiplier plusOrMinus TOLERANCE)
        }
    }

    private companion object {
        // Far out, as real shipyards are.
        const val X = 28_000_000
        const val BLOCK = 100.0
        const val TOLERANCE = 1.0e-6
    }
}
