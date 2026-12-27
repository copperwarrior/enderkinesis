package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.math.Axis
import java.util.function.IntSupplier
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.EffectInstance
import net.minecraft.util.Mth
import org.lwjgl.opengl.GL11
import org.shipwrights.enderkinesis.client.profile.GpuZone
import org.shipwrights.enderkinesis.client.volume.HalfResTarget
import org.shipwrights.enderkinesis.client.volume.VolumeComposite
import org.shipwrights.enderkinesis.client.volume.VolumeEffect
import kotlin.math.sin

/** The Ygann Madness stagger: a throbbing half-res blur with dark edges, and a swaying roll. Render thread only. */
object YgannMadnessHeadache {

    // Half-res texels at the outer tap, at full stagger and the top of a throb.
    private const val MAX_RADIUS = 5f
    private const val RADIUS_FLOOR = 0.4f
    private const val MAX_MIX = 0.85f
    private const val MIX_FLOOR = 0.6f
    private const val MAX_DARKEN = 0.6f
    // 75 beats a minute.
    private const val THROB_TICKS = 16f

    private const val SWAY_DEGREES = 2.5f
    private const val SWAY_TICKS = 37f
    private const val SWAY_SECOND = 0.35f

    private val across = HalfResTarget(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_LINEAR)
    private val down = HalfResTarget(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_LINEAR)
    private val blurMain = VolumeEffect(
        "ygann_headache_blur", "BlurSampler" to IntSupplier { Minecraft.getInstance().mainRenderTarget.colorTextureId },
    )
    private val blurAcross = VolumeEffect("ygann_headache_blur", "BlurSampler" to IntSupplier { across.textureId })
    private val composite = VolumeEffect("ygann_headache_composite", "BlurSampler" to IntSupplier { down.textureId })
    private val zone = GpuZone("ygann madness headache")

    private var radius = 0f
    private var mix = 0f
    private var darken = 0f

    private val pushAcross: (EffectInstance) -> Unit = { push(it, 1f, 0f, radius * 2f) }
    private val pushDown: (EffectInstance) -> Unit = { push(it, 0f, 1f, radius) }
    private val pushComposite: (EffectInstance) -> Unit = { push(it, 0f, 0f, 0f) }

    /** Fixed stagger envelope and stagger ticks, set only by the volume bench; null in play. */
    internal class BenchPin(val stagger: Float, val ticks: Float)

    internal var benchPin: BenchPin? = null

    private fun strength(partialTick: Float): Float {
        val scale = Minecraft.getInstance().options.screenEffectScale().get().toFloat()
        return (benchPin?.stagger ?: YgannMadnessMoments.stagger(partialTick)) * scale
    }

    private fun staggerTime(partialTick: Float): Float = benchPin?.ticks ?: YgannMadnessMoments.staggerTime(partialTick)

    /** Call after the level and the hand. */
    fun render(partialTick: Float) {
        val strength = strength(partialTick)
        if (strength < 0.005f) return
        val first = blurMain.get() ?: return
        val second = blurAcross.get() ?: return
        val last = composite.get() ?: return
        val beat = sin(staggerTime(partialTick) / THROB_TICKS * Mth.PI)
        val throb = beat * beat
        radius = MAX_RADIUS * strength * (RADIUS_FLOOR + (1f - RADIUS_FLOOR) * throb)
        mix = MAX_MIX * strength * (MIX_FLOOR + (1f - MIX_FLOOR) * throb)
        darken = MAX_DARKEN * strength * throb
        val main = Minecraft.getInstance().mainRenderTarget
        zone.begin()
        across.draw(main, first, pushAcross)
        down.draw(main, second, pushDown)
        VolumeComposite.drawOverMain(main, last, pushComposite, VolumeComposite.Blend.ALPHA)
        zone.end()
        VolumeComposite.restore(main)
    }

    /** Call with `GameRenderer.bobHurt`. */
    fun roll(pose: PoseStack, partialTick: Float) {
        val strength = strength(partialTick)
        if (strength < 0.001f) return
        val phase = staggerTime(partialTick) / SWAY_TICKS * Mth.TWO_PI
        val sway = sin(phase) + SWAY_SECOND * sin(phase * 2.3f)
        pose.mulPose(Axis.ZP.rotationDegrees(SWAY_DEGREES * sway * strength))
    }

    private fun push(e: EffectInstance, dirX: Float, dirY: Float, radius: Float) {
        e.safeGetUniform("Direction").set(dirX, dirY)
        e.safeGetUniform("Radius").set(radius)
        e.safeGetUniform("Strength").set(mix)
        e.safeGetUniform("Darken").set(darken)
    }
}
