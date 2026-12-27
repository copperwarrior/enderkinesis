package org.shipwrights.enderkinesis.dimension

import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.PlayerEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerPlayer
import net.minecraft.util.Mth
import net.minecraft.world.entity.RelativeMovement
import net.minecraft.world.entity.player.Inventory
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.possession.Possession
import java.util.EnumSet
import java.util.UUID

/**
 * Server half of the Ygann Madness delirium moments: the blackout after a teleport, swapped hotbar slots,
 * the stagger and the echo of steps. The server rolls each moment and sends one packet per moment.
 * Server thread only.
 */
object YgannMadnessDelirium {

    /** S2C: blackout gap in ticks (varInt); 0 cancels a blackout whose teleport found no landing. */
    val BLACKOUT: ResourceLocation = EnderkinesisMod.id("ygann_madness/blackout")
    /** S2C: stagger length in ticks (varInt). */
    val STAGGER: ResourceLocation = EnderkinesisMod.id("ygann_madness/stagger")
    /** S2C: yaw of the echo origin, in degrees from straight behind (float). */
    val ECHO: ResourceLocation = EnderkinesisMod.id("ygann_madness/echo")

    private const val BLACKOUT_TICKS_MIN = 10
    private const val BLACKOUT_TICKS_MAX = 30
    private const val TURN_MIN_DEGREES = 90f
    private const val TURN_RANGE_DEGREES = 180f

    private const val SWAP_CHANCE_MIN = 0.003
    private const val SWAP_CHANCE_MAX = 0.008

    private const val STAGGER_CHANCE_MIN = 0.004
    private const val STAGGER_CHANCE_MAX = 0.008
    private const val STAGGER_TICKS_MIN = 40
    private const val STAGGER_TICKS_RANGE = 41
    private const val STEP_TICKS_MIN = 10
    private const val STEP_TICKS_RANGE = 9
    private const val STEP_PUSH_MIN = 0.22
    private const val STEP_PUSH_RANGE = 0.08
    private const val STEP_SAME_SIDE_CHANCE = 0.3f

    private const val ECHO_CHANCE_MIN = 0.003
    private const val ECHO_CHANCE_MAX = 0.006
    private const val ECHO_SPREAD_DEGREES = 30f

    /** Amplifiers of the lowest and highest level of each moment. */
    private const val AMP_L3 = 2
    private const val AMP_L4 = 3
    private const val AMP_L5 = 4

    private val LOOK_ONLY: Set<RelativeMovement> =
        EnumSet.of(RelativeMovement.X, RelativeMovement.Y, RelativeMovement.Z, RelativeMovement.X_ROT)

    private class Stagger(val endTick: Int, var nextStepTick: Int, var side: Int)

    private val staggers = HashMap<UUID, Stagger>()

    fun init() {
        PlayerEvent.PLAYER_QUIT.register { staggers.remove(it.uuid) }
        LifecycleEvent.SERVER_STOPPED.register { staggers.clear() }
    }

    /** Blackout gap of a madness teleport: 0.5 s at level 2 to 1.5 s at level 5. */
    fun blackoutTicks(amp: Int): Int =
        Mth.lerpInt((amp.coerceIn(1, AMP_L5) - 1) / 3f, BLACKOUT_TICKS_MIN, BLACKOUT_TICKS_MAX)

    /** Call before a madness teleport moves the player, so the client never shows the new spot unblacked. */
    fun sendBlackout(player: ServerPlayer, amp: Int) = send(player, BLACKOUT) { writeVarInt(blackoutTicks(amp)) }

    /** Call when the madness teleport found no landing; the same tick's packets arrive together, so no black shows. */
    fun cancelBlackout(player: ServerPlayer) = send(player, BLACKOUT) { writeVarInt(0) }

    /** Turns the player to look another way. Call after a madness teleport lands. */
    fun wakeElsewhere(player: ServerPlayer) {
        val yaw = player.yRot + TURN_MIN_DEGREES + player.random.nextFloat() * TURN_RANGE_DEGREES
        // The server takes x y z as absolute; the relative set only makes the packet a zero move, absolute yaw.
        player.connection.teleport(player.x, player.y, player.z, Mth.wrapDegrees(yaw), player.xRot, LOOK_ONLY)
    }

