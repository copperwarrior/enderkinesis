package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.math.Axis
import dev.architectury.networking.NetworkManager
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap
import net.minecraft.client.Minecraft
import net.minecraft.client.model.HumanoidModel
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.player.LocalPlayer
import net.minecraft.util.Mth
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.player.Player
import org.shipwrights.enderkinesis.dimension.YgannMadnessEvent
import org.shipwrights.enderkinesis.dimension.YgannMadnessVisible
import org.shipwrights.enderkinesis.registry.EKEffects
import org.shipwrights.enderkinesis.util.smoothstep
import java.util.UUID
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Ygann Madness signs on the player model, for other players and for third person: head twitch, stare at nothing,
 * sway while still, arm twitch and a fading shadow. Every pattern is seeded by the player's UUID. Client thread only.
 */
object YgannMadnessSigns {

    // Ticks to ease the sway in or out when a player stops or starts to move.
    internal const val STILL_EASE_TICKS = 15
    private const val MOVE_EPSILON_SQ = 1.0e-6

    private val levels = Object2IntOpenHashMap<UUID>().apply { defaultReturnValue(YgannMadnessVisible.NONE) }
    private val stillTicks = Object2IntOpenHashMap<UUID>()
    private var lastLevel: ClientLevel? = null

    /** One sign that `/enderkinesis madness` shows now, from the player's entity age [startAge]. */
    internal class Forced(val event: YgannMadnessEvent, val amp: Int, val startAge: Int, val startTime: Long) {
        fun seconds(ageInTicks: Float): Double = (ageInTicks - startAge) / 20.0
    }

    private val forced = HashMap<UUID, Forced>()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, YgannMadnessVisible.LEVELS) { buf, ctx ->
            val replaceAll = buf.readBoolean()
            val count = buf.readVarInt()
            require(count in 0..YgannMadnessVisible.MAX_ENTRIES) { "Ygann Madness table too large: $count" }
            val ids = arrayOfNulls<UUID>(count)
            val amps = IntArray(count)
            for (i in 0 until count) {
                ids[i] = buf.readUUID()
                amps[i] = buf.readByte().toInt()
            }
            ctx.queue {
                if (replaceAll) levels.clear()
                for (i in 0 until count) {
                    val id = checkNotNull(ids[i])
                    if (amps[i] == YgannMadnessVisible.NONE) levels.removeInt(id) else levels.put(id, amps[i])
                }
            }
        }
        onClientLevelPostTick(::tickStill)
    }

    fun onDisconnect() {
        levels.clear()
        stillTicks.clear()
        forced.clear()
        lastLevel = null
    }

    internal fun force(player: Player, event: YgannMadnessEvent, amp: Int) {
        forced[player.uuid] = Forced(event, amp.coerceIn(0, YgannMadnessVisible.MAX_AMP), player.tickCount, player.level().gameTime)
    }

    internal fun forced(player: Player, event: YgannMadnessEvent): Forced? = forced[player.uuid]?.takeIf { it.event == event }

    /** The amplifier in 0..[YgannMadnessVisible.MAX_AMP], or [YgannMadnessVisible.NONE]. The local player reads its own effect. */
    internal fun amplifier(player: Player): Int {
        val amp = if (player is LocalPlayer) {
            player.getEffect(EKEffects.YGANN_MADNESS.get())?.amplifier ?: YgannMadnessVisible.NONE
        } else {
            levels.getInt(player.uuid)
        }
        return if (amp == YgannMadnessVisible.NONE) amp else amp.coerceIn(0, YgannMadnessVisible.MAX_AMP)
    }

    internal fun stillTicks(player: Player): Int = stillTicks.getInt(player.uuid)

    private fun tickStill(level: ClientLevel) {
        if (level !== lastLevel) {
            lastLevel = level
            stillTicks.clear()
            forced.clear()
        }
        if (forced.isNotEmpty()) forced.values.removeIf { level.gameTime - it.startTime > FORCE_TICKS }
        for (player in level.players()) {
            if (amplifier(player) == YgannMadnessVisible.NONE) {
                stillTicks.removeInt(player.uuid)
                continue
            }
            val old = stillTicks.getInt(player.uuid)
            val next = if (isStill(player)) minOf(old + 1, STILL_EASE_TICKS) else maxOf(old - 1, 0)
            stillTicks.put(player.uuid, next)
        }
    }

    private fun isStill(player: Player): Boolean {
        val dx = player.x - player.xo
        val dz = player.z - player.zo
        return dx * dx + dz * dz < MOVE_EPSILON_SQ && player.onGround() && !player.isPassenger &&
            !player.isSwimming && !player.isFallFlying && !player.isSleeping
    }
}

