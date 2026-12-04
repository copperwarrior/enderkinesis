package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.InteractionHand;
import org.shipwrights.enderkinesis.client.MundaneConcretionClient;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Mines a Mundane Stone concretion body under the crosshair, as the Ga'Mylan cage attack mixins do. */
@Mixin(Minecraft.class)
public abstract class MinecraftMineConcretionMixin {

    @Inject(method = "startAttack", at = @At("HEAD"), cancellable = true)
    private void enderkinesis$startMiningConcretion(CallbackInfoReturnable<Boolean> cir) {
        if (enderkinesis$mineConcretion()) cir.setReturnValue(false);
    }

    @Inject(method = "continueAttack", at = @At("HEAD"), cancellable = true)
    private void enderkinesis$continueMiningConcretion(boolean pressed, CallbackInfo ci) {
        if (!pressed || !enderkinesis$mineConcretion()) return;
        // Progress on the block behind the concretion must not go on.
        ((Minecraft) (Object) this).gameMode.stopDestroyBlock();
        ci.cancel();
    }

    private boolean enderkinesis$mineConcretion() {
        Minecraft self = (Minecraft) (Object) this;
        LocalPlayer player = self.player;
        if (player == null || self.level == null || self.gameMode == null) return false;
        if (!MundaneConcretionClient.tryMine(player.getEyePosition(1.0f), player.getLookAngle(), self.hitResult)) return false;
        player.swing(InteractionHand.MAIN_HAND);
        return true;
    }
}
