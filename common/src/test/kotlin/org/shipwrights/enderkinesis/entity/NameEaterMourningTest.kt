package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.shouldBe
import net.minecraft.core.BlockPos
import org.junit.jupiter.api.Test

class NameEaterMourningTest {

    @Test
    fun `a mourning survives a save`() {
        val m = NameEaterMourning(42L, BlockPos(10, 64, -3), 2, 5, 1000L, 2200L).apply { arrived = true }
        val copy = NameEaterMourning.load(m.save())
        copy.shipId shouldBe 42L
        copy.centre shouldBe BlockPos(10, 64, -3)
        copy.slot shouldBe 2
        copy.count shouldBe 5
        copy.reachBy shouldBe 1000L
        copy.endAt shouldBe 2200L
        copy.arrived shouldBe true
    }
}
