package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.shouldBe
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.SimpleContainer
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClawhodToolsTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    @Test
    fun `chain links count, take and make room by item`() {
        val hand = mutableListOf(ItemStack(Items.COAL, 10), ItemStack(Items.COAL, 5))
        slotCount(hand, Items.COAL) shouldBe 15
        slotTake(hand, Items.COAL, 7) shouldBe 7
        slotCount(hand, Items.COAL) shouldBe 8
        relayRoom(hand, Items.COAL) shouldBe 120
        relayRoom(mutableListOf(ItemStack(Items.STONE, 1), ItemStack.EMPTY), Items.COBBLESTONE) shouldBe 0
    }

    @Test
    fun `a container that holds the item is known for like with like`() {
        val chest = SimpleContainer(3)
        chest.setItem(1, ItemStack(Items.COBBLESTONE, 3))
        chest.holdsSame(ItemStack(Items.COBBLESTONE)) shouldBe true
        chest.holdsSame(ItemStack(Items.DIRT)) shouldBe false
    }
}
