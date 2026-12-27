package org.shipwrights.enderkinesis.client

import net.minecraft.client.Minecraft
import net.minecraft.client.player.LocalPlayer
import net.minecraft.util.Mth
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.player.Player
import org.joml.Vector3d
import org.shipwrights.enderkinesis.vine.handSide
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

// ItemInHandRenderer: the bow draw offset, the swing offsets, and the share of a turn by which the hand lags the view.
private const val BOW_X = -0.2785682
private const val BOW_Y = 0.18344387
private const val BOW_Z = 0.15731531
private const val SWING_X = -0.4
private const val SWING_Y = 0.2
private const val SWING_Z = -0.2
private const val HAND_LAG = 0.1

// PlayerModel and PlayerRenderer, in model pixels: the shoulder, and a held item from it with the arm straight down.
private const val PIXEL = 0.9375 / 16
private const val SHOULDER_SIDE = 6.0
private const val SHOULDER_HEIGHT = 22.0
private const val ITEM_DOWN = 10.0
private const val ITEM_AHEAD = 3.0
private const val CROUCH_SHOULDER_DROP = 3.2
private const val CROUCH_BODY_DROP = 0.125
private const val CROUCH_ARM_TILT = 0.4
private const val HOLD_ARM_TILT = PI / 10
private const val WALK_RATE = 0.6662
private const val WALK_SWING = 0.5

/** Puts the world point where the item in [hand] of [player] is drawn into [out]. Render thread only. */
internal fun heldItemPoint(player: Player, hand: InteractionHand, partialTick: Float, out: Vector3d) {
    val side = player.handSide(hand)
    val drawsBow = player.isUsingItem && player.usedItemHand == hand
    if (SpellHand.firstPerson(player)) firstPersonPoint(player, hand, side, drawsBow, partialTick, out)
    else thirdPersonPoint(player, side, drawsBow, partialTick, out)
}

@Suppress("LongParameterList") // The player, its hand and side, the bow pose, the time and the output.
private fun firstPersonPoint(player: Player, hand: InteractionHand, side: Double, drawsBow: Boolean, partialTick: Float, out: Vector3d) {
    val rest = SpellHand.ITEM_CENTRE
    out.set(rest.x.toDouble(), rest.y.toDouble(), rest.z.toDouble())
    if (drawsBow) {
        out.add(BOW_X, BOW_Y, BOW_Z)
    } else if (player.swingingArm == hand) {
        val swing = player.getAttackAnim(partialTick).toDouble()
        val root = sqrt(swing) * PI
        out.add(SWING_X * sin(root), SWING_Y * sin(root * 2), SWING_Z * sin(swing * PI))
    }
    out.x *= side
    if (player is LocalPlayer) {
        val yaw = player.getViewYRot(partialTick) - Mth.lerp(partialTick, player.yBobO, player.yBob)
        val pitch = player.getViewXRot(partialTick) - Mth.lerp(partialTick, player.xBobO, player.xBob)
        out.rotateY(Math.toRadians(yaw * HAND_LAG)).rotateX(Math.toRadians(pitch * HAND_LAG))
    }
    val camera = Minecraft.getInstance().gameRenderer.mainCamera
    val eye = camera.position; val left = camera.leftVector; val up = camera.upVector; val look = camera.lookVector
    // The hand draws with its own FOV; this is the world point at the same depth and screen position.
    val scale = SpellHand.fovScale()
    val l = -out.x * scale; val u = out.y * scale; val f = -out.z
    out.set(eye.x + left.x * l + up.x * u + look.x * f, eye.y + left.y * l + up.y * u + look.y * f, eye.z + left.z * l + up.z * u + look.z * f)
}

private fun thirdPersonPoint(player: Player, side: Double, drawsBow: Boolean, partialTick: Float, out: Vector3d) {
    val t = partialTick.toDouble()
    val body = Math.toRadians(Mth.rotLerp(partialTick, player.yBodyRotO, player.yBodyRot).toDouble())
    var shoulder = SHOULDER_HEIGHT * PIXEL
    var arm = body
    var tilt: Double
    if (drawsBow) {
        arm = Math.toRadians(player.getViewYRot(partialTick).toDouble())
        tilt = PI / 2 - Math.toRadians(player.getViewXRot(partialTick).toDouble())
    } else {
        val walk = player.walkAnimation
        // The arms swing in turn; cos(x + PI) is -cos(x) for the right arm.
        tilt = HOLD_ARM_TILT + side * WALK_SWING * cos(walk.position(partialTick) * WALK_RATE) * walk.speed(partialTick)
    }
    if (player.isCrouching) {
        shoulder -= CROUCH_SHOULDER_DROP * PIXEL + CROUCH_BODY_DROP
        tilt -= CROUCH_ARM_TILT
    }
    val ahead = heldItemAhead(tilt)
    val across = side * SHOULDER_SIDE * PIXEL
    out.set(
        Mth.lerp(t, player.xOld, player.x) - cos(body) * across - sin(arm) * ahead,
        Mth.lerp(t, player.yOld, player.y) + shoulder - heldItemDown(tilt),
        Mth.lerp(t, player.zOld, player.z) - sin(body) * across + cos(arm) * ahead,
    )
}

/** Blocks from the shoulder forward to an item in an arm that is [tilt] radians up from straight down. */
internal fun heldItemAhead(tilt: Double): Double = (ITEM_DOWN * sin(tilt) + ITEM_AHEAD * cos(tilt)) * PIXEL

/** Blocks from the shoulder down to that item. */
internal fun heldItemDown(tilt: Double): Double = (ITEM_DOWN * cos(tilt) - ITEM_AHEAD * sin(tilt)) * PIXEL
