package org.shipwrights.enderkinesis.client

import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance
import net.minecraft.client.resources.sounds.SoundInstance
import net.minecraft.client.sounds.SoundManager
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundSource
import net.minecraft.util.Mth
import net.minecraft.world.entity.player.Player
import org.shipwrights.enderkinesis.broomstick.BroomstickClientIds
import org.shipwrights.enderkinesis.registry.EKSounds
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

private const val FLY_MID_SPEED = 14f
private const val FLY_MID_VOLUME = 0.55f
private const val FLY_FULL_SPEED = 36f
private const val FLY_REST_PITCH = 0.97f
private const val FLY_FULL_PITCH = 1.03f
private const val HOVER_END_SPEED = 8f

/** All speeds here are in blocks per second. */
internal fun broomstickFlyVolume(speed: Float): Float =
    if (speed <= FLY_MID_SPEED) Mth.clampedMap(speed, 0f, FLY_MID_SPEED, 0f, FLY_MID_VOLUME)
    else Mth.clampedMap(speed, FLY_MID_SPEED, FLY_FULL_SPEED, FLY_MID_VOLUME, 1f)

internal fun broomstickFlyPitch(speed: Float): Float =
    Mth.clampedMap(speed, 0f, FLY_FULL_SPEED, FLY_REST_PITCH, FLY_FULL_PITCH)

internal fun broomstickHoverVolume(speed: Float): Float = Mth.clampedMap(speed, 0f, HOVER_END_SPEED, 1f, 0f)

/** The fly and hover loops of each broomstick ship near the player. Client thread only. */
@OptIn(GameTickOnly::class) // The client's game thread.
object BroomstickLoopSounds {

    private const val SCAN_INTERVAL_TICKS = 5
    /** A sound at volume 1 or less is silent beyond 16 blocks. The rest lets a fast broomstick fade in before that. */
    private const val START_RANGE_SQR = 32.0 * 32.0
    private const val STOP_RANGE_SQR = 40.0 * 40.0
    private const val MAX_BROOMSTICKS = 8
    /** A still broomstick bobs at about 0.3 blocks per second; that must not start the fly loop and its subtitle. */
    private const val START_VOLUME = 0.05f
    private const val END_VOLUME = 0.02f
    private const val VOLUME_STEP = 1f / 20f
    private const val PITCH_STEP = (FLY_FULL_PITCH - FLY_REST_PITCH) / 20f
    private const val RELEASE_STEP = 1f / 5f

    private val broomsticks = ArrayList<Broomstick>()
    private var scanCooldown = 0

    fun init() {
        onClientLevelPostTick(::tick)
    }

    fun onDisconnect() {
        val sounds = Minecraft.getInstance().soundManager
        for (broomstick in broomsticks) broomstick.stop(sounds)
        broomsticks.clear()
    }

    private fun tick(level: ClientLevel) {
        if (--scanCooldown > 0) return
        scanCooldown = SCAN_INTERVAL_TICKS
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        for (i in broomsticks.indices) broomsticks[i].wanted = false
        // The sound engine drops muted loops; a restart at each scan would repeat their subtitles.
        val muted = mc.options.getSoundSourceVolume(SoundSource.MASTER) <= 0f ||
            mc.options.getSoundSourceVolume(SoundSource.NEUTRAL) <= 0f
        if (!muted) scan(level, player, mc.soundManager)
        for (i in broomsticks.size - 1 downTo 0) {
            if (broomsticks[i].isDone(mc.soundManager)) broomsticks.removeAt(i)
        }
    }

    private fun scan(level: ClientLevel, player: Player, sounds: SoundManager) {
        for (ship in level.shipObjectWorld.loadedShips) {
            if (!BroomstickClientIds.flies(ship.id)) continue
            val clientShip = ship as? ClientShip ?: continue
            val known = find(level, clientShip)
            val range = if (known == null) START_RANGE_SQR else STOP_RANGE_SQR
            if (distanceSqr(clientShip, player) > range) continue
            if (known == null && broomsticks.size >= MAX_BROOMSTICKS) continue
            val broomstick = known ?: Broomstick(level, clientShip).also(broomsticks::add)
            broomstick.wanted = true
            broomstick.start(sounds)
        }
    }

