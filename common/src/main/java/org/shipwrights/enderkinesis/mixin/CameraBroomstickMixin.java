package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.Camera;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.Vec3;
import org.joml.Vector3d;
import org.shipwrights.enderkinesis.client.BroomstickPose;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// The rider's position moves once a tick; the broom moves and tilts each frame, so the eye follows the drawn head.
@Mixin(Camera.class)
public abstract class CameraBroomstickMixin {
    @Unique private final Vector3d enderkinesis$shift = new Vector3d();

    @Shadow public abstract Vec3 getPosition();

    @Shadow protected abstract void setPosition(double x, double y, double z);

    @Inject(method = "setup", at = @At("TAIL"))
    private void enderkinesis$followBroomstick(BlockGetter level, Entity entity, boolean detached, boolean mirrored, float partialTick,
                                               CallbackInfo ci) {
        Vec3 at = getPosition();
        if (!BroomstickPose.moveCamera(entity, partialTick, !detached, enderkinesis$shift.set(at.x, at.y, at.z))) return;
        setPosition(enderkinesis$shift.x, enderkinesis$shift.y, enderkinesis$shift.z);
    }
}
