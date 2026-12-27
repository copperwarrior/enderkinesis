package org.shipwrights.enderkinesis.fabric.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.platform.InputConstants;
import net.minecraft.client.KeyMapping;
import org.shipwrights.enderkinesis.client.BroomstickFreeLook;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Map;

/** Fabric only: vanilla gives a key to one mapping, Forge to all. Free look shares Left Alt with the Wylland Tome and other mods. */
@Mixin(KeyMapping.class)
public abstract class KeyMappingFreeLookMixin {
    @Shadow @Final private static Map<String, KeyMapping> ALL;
    @Shadow private InputConstants.Key key;

    @WrapOperation(
        method = "resetMapping",
        at = @At(value = "INVOKE", target = "Ljava/util/Map;put(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;", remap = false)
    )
    private static Object enderkinesis$yieldKey(Map<Object, Object> map, Object key, Object mapping, Operation<Object> original) {
        // By name: the class of the key mapping must not load here, as that adds to the map this loop reads.
        if (((KeyMapping) mapping).getName().equals(BroomstickFreeLook.KEY_NAME)) return map.putIfAbsent(key, mapping);
        return original.call(map, key, mapping);
    }

    @Inject(method = "set", at = @At("TAIL"))
    private static void enderkinesis$shareKey(InputConstants.Key pressed, boolean held, CallbackInfo ci) {
        KeyMapping freeLook = ALL.get(BroomstickFreeLook.KEY_NAME);
        if (freeLook != null && ((KeyMappingFreeLookMixin) (Object) freeLook).key.equals(pressed)) freeLook.setDown(held);
    }
}
