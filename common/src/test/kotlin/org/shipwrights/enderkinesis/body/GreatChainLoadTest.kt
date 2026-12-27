package org.shipwrights.enderkinesis.body

import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap
import net.minecraft.core.BlockPos
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class GreatChainLoadTest {
    private val linkMass = 10.0
    private fun ship(id: Long) = GreatChainAnchorRef(id, BlockPos(0, 0, 0))
    private val world = GreatChainAnchorRef(NO_SHIP, BlockPos(5, 5, 5))

    @Test
    fun `a chain between two ships puts half on each`() {
        val load = Long2DoubleOpenHashMap()
        load.addChainShare(8, linkMass, ship(1), ship(2))
        assertEquals(40.0, load.get(1L))
        assertEquals(40.0, load.get(2L))
    }

    @Test
    fun `body and native chains on one ship add up`() {
        val load = Long2DoubleOpenHashMap()
        load.addChainShare(4, linkMass, ship(1), ship(2))
        load.addChainShare(6, linkMass, ship(1), world)
        assertEquals(50.0, load.get(1L))
        assertEquals(20.0, load.get(2L))
    }
}
