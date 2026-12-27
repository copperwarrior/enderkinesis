package org.shipwrights.enderkinesis.mixin;

import net.minecraft.client.renderer.GameRenderer;
import org.shipwrights.enderkinesis.client.profile.bench.VolumeBench;
import org.shipwrights.enderkinesis.client.profile.bench.VolumeBenchHolder;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

// EnderkinesisMixinPlugin applies this only under -Denderkinesis.volumeBench=true.
@Mixin(GameRenderer.class)
public abstract class GameRendererVolumeBenchMixin implements VolumeBenchHolder {
    @Unique
    private final VolumeBench enderkinesis$bench = new VolumeBench();

    @Override
    public VolumeBench enderkinesisVolumeBench() {
        return enderkinesis$bench;
    }

    @Inject(method = "render(FJZ)V", at = @At("HEAD"))
    private void enderkinesis$benchFrameStart(CallbackInfo ci) {
        enderkinesis$bench.frameStart();
    }

    @Inject(method = "render(FJZ)V", at = @At("RETURN"))
    private void enderkinesis$benchFrameEnd(CallbackInfo ci) {
        enderkinesis$bench.frameEnd();
    }
}
