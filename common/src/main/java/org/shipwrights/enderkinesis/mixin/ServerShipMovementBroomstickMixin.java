package org.shipwrights.enderkinesis.mixin;

import net.minecraft.server.level.ServerPlayer;
import org.shipwrights.enderkinesis.broomstick.BroomstickRelease;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.valkyrienskies.mod.common.networking.PacketPlayerShipMotion;
import org.valkyrienskies.mod.common.networking.ServerShipMovement;

// A position sent relative to a broomstick before it jumped would land the player where the broomstick went.
@Mixin(value = ServerShipMovement.class, remap = false)
public abstract class ServerShipMovementBroomstickMixin {
    @Inject(method = "handle", at = @At("HEAD"), cancellable = true)
    private void enderkinesis$dropReleasedBroomstickMotion(ServerPlayer player, PacketPlayerShipMotion packet, CallbackInfo ci) {
        if (BroomstickRelease.isHeldFor(player, packet.getShipID())) ci.cancel();
    }
}
