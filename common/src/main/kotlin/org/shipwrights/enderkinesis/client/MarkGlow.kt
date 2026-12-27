package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderStateShard
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.renderer.block.model.BakedQuad
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.util.RandomSource
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.state.BlockState
import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3d
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.block.OrbOfLinkingBlock
import org.shipwrights.enderkinesis.item.MarkingItem
import org.shipwrights.enderkinesis.item.OrbSelection
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.getShipManagingPos

private const val MAX_CHANNEL = 0xFF

/** [color] with its brightest channel at full, because added light of a dark link colour does not show. */
internal fun fullBrightness(color: Int): Int {
    val r = color ushr 16 and MAX_CHANNEL
    val g = color ushr 8 and MAX_CHANNEL
    val b = color and MAX_CHANNEL
    val top = maxOf(r, g, b)
    if (top == 0) return 0xFFFFFF
    return (r * MAX_CHANNEL / top shl 16) or (g * MAX_CHANNEL / top shl 8) or (b * MAX_CHANNEL / top)
}

/** Adds light to the block that the held [MarkingItem] marks. Only the holder's client draws it. Render thread only. */
object MarkGlow {
    private const val ORB_ALPHA = 0.45f
    private const val MODEL_ALPHA = 0.4f
    private const val ORB_VIEW_DISTANCE_SQR = OrbBeamLineRenderer.ENDPOINT_VIEW_DISTANCE_SQR

    /** The haze cube of [OrbOfLinkingHazeRenderer]: half its edge, and its offset toward the active face. */
    private const val ORB_HALF = 5f / 16f
    private const val ORB_OFFSET = 1f / 16f

    /** Corner bits x, y, z of each cube face, counter-clockwise from outside. */
    private val CUBE = intArrayOf(
        0, 1, 5, 4, 6, 7, 3, 2, 1, 0, 2, 3,
        4, 5, 7, 6, 5, 1, 3, 7, 0, 4, 6, 2,
    )

    /** The null side holds the quads that no neighbour can hide. */
    private val SIDES: Array<Direction?> = arrayOf(null, *Direction.values())

    private val TYPE: RenderType = RenderType.create(
        "${EnderkinesisMod.MOD_ID}_mark_glow",
        DefaultVertexFormat.POSITION_COLOR,
        VertexFormat.Mode.QUADS,
        1024,
        false,
        false,
        RenderType.CompositeState.builder()
            .setShaderState(RenderStateShard.POSITION_COLOR_SHADER)
            .setTransparencyState(RenderStateShard.LIGHTNING_TRANSPARENCY)
            .setDepthTestState(RenderStateShard.LEQUAL_DEPTH_TEST)
            // The faces lie on the drawn block.
            .setLayeringState(RenderStateShard.POLYGON_OFFSET_LAYERING)
            .setWriteMaskState(RenderStateShard.COLOR_WRITE)
            .setCullState(RenderStateShard.CULL)
            .setOutputState(RenderStateShard.MAIN_TARGET)
            .createCompositeState(false),
    )

    /** The mark of one hand. The server sends a new tag object on each change, so the tag reference keys it. */
    private class HandMark {
        private var tag: CompoundTag? = null
        private var item: MarkingItem? = null
        private var mark: OrbSelection? = null

        fun of(stack: ItemStack, holder: MarkingItem): OrbSelection? {
            if (stack.tag !== tag || holder !== item) {
                tag = stack.tag
                item = holder
                mark = holder.marked(stack)
            }
            return mark
        }
    }

    private val mainMark = HandMark()
    private val offMark = HandMark()
    private val random = RandomSource.create(0L)
    private val origin = Vector3d()
    private val rotation = Quaternionf()

    fun renderAll(poseStack: PoseStack, buffers: MultiBufferSource, cameraX: Double, cameraY: Double, cameraZ: Double) {
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        val level = mc.level ?: return
        val first = draw(poseStack, buffers, level, player.mainHandItem, mainMark, null, cameraX, cameraY, cameraZ)
        draw(poseStack, buffers, level, player.offhandItem, offMark, first, cameraX, cameraY, cameraZ)
    }

