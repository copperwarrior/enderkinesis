package org.shipwrights.enderkinesis.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.shipwrights.enderkinesis.item.DensityManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.valkyrienskies.mod.common.assembly.ShipAssembler;

import java.util.List;
import java.util.Set;

// VS2 sends no event between the placed blocks and the first physics frame of the new ship.
// Desc only: see ShipAssemblerBroomstickMixin.
@Mixin(value = ShipAssembler.class, remap = false)
public abstract class ShipAssemblerDensityMixin {

    @Inject(
        method = "desc=/Set;DZ\\)L.*AssembleContext;$/",
        at = @At("RETURN")
    )
    private static void enderkinesis$shareDensity(ServerLevel level, Set<BlockPos> blocks, double scale, boolean useBlacklist,
                                                  CallbackInfoReturnable<ShipAssembler.AssembleContext> cir) {
        DensityManager.onAssembled(level, cir.getReturnValue());
    }

    @Inject(
        method = "desc=/List;DZ\\)Ljava.util.List;$/",
        at = @At("RETURN")
    )
    private static void enderkinesis$shareDensityBatch(ServerLevel level, List<Set<BlockPos>> blockSets, double scale, boolean useBlacklist,
                                                       CallbackInfoReturnable<List<ShipAssembler.AssembleContext>> cir) {
        for (ShipAssembler.AssembleContext ctx : cir.getReturnValue()) DensityManager.onAssembled(level, ctx);
    }
}
