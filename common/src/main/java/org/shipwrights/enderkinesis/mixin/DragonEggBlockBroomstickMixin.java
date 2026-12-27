package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.DragonEggBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import org.shipwrights.enderkinesis.broomstick.BroomstickGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// The egg leaves its place even when its new place refuses it, so it must not choose a place out of bounds.
@Mixin(DragonEggBlock.class)
public abstract class DragonEggBlockBroomstickMixin {
    @WrapOperation(
        method = "teleport",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/border/WorldBorder;isWithinBounds(Lnet/minecraft/core/BlockPos;)Z")
    )
    private boolean enderkinesis$keepBroomstickSize(WorldBorder border, BlockPos to, Operation<Boolean> original, BlockState state, Level level, BlockPos from) {
        return original.call(border, to) && !BroomstickGuard.refuses(level, to);
    }
}
