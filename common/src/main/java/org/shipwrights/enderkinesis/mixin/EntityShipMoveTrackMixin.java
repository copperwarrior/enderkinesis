package org.shipwrights.enderkinesis.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import org.shipwrights.enderkinesis.util.ShipMoveListener;
import org.shipwrights.enderkinesis.util.ShipMoves;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// The entity section manager sets a live callback when the entity joins the level, and NULL when it leaves.
@Mixin(Entity.class)
public class EntityShipMoveTrackMixin {

    @Inject(method = "setLevelCallback(Lnet/minecraft/world/level/entity/EntityInLevelCallback;)V", at = @At("TAIL"))
    private void enderkinesis$trackShipMoves(EntityInLevelCallback callback, CallbackInfo ci) {
        if (!((Object) this instanceof ShipMoveListener listener) || ((Entity) (Object) this).level().isClientSide) return;
        if (callback == EntityInLevelCallback.NULL) ShipMoves.untrack(listener);
        else ShipMoves.track(listener);
    }
}
