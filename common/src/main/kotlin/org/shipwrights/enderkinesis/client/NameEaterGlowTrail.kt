package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.shaders.AbstractUniform
import com.mojang.blaze3d.vertex.PoseStack
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt
import net.minecraft.client.Camera
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.EffectInstance
import net.minecraft.util.Mth
import net.minecraft.world.entity.Entity
import org.joml.Matrix4f
import org.shipwrights.enderkinesis.client.volume.VolumeEffect
import org.shipwrights.enderkinesis.client.volume.VolumeLayer
import org.shipwrights.enderkinesis.client.volume.VolumeProxy
import org.shipwrights.enderkinesis.client.volume.VolumeView
import org.shipwrights.enderkinesis.util.TICKS_PER_SECOND

/**
 * The Name Eater's Eat: a bright ancrite-green glow that runs from the prey to the eater's raised left hand, marched
 * at half resolution in the shared volume layer. Started by the synced Eat target; fades over the clip. Render thread.
 */
object NameEaterGlowTrail {
    private const val MAX_TRAILS = 8

    // Sampled from ancrite_chain_bright.png.
    private const val ANCRITE_R = 0x63 / 255f
    private const val ANCRITE_G = 0xAC / 255f
    private const val ANCRITE_B = 0x9A / 255f

    private const val RADIUS = 0.14f
    private const val BOX_MARGIN = RADIUS * 3f
    private const val FADE_IN_TICKS = 5f
    private const val FADE_OUT_TICKS = 8f

    // The raised left hand during Eat, from the feet in body axes (blocks): left, up, forward.
    private const val HAND_LEFT = 0.3
    private const val HAND_UP = 1.85
    private const val HAND_FORWARD = 0.9
    private const val MIN_LENGTH = 0.05

    private val eaterIds = IntArray(MAX_TRAILS)
    private val preyIds = IntArray(MAX_TRAILS)
    private val startTicks = LongArray(MAX_TRAILS)
    private val lengths = IntArray(MAX_TRAILS)
    private var count = 0

    private val view = VolumeView()
    private val effect = VolumeEffect("name_eater_glow_trail", "DepthSampler" to VolumeLayer.depthTexture)
    private var uniforms: Uniforms? = null
    private val localToView = Matrix4f()

    /** Called when an Eat target syncs; replaces an older trail of the same eater. */
    fun start(eaterId: Int, preyId: Int, ticks: Int) {
        val level = Minecraft.getInstance().level ?: return
        var slot = (0 until count).firstOrNull { eaterIds[it] == eaterId } ?: -1
        if (slot < 0) {
            if (count == MAX_TRAILS) return
            slot = count++
        }
        eaterIds[slot] = eaterId
        preyIds[slot] = preyId
        startTicks[slot] = level.gameTime
        lengths[slot] = ticks
    }

    @JvmStatic
    fun render(poseStack: PoseStack, projection: Matrix4f, camera: Camera, partialTick: Float) {
        if (count == 0 || IrisCompat.isShaderPackInUse()) return
        val level = Minecraft.getInstance().level ?: return
        val eff = effect.get() ?: return
        val u = uniforms ?: Uniforms(eff).also { uniforms = it }
        val main = Minecraft.getInstance().mainRenderTarget
        val cam = camera.position
        view.update(projection, poseStack.last().pose(), cam.x, cam.y, cam.z)
        view.pushViewProj(eff)
        view.pushInvViewProj(eff)
        var drawn = 0
        var i = 0
        while (i < count) {
            val age = level.gameTime - startTicks[i] + partialTick
            val eater = level.getEntity(eaterIds[i])
            val prey = level.getEntity(preyIds[i])
            if (age >= lengths[i] || eater == null || prey == null) {
                drop(i)
                continue
            }
            val strength = minOf(age / FADE_IN_TICKS, (lengths[i] - age) / FADE_OUT_TICKS).coerceIn(0f, 1f)
            if (strength > 0f && push(u, eater, prey, partialTick, strength, age)) {
                if (drawn == 0 && !VolumeProxy.beginLayer(main, view, eff)) return
                VolumeProxy.draw(eff)
                drawn++
            }
            i++
        }
        if (drawn == 0) return
        VolumeProxy.end(main, eff)
        VolumeLayer.flush(main)
    }

