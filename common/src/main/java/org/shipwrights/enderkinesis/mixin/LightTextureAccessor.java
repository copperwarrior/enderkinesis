package org.shipwrights.enderkinesis.mixin;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.renderer.LightTexture;
import net.minecraft.client.renderer.texture.DynamicTexture;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(LightTexture.class)
public interface LightTextureAccessor {

    @Accessor("lightTexture")
    DynamicTexture enderkinesis$getLightTexture();

    @Accessor("lightPixels")
    NativeImage enderkinesis$getLightPixels();

    @Accessor("blockLightRedFlicker")
    float enderkinesis$getBlockLightRedFlicker();
}
