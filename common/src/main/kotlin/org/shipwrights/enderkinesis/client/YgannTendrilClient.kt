package org.shipwrights.enderkinesis.client

import dev.architectury.registry.registries.RegistrySupplier
import net.minecraft.client.Minecraft
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance
import net.minecraft.client.resources.sounds.SimpleSoundInstance
import net.minecraft.client.resources.sounds.SoundInstance
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundSource
import org.joml.Vector3d
import org.shipwrights.enderkinesis.dimension.YGANN_SEA_ABOVE_KILL_PLANE
import org.shipwrights.enderkinesis.dimension.YgannAbyss
import org.shipwrights.enderkinesis.dimension.killPlaneY
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_COUNT
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_LEAVE_START
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_RISE_START
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_TOTAL_SEC
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_UP_START
import org.shipwrights.enderkinesis.dimension.tendril.TendrilPlan
import org.shipwrights.enderkinesis.dimension.tendril.TendrilPlans
import org.shipwrights.enderkinesis.dimension.tendril.TendrilPose
import org.shipwrights.enderkinesis.dimension.tendril.YGANN_TENDRIL
import org.shipwrights.enderkinesis.dimension.tendril.pose
import org.shipwrights.enderkinesis.dimension.tendril.pushTendrilEntities
import org.shipwrights.enderkinesis.dimension.tendril.tendrilPlan
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.util.smoothstep
import kotlin.math.floor

/** Client side of the Tendril Rise: builds the plan in the Abyss, plays its sounds, and pushes the local player. */
object YgannTendrilClient {

    /** A late join does not start a long sound partway through. */
    private const val LATE_JOIN_SEC = 0.5
    private const val BUBBLE_FADE_SEC = 2.0
    private val heard = Vector3d()

    // Client thread only.
    private var seed: Long? = null
    private var startTick = 0L
    private var xs = DoubleArray(0)
    private var zs = DoubleArray(0)
    private var heights = DoubleArray(0)
    private var lastElapsed = Double.NaN
    private val bubbles = arrayOfNulls<BubbleSound>(TENDRIL_COUNT)
    private val soundPose by lazy { TendrilPose(YGANN_TENDRIL.rig.bones.size) }

    fun init() {
        onClientPostTick { tick(it) }
    }

    /** From the event packet; a null [seed] means no Tendril Rise runs. */
    internal fun schedule(seed: Long?, startTick: Long, xs: DoubleArray, zs: DoubleArray, heights: DoubleArray) {
        clear()
        if (seed == null || xs.isEmpty()) return
        this.seed = seed
        this.startTick = startTick
        this.xs = xs
        this.zs = zs
        this.heights = heights
    }

    private fun clear() {
        seed = null
        TendrilPlans.client = null
        lastElapsed = Double.NaN
        stopBubbles()
    }

    private fun tick(mc: Minecraft) {
        val level = mc.level
        val s = seed
        if (level == null || s == null || level.dimension() != YgannAbyss.LEVEL_KEY) {
            if (TendrilPlans.client != null) {
                TendrilPlans.client = null
                lastElapsed = Double.NaN
                stopBubbles()
            }
            return
        }
        val plan = TendrilPlans.client ?: tendrilPlan(
            YGANN_TENDRIL, s, startTick, killPlaneY(level.minBuildHeight) + YGANN_SEA_ABOVE_KILL_PLANE, xs, zs, heights,
        ).also { TendrilPlans.client = it }
        val t = plan.elapsed(level.gameTime)
        if (t >= TENDRIL_TOTAL_SEC) {
            clear()
            return
        }
        if (lastElapsed.isNaN()) begin(plan, t)
        playCrossings(plan, lastElapsed, t)
        lastElapsed = t
        pushTendrilEntities(level, mc.player)
    }

