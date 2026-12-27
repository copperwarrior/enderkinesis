package org.shipwrights.enderkinesis.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.shipwrights.enderkinesis.block.EnderLinkageBlock;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.valkyrienskies.mod.common.assembly.ShipAssembler;
import org.valkyrienskies.mod.common.assembly.ShipAssembler.AssembleContext;

import java.util.List;
import java.util.Set;

// A linkage that a ship takes with it must fall apart: the copy keeps the unstable state, and onPlace starts the first tick.
// Desc only: see ShipAssemblerBroomstickMixin.
@Mixin(value = ShipAssembler.class, remap = false)
public abstract class ShipAssemblerEnderLinkageDisintegrateMixin {

    @Inject(
        method = "desc=/Set;DZ\\)L.*AssembleContext;$/",
        at = @At("HEAD")
    )
    private static void enderkinesis$markLinkagesUnstable(
            ServerLevel level, Set<BlockPos> blocks, double scale, boolean useBlacklist,
            CallbackInfoReturnable<AssembleContext> cir) {
        for (BlockPos pos : blocks) {
            EnderLinkageBlock.markUnstable(level, pos);
        }
    }

    // A batch (a fracture) does not call assembleToShipFull.
    @Inject(
        method = "desc=/List;DZ\\)Ljava.util.List;$/",
        at = @At("HEAD")
    )
    private static void enderkinesis$markLinkagesUnstableBatch(
            ServerLevel level, List<Set<BlockPos>> blockSets, double scale, boolean useBlacklist,
            CallbackInfoReturnable<List<AssembleContext>> cir) {
        for (Set<BlockPos> blocks : blockSets) {
            for (BlockPos pos : blocks) EnderLinkageBlock.markUnstable(level, pos);
        }
    }
}
