package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.List;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.shipwrights.enderkinesis.broomstick.BroomstickGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
import org.valkyrienskies.mod.common.assembly.AssemblyException;
import org.valkyrienskies.mod.common.assembly.ShipAssembler;

// A broomstick never splits, and every VS2 assembly, split and fracture goes through these two.
// Mixin obeys only the last regex part, so a name= part before desc= has no effect.
@Mixin(value = ShipAssembler.class, remap = false)
public abstract class ShipAssemblerBroomstickMixin {
    @Inject(
        method = "desc=/Set;DZ\\)L.*AssembleContext;$/",
        at = @At("HEAD")
    )
    private static void enderkinesis$keepBroomstick(ServerLevel level, Set<BlockPos> blocks, double scale, boolean useBlacklist,
                                                    CallbackInfoReturnable<ShipAssembler.AssembleContext> cir) {
        if (BroomstickGuard.holdsAny(level, blocks)) throw new AssemblyException("Broomstick blocks cannot leave their ship");
    }

    @WrapMethod(method = "desc=/List;DZ\\)Ljava.util.List;$/")
    private static List<ShipAssembler.AssembleContext> enderkinesis$keepBroomstickBatch(
        ServerLevel level, List<Set<BlockPos>> blockSets, double scale, boolean useBlacklist,
        Operation<List<ShipAssembler.AssembleContext>> original
    ) {
        return original.call(level, BroomstickGuard.withoutBroomsticks(level, blockSets), scale, useBlacklist);
    }
}