private const val TWITCH_SLOT = 0.9
private const val TWITCH_ON = 0.35
private const val STARE_RAMP = 1.6
private const val ARM_SPACING = 0.35
private const val ARM_RISE = 0.04
private const val ARM_FALL = 0.18
private const val SEED_SPAN_SECONDS = 1000.0
private const val SWAY_FORCE_SECONDS = 12.0
// Longer than the longest forced sign: the level 1 shadow period.
private const val FORCE_TICKS = 25 * 20
private val FORCED_POSES = arrayOf(YgannMadnessEvent.STARE, YgannMadnessEvent.HEAD_TWITCH, YgannMadnessEvent.ARM_TWITCH)

private fun hash(n: Double): Double {
    val s = sin(n * 127.1) * 43758.5453
    return s - floor(s)
}

/** Seconds on this player's own clock, offset by the UUID so players are not in step. */
private fun clock(player: Entity, ticks: Float): Double {
    val bits = player.uuid.mostSignificantBits xor player.uuid.leastSignificantBits
    val seed = ((bits ushr 11) % 1_000_000L) / 1_000_000.0 * SEED_SPAN_SECONDS
    return ticks / 20.0 + seed
}

private fun showsModel(player: Player): Boolean {
    val mc = Minecraft.getInstance()
    return !(player === mc.player && mc.options.cameraType.isFirstPerson)
}

/** Head twitch, stare and arm twitch, added on top of the pose. Call at the tail of `HumanoidModel.setupAnim`. */
fun poseYgannMadness(model: HumanoidModel<*>, player: Player, ageInTicks: Float) {
    if (player.isSleeping || !showsModel(player)) return
    val lv = YgannMadnessSigns.amplifier(player)
    if (lv != YgannMadnessVisible.NONE) {
        val t = clock(player, ageInTicks)
        poseHead(model, t, lv)
        poseArm(model, t, lv)
    }
    poseForced(model, player, ageInTicks)
}

/** A sign from `/enderkinesis madness`, seeded by its start so each test looks new. */
private fun poseForced(model: HumanoidModel<*>, player: Player, ageInTicks: Float) {
    for (event in FORCED_POSES) {
        val f = YgannMadnessSigns.forced(player, event) ?: continue
        val s = f.seconds(ageInTicks)
        if (s < 0.0) return
        val seed = f.startAge.toDouble()
        when (event) {
            YgannMadnessEvent.STARE -> stareAmount(s, f.amp).let { if (it > 0.0) stareHead(model, seed, it) }
            YgannMadnessEvent.HEAD_TWITCH -> if (s < TWITCH_ON) twitchHead(model, seed)
            else -> twitchArm(model, seed, s, f.amp)
        }
        return
    }
}

private fun stareAmount(phase: Double, lv: Int): Double {
    val ramp = when {
        phase < STARE_RAMP -> phase / STARE_RAMP
        phase < STARE_RAMP + 1.5 + 0.4 * lv -> 1.0
        else -> 0.0
    }
    return smoothstep(ramp)
}

private fun poseHead(model: HumanoidModel<*>, t: Double, lv: Int) {
    val period = 30.0 - 5.0 * lv
    val slot = floor(t / period)
    val stare = stareAmount(t - slot * period, lv)
    if (stare > 0.0) {
        stareHead(model, slot, stare)
    } else {
        val twitchSlot = floor(t / TWITCH_SLOT)
        val active = hash(twitchSlot + 3.3) < 0.02 + 0.045 * lv && t - twitchSlot * TWITCH_SLOT < TWITCH_ON
        if (active) twitchHead(model, twitchSlot)
    }
}

private fun stareHead(model: HumanoidModel<*>, slot: Double, stare: Double) {
    model.head.yRot += ((hash(slot) - 0.5) * 2.2 * stare).toFloat()
    model.head.xRot += ((hash(slot + 4.0) - 0.6) * 0.8 * stare).toFloat()
    // HumanoidModel copies the hat from the head before this tail.
    model.hat.copyFrom(model.head)
}

