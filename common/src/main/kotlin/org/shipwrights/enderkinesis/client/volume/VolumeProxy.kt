package org.shipwrights.enderkinesis.client.volume

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.Tesselator
import com.mojang.blaze3d.vertex.VertexBuffer
import com.mojang.blaze3d.vertex.VertexFormat
import net.minecraft.client.renderer.EffectInstance
import org.joml.Matrix4f

/**
 * Draws a volume program over the far faces of a box instead of the full screen, so a small
 * volume costs only the pixels it covers. Far faces cover each pixel one time, also with the
 * camera in the box. The program uses the `volume_proxy` vertex shader: set `ViewProj`
 * ([VolumeView.pushViewProj]), `LocalToView`, `BoxMin` and `BoxMax`. Render thread only.
 */
object VolumeProxy {
    private var cube: VertexBuffer? = null
    // In a VolumeLayer run, each box goes to VolumeLayer.addDrawn, read back from the uniforms the vertex shader uses.
    private var layerRun = false
    private var applied: EffectInstance? = null
    private val viewProj = Matrix4f()
    private val localToView = Matrix4f()
    private val localToClip = Matrix4f()
    // Units this run bound a shared texture on, as bits.
    private var sharedUnits = 0
    private val SHARED_NAMES = arrayOf("NoiseTex", "FbmWisps", "FbmGusts", "FbmSun")
    private const val NO_UNIT = -1
    // The units come from the program JSON, so they hold for the life of an EffectInstance; weak so a reload frees the old one.
    private val sharedUnitsOf = java.util.WeakHashMap<EffectInstance, IntArray>()

    fun begin(main: RenderTarget, blend: VolumeComposite.Blend = VolumeComposite.Blend.ALPHA) {
        VolumeComposite.bindOverMain(main, blend)
        beginBound()
    }

    /**
     * Like [begin], into [VolumeLayer], and sets `ScreenSize` of [effect] to the layer size. The JSON blend of [effect]
     * must suit the layer ([VolumeComposite.bindLayerBlend]). End the run with [end]; the stage owner flushes the layer.
     * False when nothing is bound.
     */
    fun beginLayer(
        main: RenderTarget, view: VolumeView, effect: EffectInstance, blend: VolumeComposite.Blend = VolumeComposite.Blend.PREMULTIPLIED,
    ): Boolean {
        if (!VolumeLayer.begin(main, view, bounded = true)) return false
        VolumeComposite.bindLayerBlend(blend)
        VolumeLayer.pushScreenSize(effect)
        beginBound()
        layerRun = true
        return true
    }

    /** Like [begin], for a target and blend that the caller bound. End the run with [endBound]. */
    fun beginBound() {
        // The cube faces wind inward, so back-face culling keeps only the far faces.
        RenderSystem.enableCull()
        (cube ?: buildCube().also { cube = it }).bind()
    }

    /** Call after the uniforms of this box are set. */
    fun draw(effect: EffectInstance) {
        effect.apply()
        applied = effect
        bindShared(effect)
        drawApplied()
    }

    // A program names the shared 3D textures it reads (volume_noise.glsl) as int uniforms in its JSON; bind each on that unit.
    private fun bindShared(effect: EffectInstance) {
        val units = sharedUnitsOf.getOrPut(effect) { unitsOf(effect) }
        for (i in units.indices) {
            val unit = units[i]
            if (unit == NO_UNIT) continue
            VolumeTextures.bind3D(unit, sharedTexture(i))
            sharedUnits = sharedUnits or (1 shl unit)
        }
    }

    private fun unitsOf(effect: EffectInstance) =
        IntArray(SHARED_NAMES.size) { effect.getUniform(SHARED_NAMES[it])?.intBuffer?.get(0) ?: NO_UNIT }

    private fun sharedTexture(index: Int): Int = when (index) {
        0 -> ValueNoise3D.textureId()
        1 -> VolumeFbm.WISPS.textureId()
        2 -> VolumeFbm.GUSTS.textureId()
        else -> VolumeFbm.SUN.textureId()
    }

    /**
     * Draws with the program that the last [draw] bound, so a run of boxes binds the program one time.
     * Call [com.mojang.blaze3d.shaders.Uniform.upload] on the uniforms that changed for this box first.
     */
    fun drawApplied() {
        val c = checkNotNull(cube) { "VolumeProxy.draw without begin" }
        if (layerRun) addLayerBox()
        c.draw()
    }

    private fun addLayerBox() {
        val e = applied
        val vp = e?.getUniform("ViewProj")?.floatBuffer
        val lv = e?.getUniform("LocalToView")?.floatBuffer
        val lo = e?.getUniform("BoxMin")?.floatBuffer
        val hi = e?.getUniform("BoxMax")?.floatBuffer
        if (vp == null || lv == null || lo == null || hi == null) {
            VolumeLayer.addAll()
            return
        }
        viewProj.set(0, vp).mul(localToView.set(0, lv), localToClip)
        VolumeLayer.addDrawn(localToClip, lo.get(0), lo.get(1), lo.get(2), hi.get(0), hi.get(1), hi.get(2))
    }

    fun end(main: RenderTarget, effect: EffectInstance) {
        endBound(effect)
        VolumeComposite.restore(main)
    }

    /** Ends a [beginBound] run. The caller restores its target and state. */
    fun endBound(effect: EffectInstance) {
        layerRun = false
        applied = null
        var units = sharedUnits
        while (units != 0) {
            val unit = Integer.numberOfTrailingZeros(units)
            VolumeTextures.bind3D(unit, 0)
            units = units and (units - 1)
        }
        sharedUnits = 0
        effect.clear()
        VertexBuffer.unbind()
    }

    private fun buildCube(): VertexBuffer {
        val builder = Tesselator.getInstance().builder
        builder.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION)
        for (axis in 0 until 3) {
            for (side in 0..1) emitInwardFace(builder, axis, side)
        }
        return VertexBuffer(VertexBuffer.Usage.STATIC).also {
            it.bind()
            it.upload(builder.end())
            VertexBuffer.unbind()
        }
    }

    private fun emitInwardFace(builder: com.mojang.blaze3d.vertex.BufferBuilder, axis: Int, side: Int) {
        val u = (axis + 1) % 3
        val v = (axis + 2) % 3
        val corners = Array(4) { DoubleArray(3) }
        val uv = arrayOf(intArrayOf(0, 0), intArrayOf(1, 0), intArrayOf(1, 1), intArrayOf(0, 1))
        for (i in 0 until 4) {
            corners[i][axis] = side.toDouble()
            corners[i][u] = uv[i][0].toDouble()
            corners[i][v] = uv[i][1].toDouble()
        }
        // (u × v) is +axis, so this order winds CCW seen from +axis; the face on side 1 must turn around.
        val order = if (side == 1) intArrayOf(3, 2, 1, 0) else intArrayOf(0, 1, 2, 3)
        for (i in order) builder.vertex(corners[i][0], corners[i][1], corners[i][2]).endVertex()
    }
}
