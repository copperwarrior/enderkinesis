package org.shipwrights.enderkinesis.block

import net.minecraft.SharedConstants
import net.minecraft.core.Direction
import net.minecraft.server.Bootstrap
import net.minecraft.world.phys.shapes.VoxelShape
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.shipwrights.enderkinesis.body.VsTerrainBudget

// A shape over the VS2 limits makes the block a full cube for ship collision.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class VsShapeFitTest {

    @BeforeAll
    fun bootstrap() {
        SharedConstants.tryDetectVersion()
        Bootstrap.bootStrap()
    }

    private fun assertFits(name: String, shape: VoxelShape) =
        assertTrue(VsTerrainBudget.fits(shape)) { "$name would collide as a full cube" }

    @Test
    fun `clawhod fits in every facing`() {
        for (facing in Direction.values()) assertFits("clawhod $facing", ClawhodBlock.shapeFor(facing))
    }

    @Test
    fun `quiescent cradle fits in every facing`() {
        for (facing in Direction.Plane.HORIZONTAL) {
            assertFits("cradle $facing", QuiescentCradleBlock.shapeFacing(facing))
        }
    }

    @Test
    fun `scribes desk and drafting table fit in every facing`() {
        for (facing in Direction.Plane.HORIZONTAL) assertFits("desk $facing", ScribesDeskBlock.shapeForFacing(facing))
    }

    @Test
    fun `void hook fits in every facing`() {
        for ((facing, shape) in VoidHookBlock.SHAPES) assertFits("void hook $facing", shape)
    }

    @Test
    fun `oarscribe fits in every mount`() {
        for (up in Direction.values()) assertFits("oarscribe $up", OarscribeBlock.shapeForUp(up))
    }

    @Test
    fun `fixed shapes fit`() {
        assertFits("ender astrolabe", EnderAstrolabeBlock.SHAPE)
        assertFits("sselith lantern", SselithLanternBlock.SHAPE)
        assertFits("crystal pedestal", CrystalPedestalBlock.SHAPE)
    }
}
