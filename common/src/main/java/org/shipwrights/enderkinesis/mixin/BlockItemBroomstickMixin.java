package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;
import org.shipwrights.enderkinesis.broomstick.BroomstickGuard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// setBlock alone would let one half of a bed or a door through. False makes place return FAIL: no item and no ride.
@Mixin(BlockItem.class)
public abstract class BlockItemBroomstickMixin {
    @WrapOperation(
        method = "place",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/world/item/BlockItem;placeBlock(Lnet/minecraft/world/item/context/BlockPlaceContext;Lnet/minecraft/world/level/block/state/BlockState;)Z"
        )
    )
    private boolean enderkinesis$keepBroomstickSize(BlockItem item, BlockPlaceContext context, BlockState state, Operation<Boolean> original) {
        return !BroomstickGuard.refusesPlacement(context.getLevel(), context.getClickedPos(), state) && original.call(item, context, state);
    }
}
