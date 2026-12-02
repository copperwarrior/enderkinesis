package org.shipwrights.enderkinesis.gametest.mixin;

import net.minecraft.gametest.framework.GameTestServer;
import org.shipwrights.enderkinesis.gametest.SparkRunProfile;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.function.BooleanSupplier;

/**
 * Save before halt: spark's SERVER_STOPPING handler drops an unsaved profile, and onServerExit calls System.exit.
 */
@Mixin(GameTestServer.class)
public abstract class GameTestServerSparkProfileMixin {
    @Inject(method = "initServer", at = @At("RETURN"))
    private void enderkinesis$startSparkProfile(CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ()) SparkRunProfile.startSparkProfile((GameTestServer) (Object) this);
    }

    @Inject(
        method = "tickServer",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/gametest/framework/GameTestServer;halt(Z)V")
    )
    private void enderkinesis$saveSparkProfile(BooleanSupplier hasTimeLeft, CallbackInfo ci) {
        SparkRunProfile.stopSparkProfile((GameTestServer) (Object) this, true);
    }
}
