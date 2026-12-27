package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.ContainerOpenersCounter;
import net.minecraft.world.level.block.state.BlockState;
import org.shipwrights.enderkinesis.construction.ClawhodLids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The recheck counts only players with the menu open; Clawhod hands taking from the container count too. */
@Mixin(ContainerOpenersCounter.class)
public abstract class ContainerOpenersCounterClawhodMixin {

    // At the call, not in getOpenCount: reach-entity-attributes (Fabric) redirects the call, so getOpenCount never runs.
    @ModifyExpressionValue(
        method = "recheckOpeners",
        at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/block/entity/ContainerOpenersCounter;getOpenCount(Lnet/minecraft/world/level/Level;Lnet/minecraft/core/BlockPos;)I")
    )
    private int enderkinesis$countClawhodHands(int original, Level level, BlockPos pos, BlockState state) {
        return original + ClawhodLids.clawhodHandsAt(level, pos);
    }
}