    private fun begin(plan: TendrilPlan, t: Double) {
        lastElapsed = t
        if (t <= LATE_JOIN_SEC) {
            mc().soundManager.play(
                SimpleSoundInstance(
                    EKSounds.YGANN_TENDRIL_WARNING_DRONE.get().location, SoundSource.AMBIENT, 1f, 1f,
                    SoundInstance.createUnseededRandom(), false, 0, SoundInstance.Attenuation.NONE, 0.0, 0.0, 0.0, true,
                ),
            )
        }
        if (t < TENDRIL_RISE_START) {
            for (i in plan.tendrils.indices) {
                val spec = plan.tendrils[i]
                val sound = BubbleSound(spec.x, plan.seaY, spec.z)
                bubbles[i] = sound
                mc().soundManager.play(sound)
            }
        }
    }

    private fun playCrossings(plan: TendrilPlan, from: Double, to: Double) {
        val anim = YGANN_TENDRIL
        for (i in plan.tendrils.indices) {
            val spec = plan.tendrils[i]
            if (from < TENDRIL_RISE_START && to >= TENDRIL_RISE_START) {
                playAt(EKSounds.YGANN_TENDRIL_RISE, spec.x, plan.seaY, spec.z)
            }
            if (from < TENDRIL_LEAVE_START && to >= TENDRIL_LEAVE_START) {
                playAt(EKSounds.YGANN_TENDRIL_LEAVE, spec.x, plan.seaY, spec.z)
            }
            if (to < TENDRIL_UP_START || to >= TENDRIL_LEAVE_START) continue
            val k = spec.upSegment(to)
            val clip = anim.up[spec.upClips[k]]
            val a0 = spec.upClipTime(k, from)
            val a1 = spec.upClipTime(k, to)
            for (m in clip.markers) {
                if (floor((a1 - m) / clip.length) <= floor((a0 - m) / clip.length)) continue
                anim.pose(spec, to, plan.seaY, soundPose)
                val tip = soundPose.centre[soundPose.centre.size - 1]
                playAt(EKSounds.YGANN_TENDRIL_SWEEP_LOOP, tip.x, tip.y, tip.z)
            }
        }
    }

    private fun playAt(event: RegistrySupplier<SoundEvent>, x: Double, y: Double, z: Double) {
        val at = heardPoint(x, y, z, heard)
        mc().soundManager.play(
            SimpleSoundInstance(
                event.get().location, SoundSource.AMBIENT, 1f, 1f, SoundInstance.createUnseededRandom(),
                false, 0, SoundInstance.Attenuation.LINEAR, at.x, at.y, at.z, false,
            ),
        )
    }

    private fun stopBubbles() {
        for (i in bubbles.indices) {
            bubbles[i]?.let { mc().soundManager.stop(it) }
            bubbles[i] = null
        }
    }

    private fun mc(): Minecraft = Minecraft.getInstance()

    /** Event time of the running plan, or NaN. */
    internal fun elapsedNow(): Double {
        val plan = TendrilPlans.client ?: return Double.NaN
        val level = mc().level ?: return Double.NaN
        return plan.elapsed(level.gameTime)
    }

    /** Warning bubbles over one spawn point; they fade out as the rise starts. */
    private class BubbleSound(private val sx: Double, private val sy: Double, private val sz: Double) :
        AbstractTickableSoundInstance(
            EKSounds.YGANN_TENDRIL_WARNING_BUBBLES.get(), SoundSource.AMBIENT, SoundInstance.createUnseededRandom(),
        ) {
        private val at = Vector3d()

        init {
            moveNear()
            looping = true
            attenuation = SoundInstance.Attenuation.LINEAR
        }

        private fun moveNear() {
            heardPoint(sx, sy, sz, at)
            x = at.x
            y = at.y
            z = at.z
        }

        override fun tick() {
            moveNear()
            val t = elapsedNow()
            volume = if (t.isNaN()) 0f else 1f - smoothstep(TENDRIL_RISE_START, TENDRIL_RISE_START + BUBBLE_FADE_SEC, t).toFloat()
            if (volume <= 0f) stop()
        }
    }
}
