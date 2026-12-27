package org.shipwrights.enderkinesis.entity

import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import net.minecraft.core.BlockPos
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Vector3d
import org.junit.jupiter.api.Test

class ConstriliarJamTest {

    private val up = Vector3d(0.0, 1.0, 0.0)
    private val floor = BlockPos(0, 0, 0)
    private val bottomSlab = Shapes.box(0.0, 0.0, 0.0, 1.0, 0.5, 1.0)
    private val stair = Shapes.or(bottomSlab, Shapes.box(0.0, 0.5, 0.5, 1.0, 1.0, 1.0))

    /** Name, shape, and the height the body stands on at [X], [Z]: the low half of the stair. */
    private val floors = listOf(
        Triple("full block", Shapes.block(), 1.0),
        Triple("bottom slab", bottomSlab, 0.5),
        Triple("stair", stair, 0.5),
        Triple("trapdoor", Shapes.box(0.0, 0.0, 0.0, 1.0, 0.1875, 1.0), 0.1875),
        Triple("carpet", Shapes.box(0.0, 0.0, 0.0, 1.0, 0.0625, 1.0), 0.0625),
    )

    private fun plateAt(y: Double) = Vec3(X, y, Z)

    private fun feetAt(y: Double) = Vector3d(X, y, Z)

    private fun jammedOn(shape: VoxelShape, plateY: Double): Boolean {
        val layer = plateAt(plateY + LAYER)
        return BlockPos.containing(layer) == floor && inBlockShape(shape, floor, layer)
    }

    @Test
    fun `a body pressed into its floor never goes out through it`() {
        for ((name, shape, top) in floors) {
            val plate = plateAt(top - LAYER - 0.01)
            withClue(name) {
                jammedOn(shape, plate.y) shouldBe true
                (jamExit(floor, plate, up, feetAt(top)) { true } == floor.below()) shouldBe false
                jamExit(floor, plate, up, feetAt(top)) { it == floor.below() } shouldBe null
            }
        }
    }

    @Test
    fun `a block set over a standing body lets it out below, down to its floor`() {
        val block = BlockPos(0, 1, 0)
        jamExit(block, plateAt(0.7), up, feetAt(0.0)) { true } shouldBe floor
        jamExit(block, plateAt(0.7), up, feetAt(0.0)) { it == block.east() } shouldBe block.east()
    }

    private companion object {
        /** The middle of the plate's collision layer over the plate centre. */
        const val LAYER = 0.4375
        const val X = 0.5
        const val Z = 0.4
    }
}