    private fun drop(i: Int) {
        count--
        eaterIds[i] = eaterIds[count]
        preyIds[i] = preyIds[count]
        startTicks[i] = startTicks[count]
        lengths[i] = lengths[count]
    }

    @Suppress("LongParameterList") // One trail: both ends, the frame time and its strength.
    private fun push(u: Uniforms, eater: Entity, prey: Entity, partialTick: Float, strength: Float, age: Float): Boolean {
        // Start: the middle of the prey. End: the eater's hand, turned with its body.
        val sx = Mth.lerp(partialTick.toDouble(), prey.xo, prey.x) - view.camX
        val sy = Mth.lerp(partialTick.toDouble(), prey.yo, prey.y) + prey.bbHeight * 0.5 - view.camY
        val sz = Mth.lerp(partialTick.toDouble(), prey.zo, prey.z) - view.camZ
        val yaw = Math.toRadians(Mth.lerp(partialTick, eater.yRotO, eater.yRot).toDouble())
        val fx = -sin(yaw)
        val fz = cos(yaw)
        val ex = Mth.lerp(partialTick.toDouble(), eater.xo, eater.x) + fx * HAND_FORWARD + fz * HAND_LEFT - view.camX
        val ey = Mth.lerp(partialTick.toDouble(), eater.yo, eater.y) + HAND_UP - view.camY
        val ez = Mth.lerp(partialTick.toDouble(), eater.zo, eater.z) + fz * HAND_FORWARD - fx * HAND_LEFT - view.camZ
        var ax = ex - sx
        var ay = ey - sy
        var az = ez - sz
        val length = sqrt(ax * ax + ay * ay + az * az)
        if (length < MIN_LENGTH) return false
        ax /= length
        ay /= length
        az /= length
        // Any unit axis across the trail, then the third by cross product.
        var bx: Double
        var by: Double
        var bz: Double
        if (abs(ay) > 0.99) {
            bx = 1.0; by = 0.0; bz = 0.0
        } else {
            bx = -az; by = 0.0; bz = ax
        }
        val bLen = sqrt(bx * bx + by * by + bz * bz)
        bx /= bLen
        by /= bLen
        bz /= bLen
        val cx = ay * bz - az * by
        val cy = az * bx - ax * bz
        val cz = ax * by - ay * bx
        localToView.set(
            ax.toFloat(), ay.toFloat(), az.toFloat(), 0f,
            bx.toFloat(), by.toFloat(), bz.toFloat(), 0f,
            cx.toFloat(), cy.toFloat(), cz.toFloat(), 0f,
            sx.toFloat(), sy.toFloat(), sz.toFloat(), 1f,
        )
        u.localToView.set(localToView)
        u.camLocal.set(
            -(sx * ax + sy * ay + sz * az).toFloat(),
            -(sx * bx + sy * by + sz * bz).toFloat(),
            -(sx * cx + sy * cy + sz * cz).toFloat(),
        )
        u.boxMin.set(-BOX_MARGIN, -BOX_MARGIN, -BOX_MARGIN)
        u.boxMax.set(length.toFloat() + BOX_MARGIN, BOX_MARGIN, BOX_MARGIN)
        u.trailLength.set(length.toFloat())
        u.strength.set(strength)
        u.time.set(age / TICKS_PER_SECOND)
        return true
    }

    fun onDisconnect() {
        count = 0
    }

    private class Uniforms(eff: EffectInstance) {
        val boxMin: AbstractUniform = eff.safeGetUniform("BoxMin")
        val boxMax: AbstractUniform = eff.safeGetUniform("BoxMax")
        val localToView: AbstractUniform = eff.safeGetUniform("LocalToView")
        val camLocal: AbstractUniform = eff.safeGetUniform("CamLocal")
        val trailLength: AbstractUniform = eff.safeGetUniform("TrailLength")
        val strength: AbstractUniform = eff.safeGetUniform("Strength")
        val time: AbstractUniform = eff.safeGetUniform("Time")

        init {
            eff.safeGetUniform("Radius").set(RADIUS)
            eff.safeGetUniform("Colour").set(ANCRITE_R, ANCRITE_G, ANCRITE_B)
        }
    }
}
