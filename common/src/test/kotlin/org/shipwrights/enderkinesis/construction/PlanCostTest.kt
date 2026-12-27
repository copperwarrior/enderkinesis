package org.shipwrights.enderkinesis.construction

import io.kotest.matchers.shouldBe
import net.minecraft.SharedConstants
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.BedBlock
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.DoorBlock
import net.minecraft.world.level.block.StairBlock
import net.minecraft.world.level.block.SlabBlock
import net.minecraft.world.level.block.state.properties.BedPart
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf
import net.minecraft.world.level.block.state.properties.SlabType
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PlanCostTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    @Test
    fun `a double slab costs two slabs`() {
        val state = Blocks.OAK_SLAB.defaultBlockState().setValue(SlabBlock.TYPE, SlabType.DOUBLE)
        state.planCost() shouldBe PlanCost.Items(Items.OAK_SLAB, 2)
    }

    @Test
    fun `the second half of a two-block part is free`() {
        Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER).planCost() shouldBe PlanCost.Free
        Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER).planCost() shouldBe
            PlanCost.Items(Items.OAK_DOOR, 1)
        Blocks.RED_BED.defaultBlockState().setValue(BedBlock.PART, BedPart.HEAD).planCost() shouldBe PlanCost.Free
        Blocks.TALL_GRASS.defaultBlockState().setValue(net.minecraft.world.level.block.DoublePlantBlock.HALF, DoubleBlockHalf.UPPER)
            .planCost() shouldBe PlanCost.Free
    }

    @Test
    fun `fire, portals, fluids and game-master blocks are refused`() {
        Blocks.FIRE.defaultBlockState().planCost() shouldBe PlanCost.Refused
        Blocks.NETHER_PORTAL.defaultBlockState().planCost() shouldBe PlanCost.Refused
        Blocks.END_PORTAL.defaultBlockState().planCost() shouldBe PlanCost.Refused
        Blocks.WATER.defaultBlockState().planCost() shouldBe PlanCost.Refused
        Blocks.COMMAND_BLOCK.defaultBlockState().planCost() shouldBe PlanCost.Refused
    }

    @Test
    fun `a waterlogged plan block goes in dry`() {
        val wet = Blocks.OAK_STAIRS.defaultBlockState().setValue(StairBlock.WATERLOGGED, true)
        wet.withoutWater() shouldBe Blocks.OAK_STAIRS.defaultBlockState()
        Blocks.STONE.defaultBlockState().withoutWater() shouldBe Blocks.STONE.defaultBlockState()
    }
}