    /** Draws the mark of [stack] and returns its position; null when nothing glows. [drawn] glows already. */
    @Suppress("LongParameterList") // One hand's inputs and the camera.
    private fun draw(
        poseStack: PoseStack, buffers: MultiBufferSource, level: ClientLevel, stack: ItemStack, hand: HandMark, drawn: BlockPos?,
        cameraX: Double, cameraY: Double, cameraZ: Double,
    ): BlockPos? {
        val item = stack.item as? MarkingItem ?: return null
        val mark = hand.of(stack, item) ?: return null
        val pos = mark.pos
        if (pos == drawn || mark.dim != level.dimension().location()) return null
        val state = level.getBlockState(pos)
        if (!state.`is`(item.markTarget) || CloakingMixinSupport.isPositionConcealed(pos)) return null
        val isOrb = state.hasProperty(OrbOfLinkingBlock.FACING)
        poseStack.pushPose()
        moveTo(poseStack, level, pos, cameraX, cameraY, cameraZ)
        // The orb's own renderer stops at this distance.
        val shown = !isOrb || origin.distanceSquared(cameraX, cameraY, cameraZ) <= ORB_VIEW_DISTANCE_SQR
        if (shown) {
            val out = buffers.getBuffer(TYPE)
            val matrix = poseStack.last().pose()
            val color = fullBrightness(item.glowColor)
            if (isOrb) orb(out, matrix, state.getValue(OrbOfLinkingBlock.FACING), color) else model(out, matrix, state, color)
        }
        poseStack.popPose()
        return if (shown) pos else null
    }

    /** Puts the block corner at the pose origin and its world position in [origin]. */
    @OptIn(GameTickOnly::class) // The render thread reads the render transform, not physics state.
    private fun moveTo(poseStack: PoseStack, level: ClientLevel, pos: BlockPos, cameraX: Double, cameraY: Double, cameraZ: Double) {
        origin.set(pos.x.toDouble(), pos.y.toDouble(), pos.z.toDouble())
        val transform = (level.getShipManagingPos(pos) as? ClientShip)?.renderTransform
        transform?.shipToWorld?.transformPosition(origin)
        poseStack.translate(origin.x - cameraX, origin.y - cameraY, origin.z - cameraZ)
        if (transform == null) return
        val r = transform.shipToWorldRotation
        poseStack.mulPose(rotation.set(r.x().toFloat(), r.y().toFloat(), r.z().toFloat(), r.w().toFloat()))
        val s = transform.shipToWorldScaling
        poseStack.scale(s.x().toFloat(), s.y().toFloat(), s.z().toFloat())
    }

    private fun orb(out: VertexConsumer, matrix: Matrix4f, facing: Direction, color: Int) {
        val x = 0.5f + facing.stepX * ORB_OFFSET - ORB_HALF
        val y = 0.5f + facing.stepY * ORB_OFFSET - ORB_HALF
        val z = 0.5f + facing.stepZ * ORB_OFFSET - ORB_HALF
        for (corner in CUBE) {
            vertex(
                out, matrix, color, ORB_ALPHA,
                x + (corner and 1) * 2 * ORB_HALF, y + (corner shr 1 and 1) * 2 * ORB_HALF, z + (corner shr 2) * 2 * ORB_HALF,
            )
        }
    }

    private fun model(out: VertexConsumer, matrix: Matrix4f, state: BlockState, color: Int) {
        val model = Minecraft.getInstance().blockRenderer.getBlockModel(state)
        for (side in SIDES) {
            val quads = model.getQuads(state, side, random)
            for (i in quads.indices) quad(out, matrix, quads[i], color)
        }
    }

    private fun quad(out: VertexConsumer, matrix: Matrix4f, quad: BakedQuad, color: Int) {
        val data = quad.vertices
        val stride = data.size / 4
        for (corner in 0 until 4) {
            val at = corner * stride
            vertex(
                out, matrix, color, MODEL_ALPHA,
                Float.fromBits(data[at]), Float.fromBits(data[at + 1]), Float.fromBits(data[at + 2]),
            )
        }
    }

    @Suppress("LongParameterList") // One vertex.
    private fun vertex(out: VertexConsumer, matrix: Matrix4f, color: Int, alpha: Float, x: Float, y: Float, z: Float) {
        out.vertex(matrix, x, y, z)
            .color(color ushr 16 and MAX_CHANNEL, color ushr 8 and MAX_CHANNEL, color and MAX_CHANNEL, (alpha * MAX_CHANNEL).toInt())
            .endVertex()
    }
}
