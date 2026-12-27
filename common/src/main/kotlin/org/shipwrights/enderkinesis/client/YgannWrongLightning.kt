package org.shipwrights.enderkinesis.client

import java.util.function.IntSupplier
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.EffectInstance
import org.shipwrights.enderkinesis.client.profile.GpuZone
import org.shipwrights.enderkinesis.client.volume.VolumeComposite
import org.shipwrights.enderkinesis.client.volume.VolumeEffect

/** Violet light of the Ygann Madness wrong thunder, on the sky and faintly on the world. Render thread only. */
object YgannWrongLightning {

    private const val PEAK = 0.55f

    private val effect = VolumeEffect(
        "ygann_wrong_lightning", "DepthSampler" to IntSupplier { Minecraft.getInstance().mainRenderTarget.depthTextureId },
    )
    private val zone = GpuZone("ygann madness wrong lightning")

    private var flash = 0f
    private val push: (EffectInstance) -> Unit = { it.safeGetUniform("Flash").set(flash) }

    /** 0..1 light set only by the volume bench; null in play. Render thread only. */
    internal var benchFlash: Float? = null

    /** Call after the world and before the hand, while main depth still holds the world. */
    fun render(partialTick: Float) {
        val light = benchFlash ?: YgannMadnessMoments.flash(partialTick)
        flash = light * PEAK
        // A shader pack owns the depth layout; the sky test would be wrong there.
        if (flash < 0.005f || IrisCompat.isShaderPackInUse()) return
        val loaded = effect.get() ?: return
        val main = Minecraft.getInstance().mainRenderTarget
        zone.begin()
        VolumeComposite.drawOverMain(main, loaded, push, VolumeComposite.Blend.ADDITIVE)
        zone.end()
        VolumeComposite.restore(main)
    }
}
