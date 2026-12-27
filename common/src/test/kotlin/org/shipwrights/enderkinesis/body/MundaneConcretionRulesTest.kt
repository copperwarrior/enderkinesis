package org.shipwrights.enderkinesis.body

import org.joml.Matrix3d
import org.joml.Matrix3dc
import org.joml.Quaterniond
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.random.Random

class MundaneConcretionRulesTest {

    private val unturned: Matrix3dc = Matrix3d()

    @Test
    fun `a lump never visits more than sixty-four cells`() {
        val rng = Random(7)
        val turn = Matrix3d()
        repeat(500) {
            var visited = 0
            turn.set(uniformRotation(rng.nextDouble(), rng.nextDouble(), rng.nextDouble(), Quaterniond()))
            countTouchingHosts(rng.nextDouble(-4.0, 4.0), rng.nextDouble(-4.0, 4.0), rng.nextDouble(-4.0, 4.0), turn) { _, _, _ ->
                visited++
                false
            }
            assertTrue(visited <= 64, "visited $visited cells")
        }
    }

    @Test
    fun `the last host cell holds the lump, and its removal frees it`() {
        val hosts = mutableSetOf(Triple(0, 0, 0), Triple(1, 0, 0))
        val probe = CellProbe { x, y, z -> Triple(x, y, z) in hosts }
        assertEquals(2, countTouchingHosts(0.98, 0.5, 0.5, unturned, probe))
        hosts.remove(Triple(0, 0, 0))
        assertEquals(1, countTouchingHosts(0.98, 0.5, 0.5, unturned, probe))
        hosts.remove(Triple(1, 0, 0))
        assertEquals(0, countTouchingHosts(0.98, 0.5, 0.5, unturned, probe))
    }

    @Test
    fun `the lump follows the side that holds more of it`() {
        assertTrue(followsMovedHost(movedTouching = 3, stayingHosts = 2))
        assertTrue(followsMovedHost(movedTouching = 2, stayingHosts = 2))
        assertFalse(followsMovedHost(movedTouching = 1, stayingHosts = 4))
        assertFalse(followsMovedHost(movedTouching = 0, stayingHosts = 0))
    }

    private companion object {
        const val OLD_ORE_CHANCE = 2
    }

    @Test
    fun aWeldedLumpGoesWithItsHost() {
        assertEquals(ConcretionJumpFate.CARRIED, concretionJumpFate(bodyGoes = true, hosted = true, hostGoes = true))
    }

    @Test
    fun aJumpingLumpWithNoHostShipIsCarried() {
        assertEquals(ConcretionJumpFate.CARRIED, concretionJumpFate(bodyGoes = true, hosted = false, hostGoes = false))
    }

    @Test
    fun aLumpThatGoesWithoutItsHostIsCarriedFree() {
        assertEquals(ConcretionJumpFate.CARRIED_FREE, concretionJumpFate(bodyGoes = true, hosted = true, hostGoes = false))
    }

    @Test
    fun aLumpWhoseHostGoesWithoutItIsLeftBehind() {
        assertEquals(ConcretionJumpFate.LEFT_BEHIND, concretionJumpFate(bodyGoes = false, hosted = true, hostGoes = true))
    }

    @Test
    fun anUntouchedLumpStays() {
        assertEquals(ConcretionJumpFate.STAYS, concretionJumpFate(bodyGoes = false, hosted = true, hostGoes = false))
        assertEquals(ConcretionJumpFate.STAYS, concretionJumpFate(bodyGoes = false, hosted = false, hostGoes = false))
    }
}
