package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.shipwrights.enderkinesis.body.GreatChainStep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** A fall onto a Great Chain link over air plays the chain fall sound. */
@Mixin(LivingEntity.class)
public abstract class LivingEntityGreatChainFallMixin {

    @WrapOperation(method = "playBlockFallSound", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState enderkinesis$greatChainFallSound(Level level, BlockPos pos, Operation<BlockState> original) {
        return GreatChainStep.underfoot((Entity) (Object) this, original.call(level, pos));
    }
}
