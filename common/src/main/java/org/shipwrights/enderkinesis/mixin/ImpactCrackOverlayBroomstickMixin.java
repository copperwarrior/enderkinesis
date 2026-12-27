package org.shipwrights.enderkinesis.mixin;

import org.shipwrights.enderkinesis.broomstick.BroomstickGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.valkyrienskies.core.api.events.BlockCrackEvent;
import org.valkyrienskies.mod.common.util.ImpactCrackOverlay;

@Mixin(value = ImpactCrackOverlay.class, remap = false)
public abstract class ImpactCrackOverlayBroomstickMixin {
    @ModifyVariable(method = "update", at = @At("HEAD"), argsOnly = true)
    private BlockCrackEvent enderkinesis$noBroomstickCracks(BlockCrackEvent event) {
        return BroomstickGuard.withoutBroomstickCracks(event);
    }
}
