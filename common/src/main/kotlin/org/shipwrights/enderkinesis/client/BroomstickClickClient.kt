package org.shipwrights.enderkinesis.client

import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.client.Minecraft
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import org.shipwrights.enderkinesis.broomstick.BroomstickClicks
import org.shipwrights.enderkinesis.broomstick.BroomstickLastStep
import org.shipwrights.enderkinesis.broomstick.BroomstickShips

/** Client thread only. */
object BroomstickClickClient {

    /** Called when nothing used a right click. True when the server was asked to let the player ride or pick up. */
    @JvmStatic
    fun onClickPassed(minecraft: Minecraft): Boolean {
        val player = minecraft.player ?: return false
        val level = minecraft.level ?: return false
        val hit = minecraft.hitResult as? BlockHitResult ?: return false
        if (hit.type != HitResult.Type.BLOCK || !BroomstickShips.isBroomstick(level, hit.blockPos)) return false
        if (BroomstickLastStep.of(player, level.getBlockState(hit.blockPos)) == BroomstickLastStep.NONE) return false
        NetworkManager.sendToServer(BroomstickClicks.C2S_PASSED, FriendlyByteBuf(Unpooled.buffer()))
        return true
    }
}
