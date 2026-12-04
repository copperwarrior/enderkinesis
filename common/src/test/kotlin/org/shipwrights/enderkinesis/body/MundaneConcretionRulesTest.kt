package org.shipwrights.enderkinesis.body

import com.google.gson.JsonParser
import net.minecraft.resources.ResourceLocation
import org.joml.Matrix3d
import org.joml.Matrix3dc
import org.joml.Quaterniond
import org.joml.Vector3d
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.shipwrights.enderkinesis.util.classpathBlockTag
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.random.Random

class MundaneConcretionRulesTest {

    private val everywhere = CellProbe { _, _, _ -> true }
    private val unturned: Matrix3dc = Matrix3d()

    @Test
    fun `a lump touches every cell its boxes reach`() {
        val reach = CONCRETION.boundingRadius
        val cells = countTouchingHosts(0.5, 0.5, 0.5, unturned, everywhere)
        assertTrue(cells > 1 && cells <= 64, "cells $cells")
        assertEquals(cells, countTouchingHosts(0.5 + 3.0, 0.5, 0.5, unturned, everywhere))
        assertEquals(0, countTouchingHosts(0.5 + reach + 1.0 + CONCRETION_TOUCH_MARGIN, 0.5, 0.5, unturned) { x, _, _ -> x < 0 })
    }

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
    fun `a host cell just past the touch margin does not hold the lump`() {
        val probe = CellProbe { x, _, _ -> x == 1 }
        val reachX = CONCRETION.boxes.maxOf { it.cx + abs(it.axes.m00()) * it.hx + abs(it.axes.m10()) * it.hy + abs(it.axes.m20()) * it.hz }
        val gap = reachX + CONCRETION_TOUCH_MARGIN
        assertTrue(countTouchingHosts(1.0 - gap + 1e-6, 0.5, 0.5, unturned, probe) > 0)
        assertEquals(0, countTouchingHosts(1.0 - gap - 1e-6, 0.5, 0.5, unturned, probe))
    }

    @Test
    fun `worldgen needs every overlapped cell to be host`() {
        assertTrue(isEnclosed(0.5, 0.5, 0.5, unturned, everywhere))
        assertFalse(isEnclosed(0.5, 0.5, 0.5, unturned) { x, _, _ -> x == 0 })
        assertTrue(isEnclosed(0.5, 0.5, 0.5, unturned) { x, y, z -> abs(x) <= 3 && abs(y) <= 3 && abs(z) <= 3 })
    }

    @Test
    fun `the lump follows the side that holds more of it`() {
        assertTrue(followsMovedHost(movedTouching = 3, stayingHosts = 2))
        assertTrue(followsMovedHost(movedTouching = 2, stayingHosts = 2))
        assertFalse(followsMovedHost(movedTouching = 1, stayingHosts = 4))
        assertFalse(followsMovedHost(movedTouching = 0, stayingHosts = 0))
    }

    @Test
    fun `hits give the block-break time of hardness twelve`() {
        // Diamond pickaxe at hardness 12: speed 8 / 12 / 30 per tick, 45 ticks to break.
        val perTick = 8f / 12f / 30f
        var mined = miningCredit(perTick, Long.MAX_VALUE)
        var ticks = CONCRETION_MAX_HIT_TICKS
        while (mined < 1f) {
            mined += miningCredit(perTick, 2)
            ticks += 2
        }
        assertEquals(45, ticks)
    }

    @Test
    fun `fast clicks give no more than holding`() {
        assertEquals(0.1f, miningCredit(0.1f, 0), 1e-6f)
        assertEquals(0.5f, miningCredit(0.1f, 400), 1e-6f)
    }

