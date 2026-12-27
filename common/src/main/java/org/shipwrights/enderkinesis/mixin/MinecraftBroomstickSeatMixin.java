package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.jetbrains.annotations.Nullable;
import org.shipwrights.enderkinesis.broomstick.BroomstickSeat;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Priority over VS2's default 1000: a later TAIL injector runs after VS2's postTick, which moves the client's ships.
@Mixin(value = Minecraft.class, priority = 2000)
public abstract class MinecraftBroomstickSeatMixin {
    @Shadow
    @Nullable
    public ClientLevel level;

    @Inject(method = "tick", at = @At("TAIL"))
    private void enderkinesis$seatsFollowShips(CallbackInfo ci) {
        BroomstickSeat.afterClientTick(this.level);
    }
}
