package org.shipwrights.enderkinesis.util

import io.kotest.matchers.shouldBe
import net.minecraft.core.BlockPos
import org.joml.Vector3d
import org.junit.jupiter.api.Test

class ShipyardShiftsTest {

    // Two ships in neighbour claims, far out as real shipyards are.
    private val low = ShipBlockMove.shift(1L, -64) { x, _, _ -> x in X until X + CLAIM }
    private val high = ShipBlockMove.shift(2L, 32) { x, _, _ -> x in X + CLAIM until X + 2 * CLAIM }
    private val shifts = ShipyardShifts(listOf(low, high))

    @Test
    fun eachPositionTakesTheShiftOfItsOwnShip() {
        shifts.mapBlock(BlockPos(X + 5, 128, -7)) shouldBe BlockPos(X + 5, 64, -7)
        shifts.mapBlock(BlockPos(X + CLAIM + 5, -10, 7)) shouldBe BlockPos(X + CLAIM + 5, 22, 7)
    }

    @Test
    fun aPositionOffTheShiftedShipsStays() {
        val pos = BlockPos(12, 70, 12)
        shifts.mapBlock(pos) shouldBe pos
        shifts.mapPoint(3L, Vector3d(1.0, 2.0, 3.0)) shouldBe Vector3d(1.0, 2.0, 3.0)
        shifts.mapPoint(null, Vector3d(1.0, 2.0, 3.0)) shouldBe Vector3d(1.0, 2.0, 3.0)
    }

    @Test
    fun aShiftKeepsTheShipAndAnUntouchedPoint() {
        low.isShift shouldBe true
        val point = Vector3d(X + 1.0, 80.0, 0.0)
        low.followPoint(2L, point) shouldBe false
        point.y shouldBe 80.0
        low.followPoint(1L, point) shouldBe true
        point shouldBe Vector3d(X + 1.0, 16.0, 0.0)
    }

    private companion object {
        const val X = -28_672_000
        const val CLAIM = 4096
    }
}
