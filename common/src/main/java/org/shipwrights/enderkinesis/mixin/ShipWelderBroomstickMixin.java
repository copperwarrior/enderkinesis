package org.shipwrights.enderkinesis.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import org.shipwrights.enderkinesis.broomstick.BroomstickGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.valkyrienskies.core.api.ships.LoadedServerShip;
import org.valkyrienskies.mod.common.assembly.ShipWelder;

import java.util.UUID;

// The VS2 weld writes blocks to the chunk, past the setBlock guard.
@Mixin(value = ShipWelder.class, remap = false)
public abstract class ShipWelderBroomstickMixin {
    @Inject(method = "start", at = @At("HEAD"), cancellable = true)
    private void enderkinesis$refuseBroomstick(ServerLevel level, UUID player, LoadedServerShip target, BlockPos targetPos, Direction targetFace,
                                               LoadedServerShip source, BlockPos sourcePos, Direction sourceFace, CallbackInfoReturnable<String> cir) {
        // The last part of the lang key item.valkyrienskies.ship_welder.broomstick.
        if (BroomstickGuard.isBroomstickShip(target.getId()) || BroomstickGuard.isBroomstickShip(source.getId())) cir.setReturnValue("broomstick");
    }
}
