package org.shipwrights.enderkinesis.construction

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import net.minecraft.SharedConstants
import net.minecraft.core.Direction
import net.minecraft.server.Bootstrap
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.BedBlock
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.CropBlock
import net.minecraft.world.level.block.DoorBlock
import net.minecraft.world.level.block.LecternBlock
import net.minecraft.world.level.block.state.properties.BedPart
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class PaidStateTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private val lectern = Blocks.LECTERN.defaultBlockState()
    private val lecternWithBook = lectern.setValue(LecternBlock.HAS_BOOK, true)

    @Test
    fun `a lectern costs one lectern and goes in without a book`() {
        lectern.planCost() shouldBe PlanCost.Items(Items.LECTERN, 1)
        lecternWithBook.planCost() shouldBe PlanCost.Items(Items.LECTERN, 1)
        lecternWithBook.paidState() shouldBe lectern
        lectern.paidState() shouldBe lectern
    }

    @Test
    fun `a chiseled bookshelf and a jukebox go in empty`() {
        val shelf = Blocks.CHISELED_BOOKSHELF.defaultBlockState()
        shelf.setValue(BlockStateProperties.CHISELED_BOOKSHELF_SLOT_0_OCCUPIED, true)
            .setValue(BlockStateProperties.CHISELED_BOOKSHELF_SLOT_5_OCCUPIED, true).paidState() shouldBe shelf
        val jukebox = Blocks.JUKEBOX.defaultBlockState()
        jukebox.setValue(BlockStateProperties.HAS_RECORD, true).paidState() shouldBe jukebox
    }

    @Test
    fun `charges, fill levels and frame eyes go in empty`() {
        Blocks.RESPAWN_ANCHOR.defaultBlockState().setValue(BlockStateProperties.RESPAWN_ANCHOR_CHARGES, 4).paidState() shouldBe
            Blocks.RESPAWN_ANCHOR.defaultBlockState()
        Blocks.COMPOSTER.defaultBlockState().setValue(BlockStateProperties.LEVEL_COMPOSTER, 8).paidState() shouldBe
            Blocks.COMPOSTER.defaultBlockState()
        Blocks.BEEHIVE.defaultBlockState().setValue(BlockStateProperties.LEVEL_HONEY, 5).paidState() shouldBe
            Blocks.BEEHIVE.defaultBlockState()
        Blocks.END_PORTAL_FRAME.defaultBlockState().setValue(BlockStateProperties.EYE, true).paidState() shouldBe
            Blocks.END_PORTAL_FRAME.defaultBlockState()
    }

    @Test
    fun `a door and a bed cost one item for both halves`() {
        Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.LOWER).planCost() shouldBe PlanCost.Items(Items.OAK_DOOR, 1)
        Blocks.OAK_DOOR.defaultBlockState().setValue(DoorBlock.HALF, DoubleBlockHalf.UPPER).planCost() shouldBe PlanCost.Free
        Blocks.RED_BED.defaultBlockState().setValue(BedBlock.PART, BedPart.FOOT).planCost() shouldBe PlanCost.Items(Items.RED_BED, 1)
        Blocks.RED_BED.defaultBlockState().setValue(BedBlock.PART, BedPart.HEAD).planCost() shouldBe PlanCost.Free
    }

    @Test
    fun `a chest costs one chest and its contents never reach the plan state`() {
        val chest = Blocks.CHEST.defaultBlockState()
        chest.planCost() shouldBe PlanCost.Items(Items.CHEST, 1)
        chest.paidState() shouldBe chest
    }

    @Test
    fun `spawners are refused`() {
        Blocks.SPAWNER.defaultBlockState().planCost() shouldBe PlanCost.Refused
    }

    @Test
    fun `contents that a player adds later still match the plan`() {
        planMatches(lecternWithBook, lectern) shouldBe true
        planMatches(lectern, lecternWithBook) shouldBe true
        planMatches(Blocks.WHEAT.defaultBlockState(), Blocks.WHEAT.defaultBlockState().setValue(CropBlock.AGE, 5)) shouldBe true
        planMatches(Blocks.CAULDRON.defaultBlockState(), Blocks.WATER_CAULDRON.defaultBlockState()) shouldBe true
    }

    @Test
    fun `a free fix keeps the world's contents`() {
        val plan = lectern.setValue(LecternBlock.FACING, Direction.NORTH)
        val world = lecternWithBook.setValue(LecternBlock.FACING, Direction.EAST)
        fixableInPlace(plan, world) shouldBe true
        fixedState(plan, world) shouldBe plan.setValue(LecternBlock.HAS_BOOK, true)
        val bare = lectern.setValue(LecternBlock.FACING, Direction.EAST)
        fixedState(lecternWithBook.setValue(LecternBlock.FACING, Direction.NORTH), bare) shouldBe plan
    }

    @Test
    fun `an unpaid state or a wrong price never reaches setBlock`() {
        shouldThrow<IllegalStateException> { checkPaid(lecternWithBook, PlanCost.Items(Items.LECTERN, 1)) }
        shouldThrow<IllegalStateException> { checkPaid(lectern, PlanCost.Items(Items.LECTERN, 2)) }
        checkPaid(lectern, PlanCost.Items(Items.LECTERN, 1))
        val potted = Blocks.POTTED_POPPY.defaultBlockState()
        shouldThrow<IllegalStateException> { checkPaid(potted, PlanCost.Items(Items.FLOWER_POT, 1)) }
        shouldThrow<IllegalStateException> { checkPaid(potted, PlanCost.Items(Items.FLOWER_POT, 1, Items.DANDELION, 1)) }
        checkPaid(potted, PlanCost.Items(Items.FLOWER_POT, 1, Items.POPPY, 1))
    }
}
