package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import org.shipwrights.enderkinesis.client.BodyMiningClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Mines the mineable VS body that the crosshair pick put in {@code hitResult}, through {@link BodyMiningClient}. */
@Mixin(Minecraft.class)
public abstract class MinecraftMineBodyMixin {

    @Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
    private void enderkinesis$startMiningBody(CallbackInfoReturnable<Boolean> cir) {
        if (enderkinesis$mineBody(true)) cir.setReturnValue(false);
    }

    @Inject(method = "continueAttack", at = @At("HEAD"), cancellable = true)
    private void enderkinesis$continueMiningBody(boolean pressed, CallbackInfo ci) {
        if (!pressed) {
            BodyMiningClient.release();
            return;
        }
        if (!enderkinesis$mineBody(false)) return;
        // Progress on the block behind the body must not go on.
        ((Minecraft) (Object) this).gameMode.stopDestroyBlock();
        ci.cancel();
    }

    private boolean enderkinesis$mineBody(boolean start) {
        Minecraft self = (Minecraft) (Object) this;
        LocalPlayer player = self.player;
        if (player == null || self.level == null || self.gameMode == null) return false;
        if (!BodyMiningClient.tryMine(self.hitResult, start)) return false;
        player.swing(InteractionHand.MAIN_HAND);
        return true;
    }
}
