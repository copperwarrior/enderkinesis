package org.shipwrights.enderkinesis.mixin;

import java.util.UUID;
import net.minecraft.world.entity.item.ItemEntity;
import org.shipwrights.enderkinesis.broomstick.BroomstickStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ItemEntity.class)
public abstract class ItemEntityBroomstickMixin {
    @Shadow private UUID thrower;

    @Inject(method = "tick", at = @At("TAIL"))
    private void enderkinesis$landBroomstick(CallbackInfo ci) {
        BroomstickStorage.onItemTick((ItemEntity) (Object) this, thrower);
    }
}
