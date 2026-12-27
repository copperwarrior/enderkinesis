package org.shipwrights.enderkinesis.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "org.valkyrienskies.mod.common.render.batched.DistantShipRenderObject", remap = false)
public interface DistantShipRenderObjectAccessor {
    @Accessor("id")
    long enderkinesis$getId();
}