private fun twitchHead(model: HumanoidModel<*>, slot: Double) {
    model.head.yRot += ((hash(slot) - 0.5) * 1.6).toFloat()
    model.head.xRot += ((hash(slot + 9.0) - 0.5) * 1.1).toFloat()
    model.hat.copyFrom(model.head)
}

private fun poseArm(model: HumanoidModel<*>, t: Double, lv: Int) {
    val period = 24.0 - 4.0 * lv
    val slot = floor(t / period)
    twitchArm(model, slot, t - slot * period - hash(slot + 0.3) * (period - 1.2), lv)
}

private fun twitchArm(model: HumanoidModel<*>, slot: Double, phase: Double, lv: Int) {
    val count = if (hash(slot + 2.2) < 0.5) 1 else 2
    for (k in 0 until count) {
        val x = phase - k * ARM_SPACING
        if (x < 0.0 || x >= ARM_RISE + ARM_FALL) continue
        val envelope = if (x < ARM_RISE) x / ARM_RISE else 1.0 - (x - ARM_RISE) / ARM_FALL
        val amplitude = (0.1 + 0.03 * lv) * envelope
        val angle = hash(slot * 3.0 + k + 5.1) * Mth.TWO_PI
        val arm = if (hash(slot + 1.7) < 0.5) model.rightArm else model.leftArm
        arm.xRot += (amplitude * cos(angle)).toFloat()
        arm.zRot += (amplitude * sin(angle)).toFloat()
        return
    }
}

/** Roll about the feet while the player stands still. Call at the tail of `LivingEntityRenderer.setupRotations`. */
fun swayYgannMadness(entity: Entity, pose: PoseStack, ageInTicks: Float, partialTick: Float) {
    if (entity !is Player) return
    val lv = YgannMadnessSigns.amplifier(entity)
    val still = YgannMadnessSigns.stillTicks(entity)
    if (lv != YgannMadnessVisible.NONE && still > 0) {
        val ease = smoothstep(((still + partialTick).coerceAtMost(YgannMadnessSigns.STILL_EASE_TICKS.toFloat())) /
            YgannMadnessSigns.STILL_EASE_TICKS)
        pose.mulPose(Axis.ZP.rotation((swayRoll(clock(entity, ageInTicks), lv) * ease).toFloat()))
        return
    }
    val f = YgannMadnessSigns.forced(entity, YgannMadnessEvent.SWAY) ?: return
    val s = f.seconds(ageInTicks)
    if (s < 0.0 || s >= SWAY_FORCE_SECONDS) return
    val ease = smoothstep((Math.min(s, SWAY_FORCE_SECONDS - s) * 20.0 / YgannMadnessSigns.STILL_EASE_TICKS).coerceAtMost(1.0))
    pose.mulPose(Axis.ZP.rotation((swayRoll(clock(entity, ageInTicks), f.amp) * ease).toFloat()))
}

private fun swayRoll(t: Double, lv: Int): Double = (0.01 + 0.012 * lv) * sin(0.55 * t) + 0.006 * sin(1.7 * t)

/** The vanilla round shadow fades in and out. Wraps the strength passed to `EntityRenderDispatcher.renderShadow`. */
fun ygannMadnessShadow(entity: Entity, strength: Float, partialTick: Float): Float {
    if (entity !is Player) return strength
    val lv = YgannMadnessSigns.amplifier(entity)
    if (lv != YgannMadnessVisible.NONE) {
        val period = shadowPeriod(lv)
        val t = clock(entity, entity.tickCount + partialTick)
        return shadowFade(strength, t / period - floor(t / period), lv)
    }
    val f = YgannMadnessSigns.forced(entity, YgannMadnessEvent.SHADOW_FADE) ?: return strength
    val phase = f.seconds(entity.tickCount + partialTick) / shadowPeriod(f.amp)
    return if (phase < 0.0 || phase >= 1.0) strength else shadowFade(strength, phase, f.amp)
}

private fun shadowPeriod(lv: Int): Double = 24.0 - 4.0 * lv

private fun shadowFade(strength: Float, phase: Double, lv: Int): Float {
    val fade = smoothstep(0.0, 0.25, phase) * smoothstep(0.75, 0.5, phase)
    return (strength * (1.0 - fade * (0.5 + 0.1 * (lv + 1)))).toFloat()
}
