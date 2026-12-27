package org.shipwrights.enderkinesis.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.shipwrights.enderkinesis.util.ShipMoveListener;
import org.shipwrights.enderkinesis.util.ShipMoves;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// LevelChunk.setBlockEntity calls setLevel on every load or placement, and unload or break calls setRemoved.
@Mixin(BlockEntity.class)
public class BlockEntityShipMoveTrackMixin {

    @Inject(method = "setLevel(Lnet/minecraft/world/level/Level;)V", at = @At("TAIL"))
    private void enderkinesis$trackShipMoves(Level level, CallbackInfo ci) {
        if ((Object) this instanceof ShipMoveListener listener && level instanceof ServerLevel) ShipMoves.track(listener);
    }

    @Inject(method = "setRemoved()V", at = @At("TAIL"))
    private void enderkinesis$untrackShipMoves(CallbackInfo ci) {
        if ((Object) this instanceof ShipMoveListener listener) ShipMoves.untrack(listener);
    }
}
