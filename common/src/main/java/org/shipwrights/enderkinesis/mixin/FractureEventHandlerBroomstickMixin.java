package org.shipwrights.enderkinesis.mixin;

import org.shipwrights.enderkinesis.broomstick.BroomstickGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.core.api.events.FractureEvent;
import org.valkyrienskies.mod.common.util.FractureEventHandler;

@Mixin(value = FractureEventHandler.class, remap = false)
public abstract class FractureEventHandlerBroomstickMixin {
    @Inject(method = "onFracture", at = @At("HEAD"), cancellable = true)
    private static void enderkinesis$keepBroomstickWhole(FractureEvent event, CallbackInfo ci) {
        if (BroomstickGuard.isBroomstickShip(event.getParentShipId())) ci.cancel();
    }
}
