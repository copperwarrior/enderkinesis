package org.shipwrights.enderkinesis.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.shipwrights.enderkinesis.broomstick.BroomstickGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

// The chunk, not Level.setBlock: VS2 and some mods write to the chunk directly.
@Mixin(LevelChunk.class)
public abstract class LevelChunkBroomstickMixin {
    @Inject(method = "setBlockState", at = @At("RETURN"))
    private void enderkinesis$checkBroomstickEnds(BlockPos pos, BlockState state, boolean isMoving, CallbackInfoReturnable<BlockState> cir) {
        if (cir.getReturnValue() != null) BroomstickGuard.onBlockChanged(((LevelChunk) (Object) this).getLevel(), pos);
    }
}
