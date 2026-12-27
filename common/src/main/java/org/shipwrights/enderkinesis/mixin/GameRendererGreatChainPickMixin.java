package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.renderer.GameRenderer;
import org.shipwrights.enderkinesis.client.GreatChainPick;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** A Great Chain link in front of the vanilla crosshair hit becomes the hit, so no input reaches what is behind it. */
@Mixin(GameRenderer.class)
public abstract class GameRendererGreatChainPickMixin {

    @Inject(method = "pick", at = @At("TAIL"))
    private void enderkinesis$pickGreatChainLink(float partialTicks, CallbackInfo ci) {
        GreatChainPick.afterVanillaPick(partialTicks);
    }
}
