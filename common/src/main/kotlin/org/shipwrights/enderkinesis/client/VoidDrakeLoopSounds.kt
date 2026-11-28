package org.shipwrights.enderkinesis.client

import java.lang.ref.WeakReference
import java.util.WeakHashMap
import net.minecraft.client.Minecraft
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance
import net.minecraft.client.resources.sounds.SimpleSoundInstance
import net.minecraft.client.resources.sounds.SoundInstance
import net.minecraft.util.Mth
import org.shipwrights.enderkinesis.client.model.frontWingRoll
import org.shipwrights.enderkinesis.entity.DRAKE_DIVE_MAX
import org.shipwrights.enderkinesis.entity.VoidDrakeAction
import org.shipwrights.enderkinesis.entity.VoidDrakeEntity
import org.shipwrights.enderkinesis.entity.VoidDrakeVoice
import org.shipwrights.enderkinesis.entity.VoidDrakeWingStroke
import org.shipwrights.enderkinesis.registry.EKSounds

private const val HALF = 0.5f

private class DrakeSounds {
    val stroke = VoidDrakeWingStroke()
    var dive: DiveLoop? = null
    var voice: SoundInstance? = null
    var voicePriority = 0
}

/** Client thread only. */
private val drakeSounds = WeakHashMap<VoidDrakeEntity, DrakeSounds>()

private fun VoidDrakeEntity.sounds(): DrakeSounds = drakeSounds.getOrPut(this) { DrakeSounds() }

/** Call each client tick: a flap at the top of each drawn wing stroke, and the dive wind loop. */
fun VoidDrakeEntity.tickClientSounds() {
    if (isSilent || !isAlive) return
    val state = sounds()
    if (state.stroke.sample(frontWingRoll())) {
        val sound = if (rushWeight(1f) > HALF) EKSounds.VOID_DRAKE_FLAP_FAST else EKSounds.VOID_DRAKE_FLAP
        level().playLocalSound(x, y, z, sound.get(), soundSource, 1f, 1f, false)
        if (isVehicle) playVoice(VoidDrakeVoice.CARRY_BREATH)
    }
    if (!isDiving) return
    val manager = Minecraft.getInstance().soundManager
    val existing = state.dive
    // A level change stops all sounds and does not call stop() on the instance.
    if (existing != null && !existing.isStopped && manager.isActive(existing)) return
    existing?.let(manager::stop)
    state.dive = DiveLoop(this).also(manager::play)
}

/**
 * One voiced sound at a time for each drake: a higher priority stops the playing one; an equal or lower one is skipped,
 * and the ambient call is also skipped while a clip plays or the drake carries a rider.
 */
fun VoidDrakeEntity.playVoice(voice: VoidDrakeVoice) {
    if (isSilent) return
    if (voice == VoidDrakeVoice.AMBIENT && (action != VoidDrakeAction.NONE || isVehicle)) return
    val state = sounds()
    val manager = Minecraft.getInstance().soundManager
    val playing = state.voice
    if (playing != null && manager.isActive(playing)) {
        if (voice.priority <= state.voicePriority) return
        manager.stop(playing)
    }
    val pitch = if (voice.voicePitch) voicePitch else 1f
    val random = SoundInstance.createUnseededRandom()
    val instance = SimpleSoundInstance(voice.sound.get(), soundSource, 1f, pitch, random, x, y, z)
    state.voice = instance
    state.voicePriority = voice.priority
    manager.play(instance)
}

// The loop holds its drake weakly; a strong value would keep the WeakHashMap key and its old level alive.
private class DiveLoop(drake: VoidDrakeEntity) : AbstractTickableSoundInstance(
    EKSounds.VOID_DRAKE_DIVE_LOOP.get(),
    drake.soundSource,
    SoundInstance.createUnseededRandom(),
) {
    private val ref = WeakReference(drake)

    init {
        looping = true
        delay = 0
        volume = 0f
        moveTo(drake)
    }

    // The dive starts slow, and the sound engine drops a silent sound that cannot start silent.
    override fun canStartSilent(): Boolean = true

    override fun canPlaySound(): Boolean = ref.get()?.isSilent == false

    override fun tick() {
        val drake = ref.get()
        if (drake == null || drake.isRemoved || !drake.isAlive || !drake.isDiving) {
            stop()
            return
        }
        moveTo(drake)
        volume = Mth.clamp((drake.clientVelocity.length() / DRAKE_DIVE_MAX).toFloat(), 0f, 1f)
    }

    private fun moveTo(drake: VoidDrakeEntity) {
        x = drake.x
        y = drake.y
        z = drake.z
    }
}
