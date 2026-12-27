package org.shipwrights.enderkinesis.mixin;

import com.mojang.blaze3d.systems.RenderSystem;
import net.minecraft.client.Camera;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.FogRenderer;
import org.shipwrights.enderkinesis.client.SkyHaze;
import org.shipwrights.enderkinesis.client.YgannSkyDome;
import org.shipwrights.enderkinesis.client.volume.HalfResScreenPassKt;
import org.shipwrights.enderkinesis.compat.distanthorizons.DistantHorizonsCompat;
import org.shipwrights.enderkinesis.dimension.YgannAbyss;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Far terrain and ships in the Abyss fade into the horizon haze of the sky, not to near black. */
@Mixin(value = FogRenderer.class, priority = DistantHorizonsCompat.FOG_MIXIN_PRIORITY)
public abstract class FogRendererYgannHazeMixin {

    @Shadow private static float fogRed;
    @Shadow private static float fogGreen;
    @Shadow private static float fogBlue;

    @Inject(
        method = "setupColor(Lnet/minecraft/client/Camera;FLnet/minecraft/client/multiplayer/ClientLevel;IF)V",
        at = @At("TAIL")
    )
    private static void enderkinesis$ygannHazeFog(
        Camera camera, float partialTick, ClientLevel level,
        int renderDistance, float darkenWorldAmount,
        CallbackInfo ci
    ) {
        if (level.dimension() != YgannAbyss.INSTANCE.getLEVEL_KEY() || !HalfResScreenPassKt.airFogApplies(camera)) return;
        SkyHaze haze = YgannSkyDome.INSTANCE.getHaze();
        fogRed = haze.getR();
        fogGreen = haze.getG();
        fogBlue = haze.getB();
        RenderSystem.clearColor(fogRed, fogGreen, fogBlue, 0.0F);
    }
}
