package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.renderer.entity.LivingEntityRenderer;
import net.minecraft.world.entity.LivingEntity;
import org.shipwrights.enderkinesis.client.EatenNamesClientKt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LivingEntityRenderer.class)
public abstract class LivingEntityRendererNameEatenMixin {

    @Inject(method = "shouldShowName(Lnet/minecraft/world/entity/LivingEntity;)Z", at = @At("HEAD"), cancellable = true)
    private void enderkinesis$hideEatenName(LivingEntity entity, CallbackInfoReturnable<Boolean> cir) {
        if (EatenNamesClientKt.isNameEatenOnClient(entity)) cir.setReturnValue(false);
    }
}
