package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.entity.projectile.AbstractArrow;
import net.minecraft.world.phys.HitResult;
import org.shipwrights.enderkinesis.broomstick.BroomstickReflect;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// Arrows find their hit with their own clip, not ProjectileUtil.getHitResultOnMoveVector, so their tick call is wrapped.
@Mixin(AbstractArrow.class)
public abstract class AbstractArrowBroomstickReflectMixin {
    @WrapOperation(
        method = "tick",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/entity/projectile/AbstractArrow;onHit(Lnet/minecraft/world/phys/HitResult;)V")
    )
    private void enderkinesis$reflectFromBroomstick(AbstractArrow projectile, HitResult hit, Operation<Void> original) {
        if (!BroomstickReflect.tryReflect(projectile, hit)) original.call(projectile, hit);
    }
}
