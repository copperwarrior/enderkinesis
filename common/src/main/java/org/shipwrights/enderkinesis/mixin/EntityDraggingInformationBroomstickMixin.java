package org.shipwrights.enderkinesis.mixin;

import org.shipwrights.enderkinesis.broomstick.BroomstickRelease;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.valkyrienskies.mod.common.util.EntityDraggingInformation;

// Every VS2 path that makes an entity stand on a ship sets this, on the server and on the client.
@Mixin(value = EntityDraggingInformation.class, remap = false)
public abstract class EntityDraggingInformationBroomstickMixin {
    @ModifyVariable(method = "setLastShipStoodOn", at = @At("HEAD"), argsOnly = true)
    private Long enderkinesis$notOnReleasedBroomstick(Long value) {
        return BroomstickRelease.filterStoodOn(value);
    }
}
