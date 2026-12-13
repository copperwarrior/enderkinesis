package org.shipwrights.enderkinesis.entity

import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import net.minecraft.SharedConstants
import net.minecraft.core.BlockPos
import net.minecraft.server.Bootstrap
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import org.joml.primitives.AABBi
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.shipwrights.enderkinesis.block.ConstriliarPlatformBlock
import org.shipwrights.enderkinesis.entity.ConstriliarCargo.BodyRest
import org.valkyrienskies.core.api.ships.Ship

/** The user's rule (2026-12-02): a released body keeps its cargo as a ship; only a body with nothing left is deleted. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConstriliarCargoTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private val plate = BlockPos(1, 0, 1)

    private fun plateState(): BlockState {
        val state = mockk<BlockState>()
        every { state.isAir } returns false
        every { state.block } returns mockk<ConstriliarPlatformBlock>()
        return state
    }

    /** A 3 x 3 x 3 body whose cells hold [cells]; every other cell is air. */
    private fun rest(cells: Map<BlockPos, BlockState>): BodyRest {
        val level = mockk<BlockGetter>()
        every { level.getBlockState(any()) } answers { cells[firstArg<BlockPos>().immutable()] ?: Blocks.AIR.defaultBlockState() }
        val ship = mockk<Ship>()
        // vs-core's box max is one past the last block.
        every { ship.shipAABB } returns AABBi(0, 0, 0, 3, 3, 3)
        return ConstriliarCargo.bodyRest(level, ship, plate)
    }

    @Test
    fun `a body with only its own plate is empty`() {
        rest(mapOf(plate to plateState())) shouldBe BodyRest.EMPTY
    }

    @Test
    fun `a body with blocks beside the plate keeps them as cargo`() {
        rest(mapOf(plate to plateState(), BlockPos(1, 1, 1) to Blocks.STONE.defaultBlockState())) shouldBe BodyRest.CARGO
    }

    @Test
    fun `a body with another walker's plate stays that walker's body`() {
        val cells = mapOf(plate to plateState(), BlockPos(0, 0, 0) to Blocks.STONE.defaultBlockState(), BlockPos(2, 0, 2) to plateState())
        rest(cells) shouldBe BodyRest.OTHER_WALKER
    }
}
