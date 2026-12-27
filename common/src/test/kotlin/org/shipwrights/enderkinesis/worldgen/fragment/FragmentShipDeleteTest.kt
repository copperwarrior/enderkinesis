package org.shipwrights.enderkinesis.worldgen.fragment

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.shipwrights.enderkinesis.body.NO_SHIP

class FragmentShipDeleteTest {

    private val village = VillageRecord(1L, emptyList()).apply {
        ships.put(10L, 100L)
        ships.put(11L, 101L)
        anchors.put(100L, ArrayList())
        anchors.put(101L, ArrayList())
    }
    private val data = YgannFragmentData().apply {
        unitShips.put(100L, "unit")
        unitShips.put(101L, "unit")
        villages.put(1L, village)
    }

    @Test
    fun `a deleted ship leaves its unit and its village`() {
        data.forgetShip(100L)
        assertFalse(data.unitShips.containsKey(100L))
        assertEquals(NO_SHIP, village.ships.get(10L))
        assertFalse(village.anchors.containsKey(100L))
        assertTrue(data.isDirty)
    }

    @Test
    fun `the other ships stay`() {
        data.forgetShip(100L)
        assertEquals("unit", data.unitShips.get(101L))
        assertEquals(101L, village.ships.get(11L))
        assertTrue(village.anchors.containsKey(101L))
    }

    @Test
    fun `an unknown ship changes nothing`() {
        data.forgetShip(5L)
        assertEquals(2, data.unitShips.size)
        assertFalse(data.isDirty)
    }
}