    @Test
    fun `random turns are unit quaternions spread over all axes`() {
        val rng = Random(3)
        val up = Vector3d()
        val mean = Vector3d()
        repeat(4000) {
            val q = uniformRotation(rng.nextDouble(), rng.nextDouble(), rng.nextDouble(), Quaterniond())
            assertEquals(1.0, q.lengthSquared(), 1e-9)
            mean.add(q.transform(up.set(0.0, 1.0, 0.0)))
        }
        assertTrue(mean.length() / 4000 < 0.05, "turned up axes lean to ${mean.div(4000.0)}")
    }

    @Test
    fun `the host tag holds the old ore's stone and deepslate`() {
        val hosts = classpathBlockTag(ResourceLocation("enderkinesis", "mundane_concretion_hosts"))
        assertTrue(ResourceLocation("minecraft", "stone") in hosts)
        assertTrue(ResourceLocation("minecraft", "deepslate") in hosts)
    }

    @Test
    fun `the concretion is massively rarer than the old ore`() {
        val stream = javaClass.classLoader.getResourceAsStream("data/enderkinesis/worldgen/placed_feature/mundane_concretion.json")
        val json = stream!!.reader().use { JsonParser.parseReader(it).asJsonObject }
        val rarity = json.getAsJsonArray("placement").map { it.asJsonObject }.single { it["type"].asString == "minecraft:rarity_filter" }
        // The old mundane_ore had chance 2 with the same other filters.
        assertTrue(rarity["chance"].asInt / OLD_ORE_CHANCE >= 50)
    }

    private companion object {
        const val OLD_ORE_CHANCE = 2
    }

    @Test
    fun `any solid block holds a fragment concretion`() {
        assertTrue(isSolidHost(isAir = false, holdsFluid = false, hasCollision = true))
        assertFalse(isSolidHost(isAir = true, holdsFluid = false, hasCollision = false))
        assertFalse(isSolidHost(isAir = false, holdsFluid = true, hasCollision = false))
        assertFalse(isSolidHost(isAir = false, holdsFluid = false, hasCollision = false))
    }

    @Test
    fun `a lump on a host face is held by the host and open to the air`() {
        val host = CellProbe { x, y, z -> x == 0 && y == 0 && z == 0 }
        val random = Random(7)
        repeat(32) {
            val turn = Matrix3d().set(uniformRotation(random.nextDouble(), random.nextDouble(), random.nextDouble(), Quaterniond()))
            assertTrue(countTouchingHosts(0.5, 0.0, 0.5, turn, host) > 0)
            assertFalse(isEnclosed(0.5, 0.0, 0.5, turn, host))
        }
    }

    @Test
    fun `the resistance takes its share of the momentum in one step against its direction`() {
        val step = 1.0 / 60.0
        val force = concretionResistance(Vector3d(200.0, 0.0, -100.0), step, 1.0e9, Vector3d())
        assertEquals(-200.0 * CONCRETION_RESIST_PER_STEP / step, force.x, 1e-9)
        assertEquals(0.0, force.y, 1e-9)
        assertEquals(100.0 * CONCRETION_RESIST_PER_STEP / step, force.z, 1e-9)
        assertEquals(0.0, concretionResistance(Vector3d(), step, 1.0e9, Vector3d()).length())
    }

    @Test
    fun `the resistance never passes its cap`() {
        val cap = 125 * 2500.0 * 9.8
        val force = concretionResistance(Vector3d(0.0, -1.0e9, 0.0), 1.0 / 60.0, cap, Vector3d())
        assertEquals(cap, force.length(), 1e-6)
        assertTrue(force.y > 0.0)
    }

    @Test
    fun `a free lump slows down and never turns back`() {
        val step = 1.0 / 60.0
        val mass = CONCRETION_MASS
        var v = 5.6
        val steps = ceil(ln(v / 1.0e-6) / -ln(1.0 - CONCRETION_RESIST_PER_STEP)).toInt() + 1
        repeat(steps) {
            val next = v + concretionResistance(Vector3d(mass * v, 0.0, 0.0), step, 1.0e9, Vector3d()).x * step / mass
            assertTrue(next in 0.0..v)
            v = next
        }
        assertTrue(v < 1.0e-6)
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
