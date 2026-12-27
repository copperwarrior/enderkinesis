package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.VertexConsumer

/**
 * Multiplies vertex alpha by [alpha]. Vanilla ModelBlockRenderer always writes alpha 1, so this is how a baked model
 * draws faded. Render thread only; chained calls return `this`.
 */
class AlphaVertexConsumer : VertexConsumer {
    private var delegate: VertexConsumer? = null

    var alpha = 1f

    fun wrap(consumer: VertexConsumer): AlphaVertexConsumer {
        delegate = consumer
        return this
    }

    private val out: VertexConsumer get() = checkNotNull(delegate) { "wrap() first" }

    // putBulkData sends each vertex here; forwarding it keeps the BufferBuilder fast path.
    @Suppress("LongParameterList") // Vanilla interface signature.
    override fun vertex(
        x: Float, y: Float, z: Float, red: Float, green: Float, blue: Float, a: Float,
        u: Float, v: Float, overlay: Int, light: Int, nx: Float, ny: Float, nz: Float,
    ) = out.vertex(x, y, z, red, green, blue, a * alpha, u, v, overlay, light, nx, ny, nz)

    override fun vertex(x: Double, y: Double, z: Double): VertexConsumer {
        out.vertex(x, y, z)
        return this
    }

    override fun color(r: Int, g: Int, b: Int, a: Int): VertexConsumer {
        out.color(r, g, b, (a * alpha).toInt().coerceIn(0, 255))
        return this
    }

    override fun uv(u: Float, v: Float): VertexConsumer {
        out.uv(u, v)
        return this
    }

    override fun overlayCoords(u: Int, v: Int): VertexConsumer {
        out.overlayCoords(u, v)
        return this
    }

    override fun uv2(u: Int, v: Int): VertexConsumer {
        out.uv2(u, v)
        return this
    }

    override fun normal(x: Float, y: Float, z: Float): VertexConsumer {
        out.normal(x, y, z)
        return this
    }

    override fun endVertex() = out.endVertex()

    override fun defaultColor(r: Int, g: Int, b: Int, a: Int) = out.defaultColor(r, g, b, (a * alpha).toInt().coerceIn(0, 255))

    override fun unsetDefaultColor() = out.unsetDefaultColor()
}
