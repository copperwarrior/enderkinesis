package org.shipwrights.enderkinesis.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.vertex.PoseStack;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.LevelRenderer;
import org.jetbrains.annotations.Nullable;
import org.shipwrights.enderkinesis.client.YgannSky;
import org.shipwrights.enderkinesis.client.YgannSkyDome;
import org.shipwrights.enderkinesis.client.profile.GpuZones;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

/** The Abyss dome takes the place of the End box where the Abyss sky shows. */
@Mixin(LevelRenderer.class)
public abstract class LevelRendererYgannSkyDomeMixin {

    @Shadow @Nullable private ClientLevel level;

    @WrapOperation(
        method = "renderSky",
        at = @At(
            value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;renderEndSky(Lcom/mojang/blaze3d/vertex/PoseStack;)V"
        )
    )
    private void enderkinesis$ygannSkyDome(LevelRenderer self, PoseStack poseStack, Operation<Void> original) {
        ClientLevel lvl = this.level;
        if (lvl != null && YgannSky.INSTANCE.isShown(lvl)) {
            GpuZones.ygannSkyDome.begin();
            boolean dome = YgannSkyDome.renderDome(poseStack);
            GpuZones.ygannSkyDome.end();
            if (dome) return;
        }
        original.call(self, poseStack);
    }
}
