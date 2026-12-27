package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.platform.GlStateManager
import com.mojang.blaze3d.shaders.BlendMode
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.VertexBuffer
import com.mojang.blaze3d.vertex.VertexFormat
import dev.architectury.event.events.client.ClientReloadShadersEvent
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.ShaderInstance
import org.joml.Matrix4f
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL13
import org.lwjgl.opengl.GL14
import org.lwjgl.opengl.GL20
import org.lwjgl.opengl.GL30
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.mod.api.events.PostRenderShipEvent
import org.valkyrienskies.mod.api.render.ShipMaterial
import org.valkyrienskies.mod.api.render.ShipMaterialSelection
import org.valkyrienskies.mod.api.render.ShipRenderView
import org.valkyrienskies.mod.api.vsApi

/**
 * The +10 colour wash (a VS2 ship material) and the +3 crease outline (our own screen pass after the ship draws,
 * inside the VS2 hull mask) after a lattice assembly. Render thread only.
 */
object LatticeAssemblyHullFx {
    private const val TICKS_PER_SECOND = 20.0
    private const val MAX_EFFECTS = 4
    private const val SAMPLER_UNITS = 2

    private var count = 0
    private val shipIds = LongArray(MAX_EFFECTS)
    private val usedX = IntArray(MAX_EFFECTS)
    private val usedY = IntArray(MAX_EFFECTS)
    private val usedZ = IntArray(MAX_EFFECTS)
    private val startTimes = DoubleArray(MAX_EFFECTS)
    private val reach = FloatArray(MAX_EFFECTS)

    private var washMaterial: ShipMaterial? = null
    private var shader: ShaderInstance? = null
    private var uniforms: Uniforms? = null
    private var quad: VertexBuffer? = null
    private val opaque = BlendMode()
    private val viewToShip = Matrix4f()
    private val identity = Matrix4f()
    private val savedTextures = IntArray(SAMPLER_UNITS)

    private class Uniforms(val shader: ShaderInstance) {
        val bounds = shader.safeGetUniform("Bounds")
        val screenSize = shader.safeGetUniform("ScreenSize")
        val projParams = shader.safeGetUniform("ProjParams")
        val viewToShip = shader.safeGetUniform("ViewToShip")
        val usedPos = shader.safeGetUniform("UsedPos")
        val seconds = shader.safeGetUniform("Seconds")
        val frontSpeed = shader.safeGetUniform("FrontSpeed")
    }

    /** VS2 reads the material list when the shaders load, so call this from the early client init. */
    fun registerEarly() {
        washMaterial = vsApi.registerShipMaterial(EnderkinesisMod.id("lattice_wash"))
        vsApi.registerShipMaterialSelector { ship, view -> selectWash(ship, view) }
        vsApi.postRenderShipEvent.on { event, _ -> drawOutline(event) }
    }

    fun init() {
        ClientReloadShadersEvent.EVENT.register { provider, sink ->
            sink.registerShader(
                ShaderInstance(provider.preferringModNamespace(), "rendertype_lattice_crease_outline", DefaultVertexFormat.POSITION),
            ) { instance -> shader = instance }
        }
    }

    fun clear() {
        count = 0
    }

    /** [x], [y] and [z] are the shipyard cell of the used lattice; [time] is game time in ticks. The front speed scales with the hull size. */
    fun start(ship: ClientShip, x: Int, y: Int, z: Int, time: Double) {
        if (indexOf(ship.id) >= 0) return
        if (count == MAX_EFFECTS) return
        val box = ship.shipAABB ?: return
        shipIds[count] = ship.id
        usedX[count] = x; usedY[count] = y; usedZ[count] = z
        startTimes[count] = time
        reach[count] = hullReach(
            x + 0.5f, y + 0.5f, z + 0.5f, box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ(),
        )
        count++
    }

    /** Drops the effects that ended. */
    fun sweep(time: Double) {
        var i = count
        while (--i >= 0) {
            if (seconds(i, time) < HULL_WASH_END_SECONDS) continue
            count--
            shipIds[i] = shipIds[count]; usedX[i] = usedX[count]; usedY[i] = usedY[count]; usedZ[i] = usedZ[count]
            startTimes[i] = startTimes[count]; reach[i] = reach[count]
        }
    }

    private fun indexOf(shipId: Long): Int {
        for (i in 0 until count) if (shipIds[i] == shipId) return i
        return -1
    }

    private fun seconds(i: Int, time: Double): Float = ((time - startTimes[i]) / TICKS_PER_SECOND).toFloat()

    private fun viewTime(view: ShipRenderView): Double = view.level.gameTime.toDouble() + view.partialTick.toDouble()

