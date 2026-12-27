package org.shipwrights.enderkinesis.forge.mixin;

import java.util.function.Consumer;
import net.minecraft.world.item.Item;
import net.minecraftforge.client.extensions.common.IClientItemExtensions;
import org.shipwrights.enderkinesis.broomstick.BroomstickItem;
import org.shipwrights.enderkinesis.forge.client.BroomstickForgeExtensions;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// initializeClient is a Forge patch, so it has no refmap entry (same as ItemForgeLodestarDartMixin).
@Mixin(Item.class)
public abstract class ItemForgeBroomstickMixin {
    @Inject(method = "initializeClient", at = @At("HEAD"), cancellable = true, remap = false)
    private void enderkinesis$dispatchBroomstickRenderer(Consumer<IClientItemExtensions> consumer, CallbackInfo ci) {
        if ((Object) this instanceof BroomstickItem) {
            consumer.accept(BroomstickForgeExtensions.INSTANCE);
            ci.cancel();
        }
    }
}
