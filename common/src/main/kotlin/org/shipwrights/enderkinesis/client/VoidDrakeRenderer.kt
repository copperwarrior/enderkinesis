package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.renderer.entity.EntityRendererProvider
import net.minecraft.client.renderer.entity.MobRenderer
import net.minecraft.client.renderer.entity.layers.EyesLayer
import net.minecraft.resources.ResourceLocation
import org.joml.Quaternionf
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.client.model.VoidDrakeModel
import org.shipwrights.enderkinesis.entity.VoidDrakeEntity

class VoidDrakeRenderer(ctx: EntityRendererProvider.Context) : MobRenderer<VoidDrakeEntity, VoidDrakeModel>(
    ctx,
    VoidDrakeModel(ctx.bakeLayer(VoidDrakeModel.LAYER_LOCATION)),
    SHADOW_RADIUS,
) {
    // Render thread scratch.
    private val partLight = VoidDrakePartLight()

    init {
        // Return value ignored: addLayer returns a boolean that is always true.
        addLayer(EmissiveLayer(this))
        model.partLight = partLight
    }

    override fun render(
        entity: VoidDrakeEntity, entityYaw: Float, partialTicks: Float, poseStack: PoseStack,
        buffer: MultiBufferSource, packedLight: Int,
    ) {
        partLight.begin(entity, partialTicks, poseStack.last().pose(), packedLight)
        super.render(entity, entityYaw, partialTicks, poseStack, buffer, packedLight)
        partLight.end()
    }

    override fun getTextureLocation(entity: VoidDrakeEntity): ResourceLocation = SKIN

    /** After the body yaw, the flight turn about the body's middle: yaw and pitch along the flight, no roll. */
    override fun setupRotations(
        entity: VoidDrakeEntity, poseStack: PoseStack, ageInTicks: Float, rotationYaw: Float, partialTicks: Float,
    ) {
        super.setupRotations(entity, poseStack, ageInTicks, rotationYaw, partialTicks)
        if (entity.deathTime > 0) return
        entity.flightTurn(partialTicks, turn)
        if (Math.abs(turn.w) >= LEVEL_W) return
        val pivot = entity.bbHeight * HALF
        poseStack.translate(0f, pivot, 0f)
        poseStack.mulPose(turn)
        poseStack.translate(0f, -pivot, 0f)
    }

    // Render thread scratch.
    private val turn = Quaternionf()

    private class EmissiveLayer(renderer: VoidDrakeRenderer) : EyesLayer<VoidDrakeEntity, VoidDrakeModel>(renderer) {
        override fun renderType(): RenderType = EMISSIVE
    }

    companion object {
        private const val SHADOW_RADIUS = 0.6f
        private const val HALF = 0.5f
        /** A turn this close to none is skipped. */
        private const val LEVEL_W = 1f - 1.0e-6f
        private val SKIN: ResourceLocation = EnderkinesisMod.id("textures/entity/${VoidDrakeEntity.ID_PATH}.png")
        private val EMISSIVE: RenderType =
            RenderType.eyes(EnderkinesisMod.id("textures/entity/${VoidDrakeEntity.ID_PATH}_emissive.png"))
    }
}