    // Material positions are shipyard less the claim start in X and Z, so floats keep their precision.
    private fun selectWash(ship: ClientShip, view: ShipRenderView): ShipMaterialSelection? {
        if (count == 0) return null
        val material = washMaterial ?: return null
        val i = indexOf(ship.id)
        if (i < 0) return null
        val seconds = seconds(i, viewTime(view))
        if (seconds < 0f || seconds >= HULL_WASH_END_SECONDS) return null
        val claim = ship.chunkClaim
        return ShipMaterialSelection(
            material, x = packWashTime(seconds, hullFrontSpeed(reach[i], HULL_WASH_SWEEP_SECONDS)),
            y = usedX[i] + 0.5f - (claim.xStart shl 4), z = usedY[i] + 0.5f, w = usedZ[i] + 0.5f - (claim.zStart shl 4),
        )
    }

    private fun drawOutline(event: PostRenderShipEvent) {
        if (count == 0) return
        val i = indexOf(event.ship.id)
        if (i < 0) return
        val seconds = seconds(i, viewTime(event.view))
        if (seconds < 0f || seconds >= HULL_OUTLINE_END_SECONDS) return
        val sh = shader ?: return
        val main = Minecraft.getInstance().mainRenderTarget
        // Our pass reads the main depth texture, so it runs only when the main target is the scene target.
        if (GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING) != main.frameBufferId) return
        val mask = event.geometryMask() ?: return
        if (mask.width <= 0 || mask.height <= 0) return
        val w = mask.textureWidth.toFloat()
        val h = mask.textureHeight.toFloat()
        if (mask.textureWidth != main.width || mask.textureHeight != main.height) return

        val u = uniforms?.takeIf { it.shader === sh } ?: Uniforms(sh).also { uniforms = it }
        val projection = event.view.projectionMatrix
        u.bounds.set(
            mask.x / w * 2f - 1f, mask.y / h * 2f - 1f,
            (mask.x + mask.width) / w * 2f - 1f, (mask.y + mask.height) / h * 2f - 1f,
        )
        u.screenSize.set(w, h)
        u.projParams.set(projection.m00(), projection.m11(), projection.m22(), projection.m32())
        u.viewToShip.set(viewToShip.set(event.poseStack.last().pose()).invert())
        val origin = event.origin
        u.usedPos.set(
            (usedX[i] - origin.x) + 0.5f, (usedY[i] - origin.y) + 0.5f, (usedZ[i] - origin.z) + 0.5f,
        )
        u.seconds.set(seconds)
        u.frontSpeed.set(hullFrontSpeed(reach[i], HULL_OUTLINE_SWEEP_SECONDS))
        sh.setSampler("SceneDepth", main.depthTextureId)
        sh.setSampler("HullMask", mask.textureId)
        drawPass(sh)
    }

    // VS2 and the other overlay listeners own the GL state here, so save what the pass changes and put it back.
    private fun drawPass(sh: ShaderInstance) {
        val depthTest = GL11.glIsEnabled(GL11.GL_DEPTH_TEST)
        val depthWrite = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK)
        val blend = GL11.glIsEnabled(GL11.GL_BLEND)
        val srcRgb = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB)
        val dstRgb = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB)
        val srcAlpha = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA)
        val dstAlpha = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA)
        val activeTexture = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE)
        val program = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM)
        for (unit in 0 until SAMPLER_UNITS) {
            GlStateManager._activeTexture(GL13.GL_TEXTURE0 + unit)
            savedTextures[unit] = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D)
        }

        RenderSystem.disableDepthTest()
        RenderSystem.depthMask(false)
        RenderSystem.enableBlend()
        RenderSystem.blendFuncSeparate(GL11.GL_ONE, GL11.GL_ONE, GL11.GL_ZERO, GL11.GL_ONE)
        val vb = quad ?: buildQuad().also { quad = it }
        vb.bind()
        vb.drawWithShader(identity, identity, sh)
        VertexBuffer.unbind()

        opaque.apply()
        if (blend) RenderSystem.enableBlend() else RenderSystem.disableBlend()
        RenderSystem.blendFuncSeparate(srcRgb, dstRgb, srcAlpha, dstAlpha)
        RenderSystem.depthMask(depthWrite)
        if (depthTest) RenderSystem.enableDepthTest() else RenderSystem.disableDepthTest()
        for (unit in 0 until SAMPLER_UNITS) {
            GlStateManager._activeTexture(GL13.GL_TEXTURE0 + unit)
            GlStateManager._bindTexture(savedTextures[unit])
        }
        GlStateManager._activeTexture(activeTexture)
        GlStateManager._glUseProgram(program)
    }

    private fun buildQuad(): VertexBuffer {
        val b = BufferBuilder(DefaultVertexFormat.POSITION.vertexSize * 4)
        b.begin(VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION)
        b.vertex(0.0, 0.0, 0.0).endVertex()
        b.vertex(1.0, 0.0, 0.0).endVertex()
        b.vertex(1.0, 1.0, 0.0).endVertex()
        b.vertex(0.0, 1.0, 0.0).endVertex()
        val vb = VertexBuffer(VertexBuffer.Usage.STATIC)
        vb.bind()
        vb.upload(b.end())
        VertexBuffer.unbind()
        return vb
    }
}
