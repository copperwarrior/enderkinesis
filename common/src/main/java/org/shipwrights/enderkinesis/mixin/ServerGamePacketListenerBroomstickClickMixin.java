package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ServerPlayerGameMode;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import org.shipwrights.enderkinesis.broomstick.BroomstickClicks;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

// At the call sites, so a result that a loader event sets at the head of useItemOn or useItem is seen too.
@Mixin(ServerGamePacketListenerImpl.class)
public abstract class ServerGamePacketListenerBroomstickClickMixin {
    @WrapOperation(
        method = "handleUseItemOn",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayerGameMode;useItemOn(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;Lnet/minecraft/world/phys/BlockHitResult;)Lnet/minecraft/world/InteractionResult;"
        )
    )
    private InteractionResult enderkinesis$noteUseOn(
        ServerPlayerGameMode mode, ServerPlayer player, Level level, ItemStack stack, InteractionHand hand, BlockHitResult hit,
        Operation<InteractionResult> original
    ) {
        InteractionResult result = original.call(mode, player, level, stack, hand, hit);
        BroomstickClicks.onUseItemOn(player, hand, hit.getBlockPos(), result);
        return result;
    }

    @WrapOperation(
        method = "handleUseItem",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayerGameMode;useItem(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/world/level/Level;Lnet/minecraft/world/item/ItemStack;Lnet/minecraft/world/InteractionHand;)Lnet/minecraft/world/InteractionResult;"
        )
    )
    private InteractionResult enderkinesis$noteUse(
        ServerPlayerGameMode mode, ServerPlayer player, Level level, ItemStack stack, InteractionHand hand, Operation<InteractionResult> original
    ) {
        InteractionResult result = original.call(mode, player, level, stack, hand);
        BroomstickClicks.onUseItem(player, result);
        return result;
    }
}
