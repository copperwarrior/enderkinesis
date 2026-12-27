package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import org.shipwrights.enderkinesis.client.BroomstickFreeLook;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// The game calls turnPlayer each frame, also with a screen open and with no focus.
@Mixin(MouseHandler.class)
public abstract class MouseHandlerBroomstickMixin {
    @Shadow @Final private Minecraft minecraft;

    @Inject(method = "turnPlayer", at = @At("HEAD"))
    private void enderkinesis$holdFlightView(CallbackInfo ci) {
        BroomstickFreeLook.beforeMouseTurn(minecraft);
    }

    @Inject(method = "turnPlayer", at = @At("TAIL"))
    private void enderkinesis$returnToFlightView(CallbackInfo ci) {
        BroomstickFreeLook.afterMouseTurn(minecraft);
    }
}
