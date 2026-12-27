package org.shipwrights.enderkinesis.mixin;

import java.util.function.Predicate;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.projectile.Projectile;
import net.minecraft.world.entity.projectile.ProjectileUtil;
import net.minecraft.world.phys.HitResult;
import org.shipwrights.enderkinesis.broomstick.BroomstickReflect;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// Every vanilla projectile but the arrows finds its hit here, before any onHit override (LargeFireball, firework) acts.
@Mixin(ProjectileUtil.class)
public abstract class ProjectileUtilBroomstickReflectMixin {
    @Inject(method = "getHitResultOnMoveVector", at = @At("RETURN"), cancellable = true)
    private static void enderkinesis$reflectFromBroomstick(Entity entity, Predicate<Entity> filter, CallbackInfoReturnable<HitResult> cir) {
        if (entity instanceof Projectile projectile) {
            HitResult hit = cir.getReturnValue();
            if (BroomstickReflect.tryReflect(projectile, hit)) cir.setReturnValue(BroomstickReflect.miss(projectile, hit));
        }
    }
}
