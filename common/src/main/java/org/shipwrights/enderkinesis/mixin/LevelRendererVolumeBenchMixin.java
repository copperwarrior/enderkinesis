package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.LevelRenderer;
import org.shipwrights.enderkinesis.client.profile.bench.VolumeBenchHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// EnderkinesisMixinPlugin applies this only under -Denderkinesis.volumeBench=true.
// Both particle draws (Fabulous and the other modes, one runs per frame) come after the block entity renderers queue their volumes.
// Anchored on the profiler string: Forge adds a Frustum parameter to ParticleEngine.render.
@Mixin(LevelRenderer.class)
public abstract class LevelRendererVolumeBenchMixin {
    @Inject(
        method = "renderLevel",
        at = @At(
            value = "INVOKE_STRING",
            target = "Lnet/minecraft/util/profiling/ProfilerFiller;popPush(Ljava/lang/String;)V",
            args = "ldc=particles"
        )
    )
    private void enderkinesis$benchBeforeParticles(CallbackInfo ci) {
        ((VolumeBenchHolder) Minecraft.getInstance().gameRenderer).enderkinesisVolumeBench().beforeParticles();
    }
}
