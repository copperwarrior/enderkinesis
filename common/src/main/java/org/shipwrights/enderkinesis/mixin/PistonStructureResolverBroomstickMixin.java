package org.shipwrights.enderkinesis.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.piston.PistonStructureResolver;
import org.shipwrights.enderkinesis.broomstick.BroomstickGuard;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

// Both the extend check and moveBlocks resolve first, so a refused push never starts.
@Mixin(PistonStructureResolver.class)
public abstract class PistonStructureResolverBroomstickMixin {
    @Shadow @Final private Level level;
    @Shadow @Final private boolean extending;
    @Shadow @Final private BlockPos startPos;
    @Shadow @Final private Direction pushDirection;
    @Shadow @Final private List<BlockPos> toPush;

    @Inject(method = "resolve", at = @At("RETURN"), cancellable = true)
    private void enderkinesis$keepBroomstickSize(CallbackInfoReturnable<Boolean> cir) {
        // The head of an extending piston goes to startPos.
        if (cir.getReturnValueZ() && BroomstickGuard.refusesPush(level, extending ? startPos : null, toPush, pushDirection)) cir.setReturnValue(false);
    }
}
