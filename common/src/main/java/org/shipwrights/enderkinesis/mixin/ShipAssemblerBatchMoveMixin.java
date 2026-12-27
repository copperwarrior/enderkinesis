package org.shipwrights.enderkinesis.mixin;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.shipwrights.enderkinesis.util.ShipMoves;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.valkyrienskies.mod.common.assembly.ShipAssembler;

import java.util.List;
import java.util.Set;

// The fast path of batchAssembleToShips (8 blocks or fewer, Krunch fractures) sends no paste event.
// Desc only: see ShipAssemblerBroomstickMixin.
@Mixin(value = ShipAssembler.class, remap = false)
public abstract class ShipAssemblerBatchMoveMixin {

    @Inject(
        method = "desc=/List;DZ\\)Ljava.util.List;$/",
        at = @At("RETURN")
    )
    private static void enderkinesis$followBatch(ServerLevel level, List<Set<BlockPos>> blockSets, double scale, boolean useBlacklist,
                                                 CallbackInfoReturnable<List<ShipAssembler.AssembleContext>> cir) {
        ShipMoves.onBatchAssembled(level, cir.getReturnValue());
    }
}
