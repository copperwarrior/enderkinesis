package org.shipwrights.enderkinesis.client.model

import java.util.IdentityHashMap
import net.minecraft.client.animation.AnimationChannel
import net.minecraft.client.animation.AnimationDefinition
import net.minecraft.util.Mth
import org.shipwrights.enderkinesis.entity.VoidDrakeAction
import org.shipwrights.enderkinesis.entity.VoidDrakeEntity
import org.shipwrights.enderkinesis.util.MILLIS_PER_TICK

/**
 * The drawn front-left wing roll (rad; larger is lower) at this client tick, with the clip weights the model uses. It
 * reads the clips, not the model, so a drake out of view still flaps.
 */
fun VoidDrakeEntity.frontWingRoll(): Float {
    val clip = VoidDrakeModel.clipOf(overlayAction)
    val overlay = if (clip != null && actionState.isStarted) overlayWeight(0f) else 0f
    var roll = if (clip != null) wingRoll(clip, (overlayTicks * MILLIS_PER_TICK).toLong(), overlay) else 0f
    val millis = (tickCount * MILLIS_PER_TICK).toLong()
    val walkAt = walkAnimation.position(0f)
    val walkSpeed = walkAnimation.speed(0f)
    VoidDrakeModel.forEachBaseLoop(this, 0f, millis, walkAt, walkSpeed, overlay) { base, time, weight ->
        roll += wingRoll(base, time, weight)
    }
    return roll
}

/** The wing's z rotation in [clip] at [millis], times [weight]: the LINEAR keyframe sample KeyframeAnimations draws. */
internal fun wingRoll(clip: AnimationDefinition, millis: Long, weight: Float): Float {
    if (weight <= MIN_WEIGHT) return 0f
    val keys = WING_CHANNELS[clip]?.keyframes() ?: return 0f
    val seconds = millis / MILLIS_PER_SECOND
    val t = if (clip.looping()) seconds % clip.lengthInSeconds() else seconds
    var i = 0
    while (i < keys.size - 1 && keys[i + 1].timestamp() < t) i++
    val j = Math.min(keys.size - 1, i + 1)
    val a = keys[i]
    val b = keys[j]
    val h = if (j != i) Mth.clamp((t - a.timestamp()) / (b.timestamp() - a.timestamp()), 0f, 1f) else 0f
    return Mth.lerp(h, a.target().z, b.target().z) * weight
}

private const val WING = "left_wing"
private const val MIN_WEIGHT = 1.0e-3f
private const val MILLIS_PER_SECOND = 1000f

// Identity keys: AnimationDefinition is a record, and its hashCode walks every bone.
private val WING_CHANNELS: Map<AnimationDefinition, AnimationChannel> = run {
    val map = IdentityHashMap<AnimationDefinition, AnimationChannel>()
    val clips = listOf(
        VoidDrakeAnimations.flying, VoidDrakeAnimations.flyingFast, VoidDrakeAnimations.sitting,
        VoidDrakeAnimations.walking, VoidDrakeAnimations.standing,
    ) + VoidDrakeAction.entries.mapNotNull { VoidDrakeModel.clipOf(it) }
    for (clip in clips) {
        val channel = clip.boneAnimations()[WING]?.firstOrNull { it.target() == AnimationChannel.Targets.ROTATION }
        if (channel != null) map[clip] = channel
    }
    map
}
