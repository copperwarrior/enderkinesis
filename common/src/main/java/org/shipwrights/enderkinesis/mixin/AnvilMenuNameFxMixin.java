package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.world.inventory.AnvilMenu;
import net.minecraft.world.item.ItemStack;
import org.shipwrights.enderkinesis.text.NameTextFxKt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(AnvilMenu.class)
public abstract class AnvilMenuNameFxMixin {

    // The result is still a copy of the input here, so its old name tells whether it carried a name effect.
    @WrapOperation(
        method = "createResult",
        at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/item/ItemStack;setHoverName(Lnet/minecraft/network/chat/Component;)Lnet/minecraft/world/item/ItemStack;")
    )
    private ItemStack enderkinesis$keepNameFx(ItemStack stack, Component name, Operation<ItemStack> original) {
        Style fx = NameTextFxKt.nameFxStyle(stack.getHoverName());
        return original.call(stack, fx == null ? name : NameTextFxKt.nameFxComponent(name.getString(), fx));
    }
}
