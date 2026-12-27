package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.DefaultVertexFormat
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.SheetedDecalTextureGenerator
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import net.minecraft.client.Camera
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.client.renderer.LightTexture
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderStateShard
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.renderer.Sheets
import net.minecraft.client.renderer.texture.OverlayTexture
import net.minecraft.client.resources.model.BakedModel
import net.minecraft.client.resources.model.ModelBakery
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import net.minecraft.util.Mth
import net.minecraft.world.entity.player.Player
import net.minecraft.world.inventory.InventoryMenu
import net.minecraft.world.level.LightLayer
import net.minecraft.world.phys.Vec3
import net.minecraft.world.phys.shapes.Shapes
import org.joml.Quaternionf
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.block.AncriteChainBlock
import org.shipwrights.enderkinesis.body.GREAT_CHAIN_LINK
import org.shipwrights.enderkinesis.body.GreatChainSignalLine
import org.shipwrights.enderkinesis.body.NO_GREAT_CHAIN_LINK
import org.shipwrights.enderkinesis.body.isNativeLinkKey
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.config.VSGameConfig
import org.valkyrienskies.mod.common.render.light.ShipEntityLighting
import org.valkyrienskies.mod.common.render.light.VsDynamicLight
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.compat.VSRenderer
import org.valkyrienskies.mod.mixin.ValkyrienCommonMixinConfigPlugin
import kotlin.math.sqrt

/** Draws [MODEL_LOCATION] at each Great Chain link body's pose. */
@OptIn(GameTickOnly::class, VsBeta::class)
object GreatChainRenderer {

    val MODEL_LOCATION = ResourceLocation("enderkinesis", "block/great_chain")

    val BRIGHT_MODEL_LOCATION = ResourceLocation("enderkinesis", "block/great_chain_bright")

    @JvmField
    var model: BakedModel? = null

    /** The same shape on great_chain_bright; it fades in over a powered link with its power. */
    @JvmField
    var brightModel: BakedModel? = null

    private const val MAX_DISTANCE_SQR = 128.0 * 128.0
    private const val OUTLINE_ALPHA = 0.4f

    /** Start, end and unit direction of each edge. */
    private const val EDGE_FLOATS = 9

    /** The merged edges of the link boxes, as vanilla merges a block shape's, in model blocks (the drawn pose's frame). */
    private val outlineEdges: FloatArray by lazy {
        val c = GREAT_CHAIN_LINK.modelCentre
        val shape = GREAT_CHAIN_LINK.boxes.fold(Shapes.empty()) { acc, b ->
            Shapes.or(acc, Shapes.box(
                c.x() + b.cx - b.hx, c.y() + b.cy - b.hy, c.z() + b.cz - b.hz,
                c.x() + b.cx + b.hx, c.y() + b.cy + b.hy, c.z() + b.cz + b.hz,
            ))
        }
        val edges = ArrayList<Float>()
        shape.forAllEdges { x1, y1, z1, x2, y2, z2 ->
            val dx = x2 - x1
            val dy = y2 - y1
            val dz = z2 - z1
            val len = sqrt(dx * dx + dy * dy + dz * dz)
            for (v in doubleArrayOf(x1, y1, z1, x2, y2, z2, dx / len, dy / len, dz / len)) edges.add(v.toFloat())
        }
        edges.toFloatArray()
    }

    // Render thread only.
    private val centre = Vector3d()
    private val turn = Quaternionf()
    private val cursor = BlockPos.MutableBlockPos()
    private val fadeConsumer = AlphaVertexConsumer()
    private var lights = IntArray(0)

    // Vanilla entity shader; no depth write and a polygon offset, so the bright copy blends over the base link.
    private val BRIGHT_FADE: RenderType = RenderType.create(
        "enderkinesis:great_chain_bright_fade",
        DefaultVertexFormat.NEW_ENTITY,
        VertexFormat.Mode.QUADS,
        256,
        true,
        true,
        RenderType.CompositeState.builder()
            .setShaderState(RenderStateShard.ShaderStateShard(GameRenderer::getRendertypeEntityTranslucentCullShader))
            .setTextureState(RenderStateShard.TextureStateShard(InventoryMenu.BLOCK_ATLAS, false, false))
            .setTransparencyState(RenderStateShard.TRANSLUCENT_TRANSPARENCY)
            .setLightmapState(RenderStateShard.LIGHTMAP)
            .setOverlayState(RenderStateShard.OVERLAY)
            .setWriteMaskState(RenderStateShard.COLOR_WRITE)
            .setLayeringState(RenderStateShard.POLYGON_OFFSET_LAYERING)
            .createCompositeState(false),
    )

