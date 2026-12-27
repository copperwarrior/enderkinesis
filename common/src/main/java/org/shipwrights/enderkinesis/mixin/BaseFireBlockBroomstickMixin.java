package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BaseFireBlock;
import org.shipwrights.enderkinesis.broomstick.BroomstickGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// Flint and steel and fire charges are used up without a look at the setBlock result.
@Mixin(BaseFireBlock.class)
public abstract class BaseFireBlockBroomstickMixin {
    @ModifyReturnValue(method = "canBePlacedAt", at = @At("RETURN"))
    private static boolean enderkinesis$keepBroomstickSize(boolean original, Level level, BlockPos pos, Direction direction) {
        return original && !BroomstickGuard.refuses(level, pos);
    }
}
