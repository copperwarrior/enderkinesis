package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import java.util.Set;
import kotlin.Unit;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import org.shipwrights.enderkinesis.spell.RuneTriggers;
import org.spongepowered.asm.mixin.Mixin;
import org.valkyrienskies.mod.common.assembly.ShipAssembler;

// VS2 updates the shapes of moved blocks after its paste event, when ShipMoves counts the move as over.
@Mixin(value = ShipAssembler.class, remap = false)
public abstract class ShipAssemblerRuneMixin {
    @WrapMethod(method = "settleMovedBlocks")
    private void enderkinesis$keepRunes(ServerLevel level, Set<BlockPos> sources, BlockPos offset, boolean drop, Operation<Void> original) {
        RuneTriggers.INSTANCE.suppressMoves(level, () -> {
            original.call(level, sources, offset, drop);
            return Unit.INSTANCE;
        });
    }
}
