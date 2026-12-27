package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.client.Camera
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.LevelRenderer
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.renderer.texture.OverlayTexture
import net.minecraft.resources.ResourceLocation
import net.minecraft.world.level.Level
import net.minecraft.world.phys.Vec3
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap
import org.joml.Quaternionf
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.CLUMP_ANCHOR_Y_PX
import org.shipwrights.enderkinesis.body.CLUMP_ROOT_Y_PX
import org.shipwrights.enderkinesis.body.CONCRETION
import org.shipwrights.enderkinesis.client.model.MundaneClumpModel
import org.shipwrights.enderkinesis.util.CrossFrameBlocks
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld
import kotlin.math.max

/** Draws the artist's [MundaneClumpModel] at each concretion body's pose, 16 model pixels to one block. */
@OptIn(GameTickOnly::class, VsBeta::class)
object MundaneConcretionRenderer {

    private val TEXTURE = ResourceLocation("enderkinesis", "textures/entity/mundane_clump.png")
    private const val ANCHOR_Y_BLOCKS = -(CLUMP_ROOT_Y_PX + CLUMP_ANCHOR_Y_PX) / 16f
    private val centreOfMass = CONCRETION.modelCentre

    // The layer geometry is fixed, so one bake serves for the whole session.
    private val model: MundaneClumpModel by lazy { MundaneClumpModel(Minecraft.getInstance().entityModels.bakeLayer(MundaneClumpModel.LAYER_LOCATION)) }
    private val renderType = RenderType.entityCutoutNoCull(TEXTURE)
    private const val MAX_DISTANCE_SQR = 96.0 * 96.0
    private const val LIGHT_MASK = 0xFFFF
    private const val SKY_SHIFT = 16
    private const val LIGHT_REFRESH_TICKS = 10L
    private const val TICK_SHIFT = 32
    private const val INT_MASK = 0xFFFFFFFFL
    private const val NO_LIGHT = Long.MIN_VALUE

    // Render thread only.
    private val centre = Vector3d()
    private val turn = Quaternionf()
    private val lightCache = Long2LongOpenHashMap().apply { defaultReturnValue(NO_LIGHT) }

    /** Client thread, which is the render thread: the cache must not outlive the client id set. */
    fun forgetLight(id: Long) {
        lightCache.remove(id)
    }

    fun clearLight() = lightCache.clear()

    /** Called from the Ga'Mylan cage hook, after the translucent pass; the hook flushes the buffers after. */
    fun render(poseStack: PoseStack, camera: Camera) {
        if (MundaneConcretionClient.ids.isEmpty()) return
        val mc = Minecraft.getInstance()
        val level = mc.level ?: return
        // The near list reaches past MAX_DISTANCE_SQR; the full id set grows with each explored area.
        val near = MundaneConcretionClient.near(level)
        val cam = camera.position
        for (id in near) {
            val body = level.shipObjectWorld.allBodies.getById(id) ?: continue
            val transform = body.renderTransform
            transform.toWorld.transformPosition(centre.set(0.0, 0.0, 0.0))
            val dx = centre.x - cam.x
            val dy = centre.y - cam.y
            val dz = centre.z - cam.z
            if (dx * dx + dy * dy + dz * dz > MAX_DISTANCE_SQR) continue
            val q = transform.rotation
            poseStack.pushPose()
            poseStack.translate(dx, dy, dz)
            poseStack.mulPose(turn.set(q.x().toFloat(), q.y().toFloat(), q.z().toFloat(), q.w().toFloat()))
            val scale = transform.scaling.x().toFloat()
            poseStack.scale(scale, scale, scale)
            // ModelPart already divides pixels by 16. The model is y-down, so flip x and y as vanilla entity renderers do,
            // then move the centre of mass (in the block frame) to the body origin.
            poseStack.scale(-1f, -1f, 1f)
            poseStack.translate(centreOfMass.x(), ANCHOR_Y_BLOCKS + centreOfMass.y(), -centreOfMass.z())
            model.render(poseStack, mc.renderBuffers().bufferSource().getBuffer(renderType), litLight(level, id), OverlayTexture.NO_OVERLAY)
            poseStack.popPose()
        }
    }

    // The lump sits in stone, so its own cells read light 0. Like a block, take the brightest see-through cell beside it,
    // in the world and in the shipyard of each ship there. The scan is bounded, so a lump keeps its light for a few ticks.
    private fun litLight(level: Level, id: Long): Int {
        val now = level.gameTime
        val cached = lightCache.get(id)
        if (cached != NO_LIGHT && now - (cached ushr TICK_SHIFT) in 0 until LIGHT_REFRESH_TICKS) return (cached and INT_MASK).toInt()
        var block = 0
        var sky = 0
        val reach = CONCRETION.boundingRadius + 1.0
        CrossFrameBlocks(level, Vec3(centre.x, centre.y, centre.z), reach).forEachWithin(reach) { pos, _ ->
            if (level.getBlockState(pos).isSolidRender(level, pos)) return@forEachWithin
            val packed = LevelRenderer.getLightColor(level, pos)
            block = max(block, packed and LIGHT_MASK)
            sky = max(sky, (packed shr SKY_SHIFT) and LIGHT_MASK)
        }
        val light = block or (sky shl SKY_SHIFT)
        lightCache.put(id, (now shl TICK_SHIFT) or light.toLong())
        return light
    }
}
