package org.shipwrights.enderkinesis.client.model

import com.mojang.blaze3d.vertex.VertexConsumer

/** Passes vertices to [delegate] with V moved by [vOffset], to show one frame of a vertical strip texture. Reused, so it allocates nothing. */
class FrameStripConsumer : VertexConsumer {
    lateinit var delegate: VertexConsumer
    var vOffset = 0f

    override fun vertex(x: Double, y: Double, z: Double): VertexConsumer = apply { delegate.vertex(x, y, z) }
    override fun color(red: Int, green: Int, blue: Int, alpha: Int): VertexConsumer = apply { delegate.color(red, green, blue, alpha) }
    override fun uv(u: Float, v: Float): VertexConsumer = apply { delegate.uv(u, v + vOffset) }
    override fun overlayCoords(u: Int, v: Int): VertexConsumer = apply { delegate.overlayCoords(u, v) }
    override fun uv2(u: Int, v: Int): VertexConsumer = apply { delegate.uv2(u, v) }
    override fun normal(x: Float, y: Float, z: Float): VertexConsumer = apply { delegate.normal(x, y, z) }
    override fun endVertex() = delegate.endVertex()
    override fun defaultColor(red: Int, green: Int, blue: Int, alpha: Int) = delegate.defaultColor(red, green, blue, alpha)
    override fun unsetDefaultColor() = delegate.unsetDefaultColor()
}
