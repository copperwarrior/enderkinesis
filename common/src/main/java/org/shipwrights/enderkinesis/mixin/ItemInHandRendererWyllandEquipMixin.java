package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.ItemInHandRenderer;
import net.minecraft.world.item.ItemStack;
import org.shipwrights.enderkinesis.item.WyllandTomeItem;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// Each durability tick syncs a new ItemStack, and tick() reads a new stack as a re-equip, so the held tome dips.
@Mixin(ItemInHandRenderer.class)
public abstract class ItemInHandRendererWyllandEquipMixin {

    @Shadow
    private ItemStack mainHandItem;

    @Shadow
    private ItemStack offHandItem;

    @Inject(method = "tick", at = @At("HEAD"))
    private void enderkinesis$keepWyllandTomeEquipped(CallbackInfo ci) {
        LocalPlayer player = Minecraft.getInstance().player;
        if (player == null) return;
        ItemStack main = player.getMainHandItem();
        if (sameTome(mainHandItem, main)) mainHandItem = main;
        ItemStack off = player.getOffhandItem();
        if (sameTome(offHandItem, off)) offHandItem = off;
    }

    private static boolean sameTome(ItemStack held, ItemStack current) {
        return current.getItem() instanceof WyllandTomeItem && held.getItem() == current.getItem();
    }
}
