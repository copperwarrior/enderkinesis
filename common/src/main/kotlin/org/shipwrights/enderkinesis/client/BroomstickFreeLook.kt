package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.platform.InputConstants
import dev.architectury.registry.client.keymappings.KeyMappingRegistry
import net.minecraft.Util
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.client.player.LocalPlayer
import org.shipwrights.enderkinesis.broomstick.BroomstickSeat
import org.shipwrights.enderkinesis.broomstick.BroomstickViewHold

/** While the key is down, the pilot of a broomstick looks around and the broomstick keeps its direction. Client thread only. */
object BroomstickFreeLook {

    const val KEY_NAME = "key.enderkinesis.broomstick_free_look"

    private val key = KeyMapping(KEY_NAME, InputConstants.Type.KEYSYM, InputConstants.KEY_LALT, "key.categories.enderkinesis")

    private val view = FreeLookView()
    private var seat: BroomstickSeat? = null
    private var wasDown = false

    fun init() {
        KeyMappingRegistry.register(key)
    }

    /** MouseHandlerBroomstickMixin, before the mouse turns the player: the held view is the one at the press. */
    @JvmStatic
    fun beforeMouseTurn(mc: Minecraft) {
        val down = key.isDown && mc.screen == null && mc.isWindowActive
        val pressed = down && !wasDown
        wasDown = down
        val player = mc.player
        val piloted = player?.let(::pilotSeat)
        if (piloted !== seat) {
            if (view.holds && player != null) BroomstickViewHold.sendRelease()
            view.clear()
            seat = piloted
        }
        if (player == null || piloted == null) return
        if (pressed) {
            if (view.press(player.yRot, player.xRot)) BroomstickViewHold.sendHold(player.yRot, player.xRot)
        } else if (!down) {
            view.release(player.yRot, player.xRot, Util.getNanos())
        }
    }

    /** MouseHandlerBroomstickMixin, after the mouse turned the player: the return has the last word on the view. */
    @JvmStatic
    fun afterMouseTurn(mc: Minecraft) {
        if (!view.returning) return
        val player = mc.player ?: return
        val back = view.advance(Util.getNanos())
        // As Entity.turn: the last tick's angles move too, so the camera does not interpolate the turn again.
        player.yRotO += view.yaw - player.yRot
        player.xRotO += view.pitch - player.xRot
        player.yRot = view.yaw
        player.xRot = view.pitch
        if (back) BroomstickViewHold.sendRelease()
    }

    private fun pilotSeat(player: LocalPlayer): BroomstickSeat? =
        (player.vehicle as? BroomstickSeat)?.takeIf { player.isAlive && it.isPilot(player) }
}
