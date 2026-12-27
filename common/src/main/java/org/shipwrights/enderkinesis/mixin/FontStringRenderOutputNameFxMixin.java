package org.shipwrights.enderkinesis.mixin;

import net.minecraft.Util;
import net.minecraft.network.chat.Style;
import org.shipwrights.enderkinesis.text.NameTextFxKt;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyVariable;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "net.minecraft.client.gui.Font$StringRenderOutput")
public abstract class FontStringRenderOutputNameFxMixin {

    @Shadow float y;

    @Unique private float enderkinesis$waveDy;

    // Allocates a Style only for the glyphs of a rainbow name, as the holy shimmer does.
    @ModifyVariable(method = "accept(ILnet/minecraft/network/chat/Style;I)Z", at = @At("HEAD"), argsOnly = true)
    private Style enderkinesis$nameFx(Style style, int index) {
        int flags = NameTextFxKt.nameFxFlags(style.getInsertion());
        if (flags == 0) return style;
        long millis = Util.getMillis();
        if ((flags & NameTextFxKt.NAME_FX_WAVY) != 0) {
            enderkinesis$waveDy = NameTextFxKt.nameFxWaveDy(index, millis);
            y += enderkinesis$waveDy;
        }
        return (flags & NameTextFxKt.NAME_FX_RAINBOW) != 0 ? style.withColor(NameTextFxKt.nameFxRainbowRgb(index, millis)) : style;
    }

    @Inject(method = "accept(ILnet/minecraft/network/chat/Style;I)Z", at = @At("RETURN"))
    private void enderkinesis$undoWave(int index, Style style, int codePoint, CallbackInfoReturnable<Boolean> cir) {
        y -= enderkinesis$waveDy;
        enderkinesis$waveDy = 0.0F;
    }
}
