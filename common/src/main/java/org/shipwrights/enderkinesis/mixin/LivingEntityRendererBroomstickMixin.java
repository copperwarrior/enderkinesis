package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.model.EntityModel;
import net.minecraft.client.renderer.MultiBufferSource;
import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.client.renderer.entity.layers.RenderLayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import org.shipwrights.enderkinesis.client.BroomstickPose;
import org.shipwrights.enderkinesis.client.RiderHead;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Before the body yaw, so the broom's pitch and roll turn the rider in world axes about its hips.
@Mixin(LivingEntityRenderer.class)
public abstract class LivingEntityRendererBroomstickMixin {
    @Inject(method = "setupRotations", at = @At("HEAD"))
    private void enderkinesis$followBroomstick(LivingEntity entity, PoseStack poseStack, float ageInTicks, float rotationYaw,
                                               float partialTicks, CallbackInfo ci) {
        BroomstickPose.applyRiderTurn(entity, poseStack, partialTicks);
    }

    @WrapOperation(
        method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/model/EntityModel;setupAnim(Lnet/minecraft/world/entity/Entity;FFFFF)V")
    )
    private void enderkinesis$untiltHead(EntityModel<?> model, Entity rider, float limbSwing, float limbSwingAmount, float ageInTicks,
                                         float netHeadYaw, float headPitch, Operation<Void> original, LivingEntity entity, float entityYaw,
                                         float partialTicks, PoseStack poseStack, MultiBufferSource buffer, int packedLight) {
        RiderHead head = BroomstickPose.untiltHead(entity, partialTicks, netHeadYaw, headPitch);
        if (head == null) original.call(model, rider, limbSwing, limbSwingAmount, ageInTicks, netHeadYaw, headPitch);
        else original.call(model, rider, limbSwing, limbSwingAmount, ageInTicks, head.getNetYaw(), head.getPitch());
    }

    // Some layers pose a model of their own from these angles.
    @WrapOperation(
        method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/entity/layers/RenderLayer;render(Lcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;ILnet/minecraft/world/entity/Entity;FFFFFF)V")
    )
    private void enderkinesis$untiltLayerHead(RenderLayer<?, ?> layer, PoseStack poseStack, MultiBufferSource buffer, int packedLight,
                                              Entity rider, float limbSwing, float limbSwingAmount, float partialTicks, float ageInTicks,
                                              float netHeadYaw, float headPitch, Operation<Void> original) {
        RiderHead head = BroomstickPose.headOf(rider);
        if (head == null) original.call(layer, poseStack, buffer, packedLight, rider, limbSwing, limbSwingAmount, partialTicks, ageInTicks, netHeadYaw, headPitch);
        else original.call(layer, poseStack, buffer, packedLight, rider, limbSwing, limbSwingAmount, partialTicks, ageInTicks, head.getNetYaw(), head.getPitch());
    }

    @Inject(method = "render(Lnet/minecraft/world/entity/LivingEntity;FFLcom/mojang/blaze3d/vertex/PoseStack;Lnet/minecraft/client/renderer/MultiBufferSource;I)V", at = @At("RETURN"))
    private void enderkinesis$endRender(LivingEntity entity, float entityYaw, float partialTicks, PoseStack poseStack, MultiBufferSource buffer,
                                        int packedLight, CallbackInfo ci) {
        BroomstickPose.endRender();
    }
}
