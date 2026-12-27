package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferUploader
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.Tesselator
import com.mojang.blaze3d.vertex.VertexFormat
import dev.architectury.event.events.client.ClientReloadShadersEvent
import net.minecraft.Util
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.ShaderInstance
import net.minecraft.resources.ResourceLocation
import org.joml.Matrix4f
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL30
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.client.volume.HalfResTarget
import java.util.function.Supplier

/**
 * The Abyss sky in place of the vanilla End box: a half-res dome, then one full-res pass that upscales it and
 * adds the stars. [renderOverlay] puts the haze and the low mist over the sea. Render thread only.
 */
object YgannSkyDome {

    private val END_SKY: ResourceLocation = ResourceLocation("textures/environment/end_sky.png")

    private const val MODE_DOME = 0f
    private const val MODE_OVERLAY = 1f
    private const val MODE_UPSCALE_STARS = 3f

    private var domeShader: ShaderInstance? = null
    private var overlayShader: ShaderInstance? = null
    private val domeSupplier: Supplier<ShaderInstance> = Supplier { checkNotNull(domeShader) }
    private val overlaySupplier: Supplier<ShaderInstance> = Supplier { checkNotNull(overlayShader) }

    // RGBA16F: the dark gradient bands in 8 bits before the upscale filters it.
    private val half = HalfResTarget(GL30.GL_RGBA16F, GL11.GL_RGBA, GL11.GL_LINEAR)
    private val invViewProj = Matrix4f()
    private var time = 0.0
    private var breath = 0.5

    /** Updated each sky frame; the sea, the tentacles and the Ygann fog read it. */
    val haze = SkyHaze()

    fun init() {
        ClientReloadShadersEvent.EVENT.register { provider, sink ->
            val res = namespacedShaderProvider(provider, EnderkinesisMod.MOD_ID)
            sink.registerShader(ShaderInstance(res, "rendertype_ygann_sky", DefaultVertexFormat.POSITION)) {
                domeShader = it
            }
            sink.registerShader(ShaderInstance(res, "rendertype_ygann_sky_overlay", DefaultVertexFormat.POSITION)) {
                overlayShader = it
            }
        }
    }

    /** False when the shader is not loaded; the caller then draws the End box. */
    @JvmStatic
    fun renderDome(poseStack: PoseStack): Boolean {
        val dome = domeShader ?: return false
        val mc = Minecraft.getInstance()
        val t = Util.getMillis() / 1000.0
        time = skyShaderTime(t)
        breath = skyBreath(t)
        haze.update(breath)
        invViewProj.set(RenderSystem.getProjectionMatrix())
            .mul(RenderSystem.getModelViewMatrix())
            .mul(poseStack.last().pose())
            .invert()

        RenderSystem.depthMask(false)
        RenderSystem.disableDepthTest()
        RenderSystem.disableCull()
        RenderSystem.setShaderTexture(0, END_SKY)
        val otherSampler1 = RenderSystem.getShaderTexture(1)
        RenderSystem.setShader(domeSupplier)

        val main = mc.mainRenderTarget
        setUniforms(dome, MODE_DOME)
        half.bind(main)
        drawQuad()
        main.bindWrite(true)

        RenderSystem.setShaderTexture(1, half.textureId)
        setUniforms(dome, MODE_UPSCALE_STARS)
        drawQuad()
        RenderSystem.setShaderTexture(1, otherSampler1)

        RenderSystem.enableCull()
        RenderSystem.enableDepthTest()
        RenderSystem.depthMask(true)
        return true
    }

    /** Haze and mist over the sea. Call after the wave grid. */
    internal fun renderOverlay() {
        val overlay = overlayShader ?: return
        RenderSystem.setShader(overlaySupplier)
        setUniforms(overlay, MODE_OVERLAY)
        drawQuad()
    }

    private fun setUniforms(shader: ShaderInstance, mode: Float) {
        val cam = Minecraft.getInstance().gameRenderer.mainCamera.position
        shader.safeGetUniform("Mode").set(mode)
        shader.safeGetUniform("Time").set(time.toFloat())
        shader.safeGetUniform("Breath").set(breath.toFloat())
        shader.safeGetUniform("CamXZ").set(cam.x.toFloat(), cam.z.toFloat())
        shader.safeGetUniform("InvViewProj").set(invViewProj)
        shader.setSeaEventUniforms(YgannSeaEventClock.frame)
    }

    private fun drawQuad() {
        val bb = Tesselator.getInstance().builder
        bb.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION)
        bb.vertex(-1.0, -1.0, 0.0).endVertex()
        bb.vertex(1.0, -1.0, 0.0).endVertex()
        bb.vertex(1.0, 1.0, 0.0).endVertex()
        bb.vertex(-1.0, 1.0, 0.0).endVertex()
        BufferUploader.drawWithShader(bb.end())
    }
}