    /**
     * Called after the translucent layer, before the volume depth copy. Flushes its own buffers; true when at least one
     * base link drew.
     */
    fun render(poseStack: PoseStack, camera: Camera): Boolean {
        val ids = GreatChainClient.ids
        if (ids.isEmpty() && !GreatChainNativeClient.hasAny()) return false
        val model = model ?: return false
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return false
        val buffers = mc.renderBuffers().bufferSource()
        val consumer = buffers.getBuffer(Sheets.solidBlockSheet())
        val cam = camera.position
        // The near list (160 blocks) reaches past MAX_DISTANCE_SQR; the full id set grows with each explored area.
        val near = GreatChainClient.near(level)
        if (lights.size < near.size) lights = IntArray(near.size)
        var powered = false
        var drawn = 0
        for (k in near.indices) {
            if (!pose(poseStack, level, cam, near[k])) continue
            val power = GreatChainClient.power.get(near[k]).toInt()
            lights[k] = drawBase(poseStack, consumer, model, level, centre)
            poseStack.popPose()
            powered = powered || power > 0
            drawn++
        }
        drawn += GreatChainNativeClient.render(poseStack, camera, consumer, model, level)
        CrepusculightChainsClient.render(poseStack, camera, buffers.getBuffer(Sheets.cutoutBlockSheet()), level)
        buffers.endBatch(Sheets.cutoutBlockSheet())
        powered = powered || GreatChainNativeClient.drewPowered
        // The bright pass tests depth against the base links and writes none, so the base must draw first.
        buffers.endBatch(Sheets.solidBlockSheet())
        // No link in range: the caller then skips its late depth copy. A crack or outline needs a drawn link too.
        if (drawn == 0) return false
        drawCracks(poseStack, level, cam, model)
        drawOutline(poseStack, level, cam, buffers)
        val bright = brightModel
        if (!powered || bright == null) return true
        val fade = fadeConsumer.wrap(buffers.getBuffer(BRIGHT_FADE))
        for (k in near.indices) {
            val power = GreatChainClient.power.get(near[k]).toInt()
            if (power <= 0 || !pose(poseStack, level, cam, near[k])) continue
            drawBright(poseStack, fade, bright, power, lights[k])
            poseStack.popPose()
        }
        GreatChainNativeClient.renderBright(poseStack, camera, fade, bright)
        buffers.endBatch(BRIGHT_FADE)
        return true
    }

    /** Draws a base link at the pushed pose, lit as an entity at its centre, at least at an ancrite chain's light. */
    internal fun drawBase(poseStack: PoseStack, consumer: VertexConsumer, model: BakedModel, level: ClientLevel, at: Vector3dc): Int {
        val light = linkLight(level, at.x(), at.y(), at.z(), AncriteChainBlock.LIGHT_EMISSION)
        Minecraft.getInstance().blockRenderer.modelRenderer.renderModel(poseStack.last(), consumer, null, model, 1f, 1f, 1f, light, OverlayTexture.NO_OVERLAY)
        return light
    }

    /** The bright copy over a base link at the pushed pose: its tint follows the ancrite chain, its alpha the power. */
    internal fun drawBright(poseStack: PoseStack, fade: AlphaVertexConsumer, bright: BakedModel, power: Int, light: Int) {
        val t = (AncriteChainBlock.getColorForPower(power) and 0xFF) / 255f
        fade.alpha = power.toFloat() / GreatChainSignalLine.MAX_POWER
        Minecraft.getInstance().blockRenderer.modelRenderer.renderModel(poseStack.last(), fade, null, bright, t, t, t, light, OverlayTexture.NO_OVERLAY)
    }

