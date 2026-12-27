package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import org.shipwrights.enderkinesis.body.GreatChainStep;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** An entity that stands on a Great Chain link over air steps and lands on a chain block, for sounds and particles. */
@Mixin(Entity.class)
public abstract class EntityGreatChainStepMixin {

    // Both reads in move (fall check and step sound) use the block under the feet.
    @WrapOperation(method = "move", at = @At(value = "INVOKE",
        target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState enderkinesis$greatChainUnderfoot(Level level, BlockPos pos, Operation<BlockState> original) {
        return GreatChainStep.underfoot((Entity) (Object) this, original.call(level, pos));
    }
}
