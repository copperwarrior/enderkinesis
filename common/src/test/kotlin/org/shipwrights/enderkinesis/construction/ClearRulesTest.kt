package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.shouldBe
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.DoorBlock
import net.minecraft.world.level.block.Mirror
import net.minecraft.world.level.block.Rotation
import net.minecraft.world.level.block.SlabBlock
import net.minecraft.world.level.block.StairBlock
import net.minecraft.world.level.block.state.properties.SlabType
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ClearRulesTest {
    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private val stone = Blocks.STONE.defaultBlockState()
    private val stairs = Blocks.OAK_STAIRS.defaultBlockState()

    @Test
    fun `a fix that would change the item count or a two-part block is no fix`() {
        val single = Blocks.OAK_SLAB.defaultBlockState()
        val double = single.setValue(SlabBlock.TYPE, SlabType.DOUBLE)
        fixableInPlace(double, single) shouldBe false
        fixableInPlace(single.setValue(SlabBlock.TYPE, SlabType.TOP), single) shouldBe true
        val door = Blocks.OAK_DOOR.defaultBlockState()
        fixableInPlace(door, door.setValue(DoorBlock.FACING, Direction.EAST)) shouldBe false
    }

    @Test
    fun `a fix keeps the world's water`() {
        val wetTurned = stairs.setValue(StairBlock.FACING, Direction.EAST).setValue(StairBlock.WATERLOGGED, true)
        fixedState(stairs, wetTurned) shouldBe stairs.setValue(StairBlock.WATERLOGGED, true)
    }

    @Test
    fun `a plan block that is never built keeps the world block`() {
        clearKind(Blocks.WATER.defaultBlockState(), stone) shouldBe ClearKind.NONE
    }

    @Test
    fun `a world position maps back to its plan cell under every rotation and mirror`() {
        val local = BlockPos(3, 2, 5)
        for (rotation in Rotation.entries) for (mirror in Mirror.entries) {
            val anchor = PlanAnchor(Level.OVERWORLD, BlockPos(100, 64, -40), rotation, mirror)
            anchor.cellLocalPos(anchor.cellWorldPos(local)) shouldBe local
        }
    }

    @Test
    fun `a cut carries one plain block stack and drops the rest`() {
        val y = splitYield(listOf(ItemStack(Items.COBBLESTONE, 1), ItemStack(Items.FLINT, 1), ItemStack(Items.COBBLESTONE, 2)))
        y.carry.item shouldBe Items.COBBLESTONE
        y.carry.count shouldBe 3
        y.rest.map { it.item } shouldBe listOf(Items.FLINT)
    }

    @Test
    fun `a drop with data stays out of the clawhod`() {
        val named = ItemStack(Items.WHITE_BANNER).also { it.orCreateTag.putInt("Probe", 1) }
        val y = splitYield(listOf(named))
        y.carry.isEmpty shouldBe true
        y.rest.single() shouldBe named
    }

    @Test
    fun `a carry past the stack size drops the excess`() {
        val y = splitYield(listOf(ItemStack(Items.DIRT, 64), ItemStack(Items.DIRT, 10)))
        y.carry.count shouldBe 64
        y.rest.single().count shouldBe 10
    }
}
