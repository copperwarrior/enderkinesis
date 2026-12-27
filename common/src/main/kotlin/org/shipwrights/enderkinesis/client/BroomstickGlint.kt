package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import org.joml.Matrix4f
import org.joml.Vector3f
import java.util.IdentityHashMap
import kotlin.math.abs

/** The vanilla atlas step of one 16-pixel sprite, so the pattern has the size that it has on an ordinary item. */
private const val UV_PER_ITEM_UNIT = 1f / 64f

/** Above 45°, so that float noise on a diagonal face cannot change its projection from frame to frame. */
private const val END_FACE_COS = 0.8f

/** True when a face looks along the staff. [alongStaff] is the staff-axis part of its unit normal. */
internal fun isStaffEndFace(alongStaff: Float): Boolean = abs(alongStaff) > END_FACE_COS

// The staff lies along X. On its sides V is the sum of Y and Z: each side keeps the true scale, and the pattern
// continues over the long edges. An end face cannot use that sum, because U would not change on it.
internal fun staffGlintU(x: Float, z: Float, endFace: Boolean): Float = if (endFace) z else x

internal fun staffGlintV(y: Float, z: Float, endFace: Boolean): Float = if (endFace) -y else -(y + z)

/** Adds one continuous vanilla glint over the whole Broomstick item. Render thread only; all objects are reused. */
internal object BroomstickGlint : MultiBufferSource {
    private const val MAX_LAYERS = 64

    private var inner: MultiBufferSource? = null
    private val toPattern = Matrix4f()
    private val staffAxis = Vector3f()
    private val at = Vector3f()

    // One for each type, because a block entity renderer can hold two buffers at the same time.
    private val layers = IdentityHashMap<RenderType, Layer>()

    /** [pose] has the staff along X and blocks of [blockSize] item units. */
    fun over(buffers: MultiBufferSource, pose: PoseStack.Pose, blockSize: Float): MultiBufferSource {
        inner = buffers
        pose.pose().invertAffine(toPattern).scaleLocal(blockSize * UV_PER_ITEM_UNIT)
        pose.normal().getColumn(0, staffAxis)
        return this
    }

    override fun getBuffer(type: RenderType): VertexConsumer {
        val buffers = checkNotNull(inner)
        // The glint buffer takes quads only.
        if (type.mode() != VertexFormat.Mode.QUADS) return buffers.getBuffer(type)
        // The glint comes first, as in ItemRenderer: a request for it can end the batch of a type with no buffer of its own.
        val glint = buffers.getBuffer(RenderType.glintDirect())
        val main = buffers.getBuffer(type)
        val layer = layers[type] ?: Layer(main, glint).also {
            if (layers.size >= MAX_LAYERS) layers.clear()
            layers[type] = it
        }
        layer.main = main
        layer.glint = glint
        return layer
    }

    private class Layer(var main: VertexConsumer, var glint: VertexConsumer) : VertexConsumer {
        private var x = 0f
        private var y = 0f
        private var z = 0f
        private var nx = 0f
        private var ny = 1f
        private var nz = 0f

        override fun vertex(x: Double, y: Double, z: Double): VertexConsumer {
            this.x = x.toFloat()
            this.y = y.toFloat()
            this.z = z.toFloat()
            main.vertex(x, y, z)
            return this
        }

        override fun color(red: Int, green: Int, blue: Int, alpha: Int): VertexConsumer { main.color(red, green, blue, alpha); return this }
        override fun uv(u: Float, v: Float): VertexConsumer { main.uv(u, v); return this }
        override fun overlayCoords(u: Int, v: Int): VertexConsumer { main.overlayCoords(u, v); return this }
        override fun uv2(u: Int, v: Int): VertexConsumer { main.uv2(u, v); return this }

        override fun normal(x: Float, y: Float, z: Float): VertexConsumer {
            nx = x
            ny = y
            nz = z
            main.normal(x, y, z)
            return this
        }

        override fun endVertex() {
            main.endVertex()
            glintVertex(x, y, z, nx, ny, nz)
        }

        override fun vertex(
            x: Float, y: Float, z: Float, red: Float, green: Float, blue: Float, alpha: Float, u: Float, v: Float,
            overlay: Int, light: Int, normalX: Float, normalY: Float, normalZ: Float,
        ) {
            main.vertex(x, y, z, red, green, blue, alpha, u, v, overlay, light, normalX, normalY, normalZ)
            glintVertex(x, y, z, normalX, normalY, normalZ)
        }

        // The equal-depth test needs the same position as the block's own vertex.
        private fun glintVertex(x: Float, y: Float, z: Float, nx: Float, ny: Float, nz: Float) {
            val end = isStaffEndFace(staffAxis.dot(nx, ny, nz))
            toPattern.transformPosition(x, y, z, at)
            glint.vertex(x, y, z, 1f, 1f, 1f, 1f, staffGlintU(at.x, at.z, end), staffGlintV(at.y, at.z, end), 0, 0, nx, ny, nz)
        }

        // Not for the glint: its colour is fixed, and a buffer with a default colour refuses whole vertices.
        override fun defaultColor(red: Int, green: Int, blue: Int, alpha: Int) = main.defaultColor(red, green, blue, alpha)
        override fun unsetDefaultColor() = main.unsetDefaultColor()
    }
}
