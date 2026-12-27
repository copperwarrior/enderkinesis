package org.shipwrights.enderkinesis.item

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test

class HornPoolTest {

    private val swift = "minecraft:speed"
    private val regen = "minecraft:regeneration"
    private val heal = "minecraft:instant_health"

    private fun filled(vararg potions: List<PoolEntry>): HornPool =
        potions.fold(HornPool()) { pool, potion -> pool.add(potion, 0x808080) }

    @Test
    fun `potion added after a drink joins the remaining pool`() {
        var pool = filled(listOf(PoolEntry(swift, 0, 900)), listOf(PoolEntry(swift, 0, 900)))
        pool = pool.drink().second
        pool.drinks shouldBe 1
        pool.entries shouldBe listOf(PoolEntry(swift, 0, 900))
        pool = pool.add(listOf(PoolEntry(swift, 0, 300)), 0x808080)
        pool.drinks shouldBe 2
        pool.perDrink() shouldBe listOf(PoolEntry(swift, 0, 600))
    }

    @Test
    fun `last drink returns the rounding remainder`() {
        var pool = filled(listOf(PoolEntry(swift, 0, 101)), listOf(PoolEntry(swift, 0, 1)), listOf(PoolEntry(swift, 0, 1)))
        var sum = 0
        repeat(3) {
            val (given, rest) = pool.drink()
            sum += given.sumOf { it.total }
            pool = rest
        }
        sum shouldBe 103
    }

    @Test
    fun `nbt round trip`() {
        val pool = filled(listOf(PoolEntry(swift, 1, 600)), listOf(PoolEntry(regen, 0, 90)))
        val tag = pool.save()
        HornPool.load(tag) shouldBe pool
    }

    @Test
    fun `company split gives the holder the remainder`() {
        val shares = HornPool.companyShares(listOf(PoolEntry(swift, 0, 1000), PoolEntry(heal, 0, 2)), 3)
        shares.ally shouldBe listOf(PoolEntry(swift, 0, 333))
        shares.holder shouldBe listOf(PoolEntry(swift, 0, 334), PoolEntry(heal, 0, 2))
    }

    @Test
    fun `nbt round trip keeps the mix of an empty horn`() {
        val empty = filled(listOf(PoolEntry(swift, 1, 600))).drink().second
        empty.isEmpty shouldBe true
        HornPool.load(empty.save()) shouldBe empty
    }
}
