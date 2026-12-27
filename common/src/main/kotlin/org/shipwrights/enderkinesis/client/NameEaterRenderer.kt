package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.math.Axis
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.renderer.entity.EntityRendererProvider
import net.minecraft.client.renderer.entity.LivingEntityRenderer
import net.minecraft.client.renderer.entity.MobRenderer
import net.minecraft.client.renderer.entity.RenderLayerParent
import net.minecraft.client.renderer.entity.layers.RenderLayer
import net.minecraft.resources.ResourceLocation
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.client.model.NameEaterModel
import org.shipwrights.enderkinesis.entity.NameEaterEntity

class NameEaterRenderer(ctx: EntityRendererProvider.Context) : MobRenderer<NameEaterEntity, NameEaterModel>(
    ctx,
    NameEaterModel(ctx.bakeLayer(NameEaterModel.LAYER_LOCATION)),
    SHADOW_RADIUS,
) {
    init {
        // Return values ignored: addLayer returns a boolean that is always true.
        addLayer(PartTextureLayer(this, SPYGLASS, NameEaterModel::renderSpyglass))
        addLayer(PartTextureLayer(this, TONGUE, NameEaterModel::renderTongue))
    }

    override fun getTextureLocation(entity: NameEaterEntity): ResourceLocation = SKIN

    // On a chain the whole body pitches along it about the feet. Forward is local -Z here, so +X turns the nose up.
    override fun setupRotations(
        entity: NameEaterEntity, poseStack: PoseStack, ageInTicks: Float, rotationYaw: Float, partialTicks: Float,
    ) {
        super.setupRotations(entity, poseStack, ageInTicks, rotationYaw, partialTicks)
        val pitch = entity.chainBodyPitch(partialTicks)
        if (pitch != 0f) poseStack.mulPose(Axis.XP.rotation(pitch))
    }

    /** Draws a part that has its own texture; only while an action clip plays, as idle and walk hide those parts. */
    private class PartTextureLayer(
        parent: RenderLayerParent<NameEaterEntity, NameEaterModel>,
        texture: ResourceLocation,
        private val draw: NameEaterModel.(PoseStack, VertexConsumer, Int, Int) -> Unit,
    ) : RenderLayer<NameEaterEntity, NameEaterModel>(parent) {
        private val renderType = RenderType.entityCutoutNoCull(texture)

        override fun render(
            poseStack: PoseStack, buffer: MultiBufferSource, packedLight: Int, entity: NameEaterEntity,
            limbSwing: Float, limbSwingAmount: Float, partialTick: Float, ageInTicks: Float, netHeadYaw: Float, headPitch: Float,
        ) {
            if (entity.actionWeight(ageInTicks) <= 0f) return
            parentModel.draw(poseStack, buffer.getBuffer(renderType), packedLight, LivingEntityRenderer.getOverlayCoords(entity, 0f))
        }
    }

    private companion object {
        const val SHADOW_RADIUS = 0.45f
        val SKIN: ResourceLocation = EnderkinesisMod.id("textures/entity/${NameEaterEntity.ID_PATH}.png")
        val SPYGLASS: ResourceLocation = EnderkinesisMod.id("textures/entity/${NameEaterEntity.ID_PATH}_spyglass.png")
        val TONGUE: ResourceLocation = EnderkinesisMod.id("textures/entity/${NameEaterEntity.ID_PATH}_tongue.png")
    }
}
