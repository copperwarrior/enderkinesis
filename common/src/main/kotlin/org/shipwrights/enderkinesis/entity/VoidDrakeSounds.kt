package org.shipwrights.enderkinesis.entity

import dev.architectury.registry.registries.RegistrySupplier
import net.minecraft.sounds.SoundEvent
import org.shipwrights.enderkinesis.registry.EKSounds

/** The sound that starts with this clip, or null. */
internal fun VoidDrakeAction.startSound(): RegistrySupplier<SoundEvent>? = when (this) {
    VoidDrakeAction.FLYING_BITE_LEFT, VoidDrakeAction.FLYING_BITE_RIGHT,
    VoidDrakeAction.SITTING_BITE_LEFT, VoidDrakeAction.SITTING_BITE_RIGHT -> EKSounds.VOID_DRAKE_BITE
    VoidDrakeAction.STANDING_YAWN -> EKSounds.VOID_DRAKE_YAWN
    VoidDrakeAction.STANDING_SNIFF -> EKSounds.VOID_DRAKE_SNIFF
    VoidDrakeAction.STANDING_SCRATCH -> EKSounds.VOID_DRAKE_SCRATCH
    VoidDrakeAction.SITTING_HORN_TWITCH -> EKSounds.VOID_DRAKE_HEAD_TILT
    VoidDrakeAction.SITTING_WING_RUFFLE -> EKSounds.VOID_DRAKE_SHAKE
    VoidDrakeAction.SITTING_LOOK_AROUND -> EKSounds.VOID_DRAKE_LOOK_AROUND
    VoidDrakeAction.BREATH -> EKSounds.VOID_DRAKE_BREATH
    VoidDrakeAction.NONE -> null
}

/**
 * The drake's voiced sounds. Each drake plays one at a time on the client: a higher [priority] stops the playing one,
 * an equal or lower one is skipped. The server sends only an entity event, as it cannot stop a sound on the clients.
 */
enum class VoidDrakeVoice(val sound: RegistrySupplier<SoundEvent>, val priority: Int, val voicePitch: Boolean) {
    AMBIENT(EKSounds.VOID_DRAKE_AMBIENT, PRIORITY_AMBIENT, true),
    BITE(EKSounds.VOID_DRAKE_BITE, PRIORITY_CLIP, false),
    YAWN(EKSounds.VOID_DRAKE_YAWN, PRIORITY_CLIP, false),
    HEAD_TILT(EKSounds.VOID_DRAKE_HEAD_TILT, PRIORITY_CLIP, false),
    LOOK_AROUND(EKSounds.VOID_DRAKE_LOOK_AROUND, PRIORITY_CLIP, false),
    BREATH(EKSounds.VOID_DRAKE_BREATH, PRIORITY_CLIP, false),
    CARRY_BREATH(EKSounds.VOID_DRAKE_CARRY_BREATH, PRIORITY_CLIP, true),
    BARK(EKSounds.VOID_DRAKE_BARK, PRIORITY_CALL, true),
    WHINE(EKSounds.VOID_DRAKE_WHINE, PRIORITY_CALL, true),
    HURT(EKSounds.VOID_DRAKE_HURT, PRIORITY_HURT, true),
    RESCUE_CATCH(EKSounds.VOID_DRAKE_RESCUE_CATCH, PRIORITY_HURT, false),
    DEATH(EKSounds.VOID_DRAKE_DEATH, PRIORITY_DEATH, true);

    val event: Byte get() = (EVENT_BASE + ordinal).toByte()

    companion object {
        private val ALL = values()

        /** Above every vanilla entity event id. */
        private const val EVENT_BASE = 100

        fun of(sound: SoundEvent): VoidDrakeVoice? {
            for (voice in ALL) if (voice.sound.get() === sound) return voice
            return null
        }

        fun ofEvent(id: Byte): VoidDrakeVoice? = ALL.getOrNull(id - EVENT_BASE)
    }
}

private const val PRIORITY_AMBIENT = 0
private const val PRIORITY_CLIP = 1
private const val PRIORITY_CALL = 2
private const val PRIORITY_HURT = 3
private const val PRIORITY_DEATH = 4

/**
 * Finds the top of each wing stroke from the drawn wing angle, sampled once a tick: the first sample that turns
 * down after the wing rose at least [MIN_STROKE]. The rise needed again after each top keeps jitter from a second flap.
 */
class VoidDrakeWingStroke {
    private var last = Float.NaN
    private var low = 0f
    private var armed = false

    /** Feeds this tick's angle (rad; larger is lower); true on the tick the downstroke starts. */
    fun sample(angle: Float): Boolean {
        val prev = last
        last = angle
        if (prev.isNaN()) {
            low = angle
            return false
        }
        if (armed) {
            if (angle <= prev + TURN_EPSILON) return false
            armed = false
            low = angle
            return true
        }
        low = Math.max(low, angle)
        if (angle < low - MIN_STROKE) armed = true
        return false
    }

    fun reset() {
        last = Float.NaN
        armed = false
    }

    companion object {
        /** 25 degrees: under the 40-degree flight strokes, over the walk sway (16) and the wing ruffle (18). */
        const val MIN_STROKE = 0.436f
        private const val TURN_EPSILON = 1.0e-4f
    }
}
