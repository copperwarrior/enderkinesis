package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.resources.sounds.SoundInstance;
import net.minecraft.client.sounds.SoundEngine;
import org.shipwrights.enderkinesis.client.YgannMadnessMomentsKt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Ducks ambient sounds in the Ygann Madness lost-time gap. Start, tick and category updates all read this. */
@Mixin(SoundEngine.class)
public abstract class SoundEngineYgannMadnessMixin {
    @Inject(
        method = "calculateVolume(Lnet/minecraft/client/resources/sounds/SoundInstance;)F",
        at = @At("RETURN"),
        cancellable = true
    )
    private void enderkinesis$ygannMadnessDuck(SoundInstance sound, CallbackInfoReturnable<Float> cir) {
        cir.setReturnValue(YgannMadnessMomentsKt.duckVolume(sound, cir.getReturnValueF()));
    }
}