    /** Once each second. */
    fun rollSecond(player: ServerPlayer, amp: Int) {
        val random = player.random
        if (amp >= AMP_L3 && random.nextDouble() < chance(amp, AMP_L3, SWAP_CHANCE_MIN, SWAP_CHANCE_MAX)) {
            swapHotbarSlots(player)
        }
        if (amp >= AMP_L4 && random.nextDouble() < chance(amp, AMP_L4, STAGGER_CHANCE_MIN, STAGGER_CHANCE_MAX)) {
            startStagger(player)
        }
        if (amp >= AMP_L4 && random.nextDouble() < chance(amp, AMP_L4, ECHO_CHANCE_MIN, ECHO_CHANCE_MAX)) {
            sendEcho(player)
        }
    }

    fun sendEcho(player: ServerPlayer) {
        val yaw = (player.random.nextFloat() * 2f - 1f) * ECHO_SPREAD_DEGREES
        send(player, ECHO) { writeFloat(yaw) }
    }

    /** Each tick, for a player with the effect. */
    fun tickStagger(player: ServerPlayer) {
        val stagger = staggers[player.uuid] ?: return
        // A forced walk that starts mid-stagger owns the body; pushes would fight its path.
        if (player.tickCount >= stagger.endTick || !player.isAlive || Possession.isHeld(player)) {
            staggers.remove(player.uuid)
            return
        }
        if (player.tickCount < stagger.nextStepTick || player.isPassenger || player.isFallFlying) return
        val random = player.random
        stagger.nextStepTick = player.tickCount + STEP_TICKS_MIN + random.nextInt(STEP_TICKS_RANGE)
        if (random.nextFloat() >= STEP_SAME_SIDE_CHANCE) stagger.side = -stagger.side
        val sideways = (STEP_PUSH_MIN + random.nextDouble() * STEP_PUSH_RANGE) * stagger.side
        val yawRad = player.yRot * Mth.DEG_TO_RAD
        player.push(Mth.cos(yawRad) * sideways, 0.0, Mth.sin(yawRad) * sideways)
        // Sends the motion to the player's own client too, so the step is server-decided.
        player.hurtMarked = true
    }

    /** Ends a stagger when the effect goes. */
    fun clear(player: ServerPlayer) {
        staggers.remove(player.uuid)
    }

    /** Returns false when the player cannot stagger now. */
    fun startStagger(player: ServerPlayer): Boolean {
        if (player.uuid in staggers || player.isPassenger || player.isFallFlying || Possession.isHeld(player)) return false
        val length = STAGGER_TICKS_MIN + player.random.nextInt(STAGGER_TICKS_RANGE)
        val side = if (player.random.nextBoolean()) 1 else -1
        staggers[player.uuid] = Stagger(player.tickCount + length, player.tickCount, side)
        send(player, STAGGER) { writeVarInt(length) }
        return true
    }

    /** Returns false when no swap occurred. */
    fun swapHotbarSlots(player: ServerPlayer): Boolean {
        // A swap under a held use (bow, food) would cancel the use; the madness waits for free hands.
        if (player.isUsingItem) return false
        // An open menu can hold a click in progress; a swap under it makes a ghost item.
        if (player.containerMenu !== player.inventoryMenu) return false
        val inventory = player.inventory
        val hotbar = Inventory.getSelectionSize()
        val a = player.random.nextInt(hotbar)
        val b = (a + 1 + player.random.nextInt(hotbar - 1)) % hotbar
        val stackA = inventory.getItem(a)
        val stackB = inventory.getItem(b)
        if (stackA.isEmpty && stackB.isEmpty) return false
        inventory.setItem(a, stackB)
        inventory.setItem(b, stackA)
        inventory.setChanged()
        return true
    }

    /** Linear from [min] at [fromAmp] to [max] at level 5. */
    private fun chance(amp: Int, fromAmp: Int, min: Double, max: Double): Double =
        Mth.lerp((amp.coerceIn(fromAmp, AMP_L5) - fromAmp).toDouble() / (AMP_L5 - fromAmp), min, max)

    private fun send(player: ServerPlayer, id: ResourceLocation, write: FriendlyByteBuf.() -> Unit) {
        NetworkManager.sendToPlayer(player, id, FriendlyByteBuf(Unpooled.buffer()).apply(write))
    }
}
