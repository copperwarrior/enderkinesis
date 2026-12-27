package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.math.Axis
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.BlockEntityWithoutLevelRenderer
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.state.BlockState
import org.shipwrights.enderkinesis.broomstick.BroomstickItem
import java.util.IdentityHashMap
import kotlin.math.atan2

/** The Broomstick item: the picture of its ship's blocks, lying "\" with the lamp at the top left in a slot. */
object BroomstickBEWLR : BlockEntityWithoutLevelRenderer(
    Minecraft.getInstance().blockEntityRenderDispatcher,
    Minecraft.getInstance().entityModels,
) {

    private class Picture(val states: List<BlockState>, val cells: IntArray, val sizeX: Int, val sizeY: Int, val sizeZ: Int, val turn: Float)

    private const val SLOT_FIT = 1.35f
    private const val GROUND_FIT = 1.0f
    /** In the hand: the staff's length in item units, the grip as a part of it from the bottom, and the turn of +X up. */
    private const val STAFF_LENGTH = 2.0f
    private const val STAFF_GRIP = 1f / 3f
    private const val UPRIGHT_DEGREES = 90f
    private const val DIAGONAL_DEGREES = 135f
    private const val TILT_DEGREES = 30f
    private const val MAX_CACHED = 64
    private const val BYTE = 0xFF

    // Render thread only. Keyed by the picture tag object, which a stack keeps while its tag does not change.
    private val pictures = IdentityHashMap<CompoundTag, Picture>()

    override fun renderByItem(
        stack: ItemStack, displayContext: ItemDisplayContext, pose: PoseStack, buffers: MultiBufferSource, light: Int, overlay: Int,
    ) {
        val tag = stack.tag ?: return
        if (!tag.contains(BroomstickItem.TAG_PICTURE, Tag.TAG_COMPOUND.toInt())) return
        val picture = picture(tag) ?: return
        val longest = maxOf(picture.sizeX, picture.sizeY, picture.sizeZ).toFloat()
        pose.pushPose()
        pose.translate(0.5f, 0.5f, 0.5f)
        val fit = when (displayContext) {
            // "\" with the lamp at the top left, as in a slot or an item frame.
            ItemDisplayContext.GUI, ItemDisplayContext.FIXED -> {
                pose.mulPose(Axis.ZP.rotationDegrees(DIAGONAL_DEGREES))
                pose.mulPose(Axis.XP.rotationDegrees(TILT_DEGREES))
                SLOT_FIT
            }
            // Lying on the ground.
            ItemDisplayContext.GROUND, ItemDisplayContext.NONE -> GROUND_FIT
            // Held like a staff: upright, lamp up, the hand a third of the way up.
            else -> {
                pose.translate(0f, STAFF_LENGTH * (0.5f - STAFF_GRIP), 0f)
                pose.mulPose(Axis.ZP.rotationDegrees(UPRIGHT_DEGREES))
                STAFF_LENGTH
            }
        }
        val blockSize = fit / longest
        pose.scale(blockSize, blockSize, blockSize)
        // The blocks are drawn here, not by the item renderer, so an enchanted stack needs the glint added by hand.
        val out = if (stack.hasFoil()) BroomstickGlint.over(buffers, pose.last(), blockSize) else buffers
        pose.mulPose(Axis.YP.rotationDegrees(picture.turn))
        pose.translate(-picture.sizeX / 2f, -picture.sizeY / 2f, -picture.sizeZ / 2f)
        val blocks = Minecraft.getInstance().blockRenderer
        for (cell in picture.cells) {
            val state = picture.states.getOrNull(cell ushr 24 and BYTE) ?: continue
            pose.pushPose()
            pose.translate((cell ushr 16 and BYTE).toFloat(), (cell ushr 8 and BYTE).toFloat(), (cell and BYTE).toFloat())
            blocks.renderSingleBlock(state, pose, out, light, overlay)
            pose.popPose()
        }
        pose.popPose()
    }

    private fun picture(tag: CompoundTag): Picture? {
        val data = tag.getCompound(BroomstickItem.TAG_PICTURE)
        pictures[data]?.let { return it }
        val level = Minecraft.getInstance().level ?: return null
        val size = data.getIntArray(BroomstickItem.TAG_SIZE)
        if (size.size != 3) return null
        val alongX = tag.getBoolean(BroomstickItem.TAG_ALONG_X)
        val sign = if (tag.getBoolean(BroomstickItem.TAG_LAMP_AT_MIN)) -1.0 else 1.0
        // Axis.YP by atan2(z, x) of the lamp direction turns the lamp end onto +X.
        val turn = Math.toDegrees(if (alongX) atan2(0.0, sign) else atan2(sign, 0.0)).toFloat()
        val picture = Picture(BroomstickItem.readPalette(level, data), data.getIntArray(BroomstickItem.TAG_CELLS), size[0], size[1], size[2], turn)
        if (pictures.size >= MAX_CACHED) pictures.clear()
        pictures[data] = picture
        return picture
    }
}
