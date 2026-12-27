package org.shipwrights.enderkinesis.mixin;

import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.ClipContext;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import org.shipwrights.enderkinesis.body.GreatChainOcclusion;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/** Buckets, boats and other items that cast their own use ray stop at a Great Chain link, on both sides. */
@Mixin(Item.class)
public abstract class ItemGreatChainPovMixin {

    @Inject(method = "getPlayerPOVHitResult", at = @At("RETURN"), cancellable = true)
    private static void enderkinesis$stopAtGreatChainLink(Level level, Player player, ClipContext.Fluid fluid,
                                                          CallbackInfoReturnable<BlockHitResult> cir) {
        BlockHitResult blocked = GreatChainOcclusion.blockedUse(level, player, cir.getReturnValue());
        if (blocked != null) cir.setReturnValue(blocked);
    }
}
