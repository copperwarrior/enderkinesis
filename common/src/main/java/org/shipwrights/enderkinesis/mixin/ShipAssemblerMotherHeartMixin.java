package org.shipwrights.enderkinesis.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.shipwrights.enderkinesis.block.HeartOfTheWildBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.valkyrienskies.mod.common.assembly.ShipAssembler;

import java.util.Set;

// Every VS2 assembly except a batch goes through this overload. A batch takes blocks of a ship, where no Mother Heart can be.
// Desc only: see ShipAssemblerBroomstickMixin.
@Mixin(value = ShipAssembler.class, remap = false)
public abstract class ShipAssemblerMotherHeartMixin {

    @ModifyVariable(
        method = "desc=/Set;DZ\\)L.*AssembleContext;$/",
        at = @At("HEAD"), argsOnly = true
    )
    private static Set<BlockPos> enderkinesis$leaveMotherHeart(Set<BlockPos> blocks, ServerLevel level) {
        return HeartOfTheWildBlock.withoutMotherHeart(level, blocks);
    }
}
