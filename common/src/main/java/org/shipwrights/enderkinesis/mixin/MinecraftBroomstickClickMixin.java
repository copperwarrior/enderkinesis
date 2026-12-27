package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.Minecraft;
import org.shipwrights.enderkinesis.client.BroomstickClickClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// handleKeybinds calls startUseItem first for each press, then for the 4-tick repeats of a held key.
@Mixin(Minecraft.class)
public abstract class MinecraftBroomstickClickMixin {
    @Unique private boolean enderkinesis$heldRepeat;
    @Unique private boolean enderkinesis$pressSpent;

    @Inject(method = "handleKeybinds", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;startUseItem()V", ordinal = 0))
    private void enderkinesis$usePress(CallbackInfo ci) {
        enderkinesis$heldRepeat = false;
        enderkinesis$pressSpent = false;
    }

    @Inject(method = "handleKeybinds", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/Minecraft;startUseItem()V", ordinal = 1))
    private void enderkinesis$useRepeat(CallbackInfo ci) {
        enderkinesis$heldRepeat = true;
    }

    // Else the key, still held, puts a picked-up broomstick down again or uses what the new rider looks at.
    @Inject(method = "startUseItem", at = @At("HEAD"), cancellable = true)
    private void enderkinesis$noRepeatAfterRide(CallbackInfo ci) {
        if (enderkinesis$heldRepeat && enderkinesis$pressSpent) ci.cancel();
    }

    // Every used click returns inside the loop, so the last return means that both hands passed. A repeat never rides:
    // the key can still be held from a meal or from the last block of a stack.
    @Inject(method = "startUseItem", at = @At("TAIL"))
    private void enderkinesis$rideLast(CallbackInfo ci) {
        if (!enderkinesis$heldRepeat) enderkinesis$pressSpent = BroomstickClickClient.onClickPassed((Minecraft) (Object) this);
    }
}
