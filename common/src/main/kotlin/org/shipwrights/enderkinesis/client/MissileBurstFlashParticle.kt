package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.client.Camera
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.particle.Particle
import net.minecraft.client.particle.ParticleProvider
import net.minecraft.client.particle.ParticleRenderType
import net.minecraft.client.particle.SpriteSet
import net.minecraft.client.particle.TextureSheetParticle
import net.minecraft.util.Mth
import org.shipwrights.enderkinesis.entity.MissileBurstOptions

/**
 * 1:1 port of vanilla `FireworkParticles$OverlayParticle` — the bright pop the
 * Starter spawns at the burst centre alongside the sparks. Same `lifetime = 4`,
 * same sin-curve quad size (grows then shrinks, peak ~7.1), same linear alpha
 * ramp (`0.6 - (age + pt - 1) * 0.25 * 0.5`). The vanilla flash is tinted with
 * `colors[0]` via a per-spawn `setColor` call; the OUTLINE pink is baked in here.
 */
class MissileBurstFlashParticle(
    level: ClientLevel,
    x: Double, y: Double, z: Double,
    sprites: SpriteSet,
    private val burstScale: Float,
) : TextureSheetParticle(level, x, y, z) {

    init {
        lifetime = 4
        pickSprite(sprites)
        rCol = OUTLINE_R; gCol = OUTLINE_G; bCol = OUTLINE_B
    }

    override fun getQuadSize(scaleFactor: Float): Float =
        7.1f * burstScale * Mth.sin((age.toFloat() + scaleFactor - 1f) * 0.25f * Mth.PI)

    override fun render(buffer: VertexConsumer, camera: Camera, partialTick: Float) {
        setAlpha(0.6f - (age.toFloat() + partialTick - 1f) * 0.25f * 0.5f)
        super.render(buffer, camera, partialTick)
    }

    override fun getRenderType(): ParticleRenderType = ParticleRenderType.PARTICLE_SHEET_TRANSLUCENT

    class Provider(private val sprites: SpriteSet) : ParticleProvider<MissileBurstOptions> {
        override fun createParticle(
            options: MissileBurstOptions, level: ClientLevel,
            x: Double, y: Double, z: Double,
            vx: Double, vy: Double, vz: Double,
        ): Particle = MissileBurstFlashParticle(level, x, y, z, sprites, options.scale)
    }

    companion object {
        private const val OUTLINE_R = 250f / 255f
        private const val OUTLINE_G = 215f / 255f
        private const val OUTLINE_B = 240f / 255f
    }
}