    /** By identity: VS2 makes a new object when it loads a ship again. */
    private fun find(level: ClientLevel, ship: ClientShip): Broomstick? {
        for (i in broomsticks.indices) {
            val broomstick = broomsticks[i]
            if (broomstick.ship === ship && broomstick.level === level) return broomstick
        }
        return null
    }

    private fun distanceSqr(ship: ClientShip, player: Player): Double {
        val at = ship.renderTransform.positionInWorld
        return player.distanceToSqr(at.x(), at.y(), at.z())
    }

    private class Broomstick(val level: ClientLevel, val ship: ClientShip) {
        /** Set by each scan: the ship is loaded, flies and is near. */
        var wanted = false
        private var fly: FlyLoop? = null
        private var hover: HoverLoop? = null

        val speed: Float get() = ship.velocity.length().toFloat()

        fun start(sounds: SoundManager) {
            if (!plays(fly, sounds) && broomstickFlyVolume(speed) >= START_VOLUME) {
                fly?.end()
                fly = FlyLoop(this).also(sounds::play)
            }
            if (!plays(hover, sounds) && broomstickHoverVolume(speed) >= START_VOLUME) {
                hover?.end()
                hover = HoverLoop(this).also(sounds::play)
            }
        }

        fun stop(sounds: SoundManager) {
            fly?.let(sounds::stop)
            hover?.let(sounds::stop)
        }

        fun isDone(sounds: SoundManager): Boolean = !wanted && !plays(fly, sounds) && !plays(hover, sounds)

        // A level change stops all sounds and does not call stop() on the instance.
        private fun plays(loop: Loop?, sounds: SoundManager): Boolean =
            loop != null && !loop.isStopped && sounds.isActive(loop)

        /** Per tick, as a pick-up moves the ship out of the world between two scans. */
        fun isAudible(): Boolean {
            val player = Minecraft.getInstance().player ?: return false
            return wanted && distanceSqr(ship, player) <= STOP_RANGE_SQR
        }
    }

    private class FlyLoop(broomstick: Broomstick) : Loop(broomstick, EKSounds.BROOMSTICK_FLY_LOOP.get()) {
        init {
            pitch = broomstickFlyPitch(broomstick.speed)
        }

        override fun targetVolume(speed: Float): Float = broomstickFlyVolume(speed)

        override fun targetPitch(speed: Float): Float = broomstickFlyPitch(speed)
    }

    private class HoverLoop(broomstick: Broomstick) : Loop(broomstick, EKSounds.BROOMSTICK_HOVER_LOOP.get()) {
        override fun targetVolume(speed: Float): Float = broomstickHoverVolume(speed)

        override fun targetPitch(speed: Float): Float = 1f
    }

    private abstract class Loop(private val broomstick: Broomstick, event: SoundEvent) :
        AbstractTickableSoundInstance(event, SoundSource.NEUTRAL, SoundInstance.createUnseededRandom()) {

        init {
            looping = true
            delay = 0
            volume = 0f
            follow()
        }

        abstract fun targetVolume(speed: Float): Float

        abstract fun targetPitch(speed: Float): Float

        // The fade starts at volume 0. The sound engine drops a silent sound without this.
        override fun canStartSilent(): Boolean = true

        override fun tick() {
            if (Minecraft.getInstance().level !== broomstick.level) {
                stop()
                return
            }
            // A lost ship may already be far away, so the loop fades out where it was.
            if (!broomstick.isAudible()) {
                fadeTo(0f, RELEASE_STEP)
                return
            }
            follow()
            val speed = broomstick.speed
            pitch = Mth.approach(pitch, targetPitch(speed), PITCH_STEP)
            val target = targetVolume(speed)
            fadeTo(if (target < END_VOLUME) 0f else target, VOLUME_STEP)
        }

        /** The sound engine still ticks a loop after it takes away the loop's channel. */
        fun end() = stop()

        private fun fadeTo(target: Float, step: Float) {
            volume = Mth.approach(volume, target, step)
            if (target <= 0f && volume <= 0f) stop()
        }

        private fun follow() {
            val at = broomstick.ship.renderTransform.positionInWorld
            x = at.x()
            y = at.y()
            z = at.z()
        }
    }
}
