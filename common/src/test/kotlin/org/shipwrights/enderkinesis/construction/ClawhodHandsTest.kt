package org.shipwrights.enderkinesis.construction

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Blocks
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClawhodHandsTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private fun hand(vararg stacks: ItemStack): MutableList<ItemStack> =
        MutableList(HAND_SLOTS) { stacks.getOrElse(it) { ItemStack.EMPTY } }

    @Test
    fun `an empty hand takes two stacks of one block`() {
        handRoom(hand(), Blocks.STONE) shouldBe 128
        handBlock(hand()) shouldBe null
    }

    @Test
    fun `take removes from both slots and counts what it took`() {
        val h = hand(ItemStack(Items.STONE, 64), ItemStack(Items.STONE, 10))
        handCount(h, Blocks.STONE) shouldBe 74
        handTake(h, Blocks.STONE, 20) shouldBe 20
        handCount(h, Blocks.STONE) shouldBe 54
        h[1].isEmpty shouldBe true
        handTake(h, Blocks.STONE, 100) shouldBe 54
        handHasItems(h) shouldBe false
    }

    @Test
    fun `a kit hand counts and takes each item apart`() {
        val h = hand(ItemStack(Items.FLOWER_POT, 1), ItemStack(Items.POPPY, 1))
        handCount(h, Items.FLOWER_POT) shouldBe 1
        handCount(h, Items.POPPY) shouldBe 1
        handTake(h, Items.POPPY, 1) shouldBe 1
        handCount(h, Items.FLOWER_POT) shouldBe 1
        h[1].isEmpty shouldBe true
    }

    @Test
    fun `a quarter stack or less is a remnant, none and more are not`() {
        isRemnant(0, 64) shouldBe false
        isRemnant(1, 64) shouldBe true
        isRemnant(16, 64) shouldBe true
        isRemnant(17, 64) shouldBe false
        isRemnant(1, 1) shouldBe true
        isRemnant(4, 16) shouldBe true
        isRemnant(5, 16) shouldBe false
    }

    @Test
    fun `blocks fetched since the last carrier move are no remnant to put back`() {
        putsRemnantBack(held = 3, stack = 64, fetchMove = 7, movesSent = 7) shouldBe false
        putsRemnantBack(held = 3, stack = 64, fetchMove = 6, movesSent = 7) shouldBe true
        putsRemnantBack(held = 3, stack = 64, fetchMove = -1, movesSent = 0) shouldBe true
        putsRemnantBack(held = 40, stack = 64, fetchMove = 6, movesSent = 7) shouldBe false
    }

    @Test
    fun `a remnant check refuses bad input`() {
        shouldThrow<IllegalArgumentException> { isRemnant(-1, 64) }
        shouldThrow<IllegalArgumentException> { isRemnant(1, 0) }
    }

    @Test
    fun `a top-up stays within the room and the free stock`() {
        topUpCount(held = 10, room = 20, stack = 64, free = 500) shouldBe 20
        topUpCount(held = 10, room = 118, stack = 64, free = 7) shouldBe 7
        topUpCount(held = 10, room = 118, stack = 64, free = -4) shouldBe 0
        shouldThrow<IllegalArgumentException> { topUpCount(held = -1, room = 0, stack = 64, free = 0) }
    }

    @Test
    fun `stock put back before a move is unused only for the stocked block`() {
        val far = BlockPos(31, -49, 39).asLong()
        stockPutBackUnused(far, 5, 5, Items.PURPUR_STAIRS, Items.PURPUR_STAIRS) shouldBe true
        stockPutBackUnused(far, 5, 5, Items.PURPUR_STAIRS, Items.PURPUR_BLOCK) shouldBe false
        stockPutBackUnused(far, 5, 6, Items.PURPUR_STAIRS, Items.PURPUR_STAIRS) shouldBe false
        stockPutBackUnused(NO_POS, 5, 5, Items.PURPUR_STAIRS, Items.PURPUR_STAIRS) shouldBe false
        stockPutBackUnused(far, 5, 5, null, null) shouldBe false
    }
}
