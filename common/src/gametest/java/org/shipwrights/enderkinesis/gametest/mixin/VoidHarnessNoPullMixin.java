package org.shipwrights.enderkinesis.gametest.mixin;

import org.shipwrights.enderkinesis.blockentity.VoidHarnessBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.core.api.ships.PhysShip;
import org.valkyrienskies.core.api.world.PhysLevel;

/**
 * Game tests only: a plan's powered Void Harness pulls every ship near it, the test's Constriliar too, and pins it
 * there. The user's rule: in play the player sees this and fixes it.
 */
@Mixin(value = VoidHarnessBlockEntity.class, remap = false)
public abstract class VoidHarnessNoPullMixin {
    @Inject(method = "physTick", at = @At("HEAD"), cancellable = true)
    private void enderkinesis$noPull(PhysShip physShip, PhysLevel physLevel, CallbackInfo ci) {
        ci.cancel();
    }
}