    /** The crack stages that the server sent, drawn on the links as vanilla draws them on a block being mined. */
    private fun drawCracks(poseStack: PoseStack, level: ClientLevel, cam: Vec3, model: BakedModel) {
        val cracks = GreatChainClient.cracks
        if (cracks.isEmpty()) return
        val mc = Minecraft.getInstance()
        val crumbling = mc.renderBuffers().crumblingBufferSource()
        val it = cracks.long2ByteEntrySet().fastIterator()
        while (it.hasNext()) {
            val entry = it.next()
            if (!pushLinkPose(poseStack, level, cam, entry.longKey)) continue
            val last = poseStack.last()
            val stage = entry.byteValue.toInt().coerceIn(0, ModelBakery.DESTROY_TYPES.size - 1)
            val decal = SheetedDecalTextureGenerator(crumbling.getBuffer(ModelBakery.DESTROY_TYPES[stage]), last.pose(), last.normal(), 1f)
            mc.blockRenderer.modelRenderer.renderModel(last, decal, null, model, 1f, 1f, 1f, LightTexture.FULL_BRIGHT, OverlayTexture.NO_OVERLAY)
            poseStack.popPose()
        }
        crumbling.endBatch()
    }

    /** The vanilla block outline (colour, alpha, line type) around the link under the crosshair. */
    private fun drawOutline(poseStack: PoseStack, level: ClientLevel, cam: Vec3, buffers: MultiBufferSource.BufferSource) {
        val mc = Minecraft.getInstance()
        if (mc.options.hideGui || mc.cameraEntity !is Player) return
        val key = GreatChainPick.targetKey()
        if (key == NO_GREAT_CHAIN_LINK || !pushLinkPose(poseStack, level, cam, key)) return
        val consumer = buffers.getBuffer(RenderType.lines())
        val pose = poseStack.last()
        val e = outlineEdges
        var i = 0
        while (i < e.size) {
            consumer.vertex(pose.pose(), e[i], e[i + 1], e[i + 2]).color(0f, 0f, 0f, OUTLINE_ALPHA)
                .normal(pose.normal(), e[i + 6], e[i + 7], e[i + 8]).endVertex()
            consumer.vertex(pose.pose(), e[i + 3], e[i + 4], e[i + 5]).color(0f, 0f, 0f, OUTLINE_ALPHA)
                .normal(pose.normal(), e[i + 6], e[i + 7], e[i + 8]).endVertex()
            i += EDGE_FLOATS
        }
        poseStack.popPose()
        buffers.endBatch(RenderType.lines())
    }

    private fun pushLinkPose(poseStack: PoseStack, level: ClientLevel, cam: Vec3, key: Long): Boolean =
        if (isNativeLinkKey(key)) GreatChainNativeClient.pushPose(poseStack, cam, key) else pose(poseStack, level, cam, key)

    /** Pushes the pose of link body [id] and sets [centre]; false (and no push) when it is gone or too far. */
    private fun pose(poseStack: PoseStack, level: ClientLevel, cam: Vec3, id: Long): Boolean {
        val body = level.shipObjectWorld.allBodies.getById(id) ?: return false
        val transform = body.renderTransform
        transform.toWorld.transformPosition(centre.set(0.0, 0.0, 0.0))
        val dx = centre.x - cam.x
        val dy = centre.y - cam.y
        val dz = centre.z - cam.z
        if (dx * dx + dy * dy + dz * dz > MAX_DISTANCE_SQR) return false
        val q = transform.rotation
        poseStack.pushPose()
        poseStack.translate(dx, dy, dz)
        poseStack.mulPose(turn.set(q.x().toFloat(), q.y().toFloat(), q.z().toFloat(), q.w().toFloat()))
        // The body origin is the link's centre of mass, not the model's block corner.
        val c = GREAT_CHAIN_LINK.modelCentre
        poseStack.translate(-c.x(), -c.y(), -c.z())
        return true
    }

    /**
     * Packed light at a world point, as an entity there gets it: level light (world gas included), VS2 ship emitters
     * (VS2 ShipEntityLighting.apply), and ship gas (GasGlowDriver.withShipGlow). [minBlock] is a block-light floor.
     */
    internal fun linkLight(level: ClientLevel, x: Double, y: Double, z: Double, minBlock: Int): Int {
        cursor.set(Mth.floor(x), Mth.floor(y), Mth.floor(z))
        val block = maxOf(level.getBrightness(LightLayer.BLOCK, cursor), minBlock)
        var packed = LightTexture.pack(block, level.getBrightness(LightLayer.SKY, cursor))
        if (VSGameConfig.CLIENT.isShipToWorldLightingEnabled()) {
            val shipAxes = ValkyrienCommonMixinConfigPlugin.getVSRenderer() == VSRenderer.SODIUM
            packed = ShipEntityLighting.withBlockLight(packed, VsDynamicLight.getShipEmitterList().sampleLight(x, y, z, shipAxes))
        }
        return GasGlowDriver.withShipGlow(packed, x, y, z)
    }
}
