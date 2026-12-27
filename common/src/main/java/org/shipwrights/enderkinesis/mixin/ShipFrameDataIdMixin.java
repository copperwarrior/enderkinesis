package org.shipwrights.enderkinesis.mixin;

import org.shipwrights.enderkinesis.client.ShipFrameShipId;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(targets = "org.valkyrienskies.mod.common.render.batched.ShipBatchRenderer$ShipFrameData", remap = false)
public abstract class ShipFrameDataIdMixin implements ShipFrameShipId {
    @Unique private long enderkinesis$shipId;

    @Override
    public long enderkinesis$getShipId() {
        return enderkinesis$shipId;
    }

    @Override
    public void enderkinesis$setShipId(long id) {
        enderkinesis$shipId = id;
    }
}
