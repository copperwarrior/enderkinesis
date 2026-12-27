package org.shipwrights.enderkinesis.mixin;

import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ClickType;
import net.minecraft.world.inventory.MerchantContainer;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.trading.MerchantOffer;
import org.shipwrights.enderkinesis.entity.NameEaterTradesKt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// MerchantMenu does not override clicked, so the target is the base class.
@Mixin(AbstractContainerMenu.class)
public abstract class AbstractContainerMenuNameRestoreMixin {

    private static final int RESULT_SLOT = 2;

    // A name buy-back gives no tag (NameEaterMenu.clicked); the client must not predict the tag onto its cursor.
    @Inject(method = "clicked", at = @At("HEAD"), cancellable = true)
    private void enderkinesis$noRestorePrediction(int slotId, int button, ClickType clickType, Player player, CallbackInfo ci) {
        if (slotId != RESULT_SLOT || !player.level().isClientSide) return;
        if (!((Object) this instanceof MerchantMenu menu)) return;
        if (!(menu.getSlot(RESULT_SLOT).container instanceof MerchantContainer trade)) return;
        MerchantOffer offer = trade.getActiveOffer();
        if (offer != null && NameEaterTradesKt.isNameRestore(offer)) ci.cancel();
    }
}
