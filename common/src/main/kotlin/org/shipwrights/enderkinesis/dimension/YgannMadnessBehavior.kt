package org.shipwrights.enderkinesis.dimension

import dev.architectury.event.EventResult
import dev.architectury.event.events.common.EntityEvent
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.sounds.SoundSource
import net.minecraft.util.Mth
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.monster.EnderMan
import net.minecraft.world.entity.player.Player
import org.shipwrights.enderkinesis.registry.EKEffects
import org.shipwrights.enderkinesis.util.onPlayerPostTick

/**
 * Active behaviours of the [EKEffects.YGANN_MADNESS] status effect, gated by amplifier.
 *
 * | Level (amp)   | Behaviour                                                              |
 * |---------------|------------------------------------------------------------------------|
 * | 2+ (amp ≥ 1)  | per-second chorus-fruit-style random teleport, 0.1% → 2.0% by level    |
 * | 3+ (amp ≥ 2)  | [WATER_DAMAGE] HP / s while in water                                   |
 * | 4+ (amp ≥ 3)  | nearby endermen become immediately hostile (no stare required)         |
 * | 5  (amp = 4)  | [PASSIVE_DAMAGE] HP / s passive, + spawns an enderman on death         |
 *
 * Rolls happen on a 20-tick cadence (once per second per player). The teleport chance is
 * interpreted as **per second** — at 2 % per *tick* the L5 player would teleport every
 * ~2 s on average, which is unplayable; per-second gives one teleport per ~50 s, reading
 * as occasional reality-flickers.
 *
 * [YgannMadnessDelirium] adds the blackout, swapped hotbar slots (3+), the stagger and the echo (4+).
 *
 * Application of the effect itself is handled by [YgannMadnessOnExit] on dimension exit.
 */
object YgannMadnessBehavior {

    /** L2 (amp 1) per-second teleport chance — 0.1 %. */
    private const val TELEPORT_CHANCE_MIN = 0.001
    /** L5 (amp 4) per-second teleport chance — 2.0 %. */
    private const val TELEPORT_CHANCE_MAX = 0.020
    /** ±N blocks horizontal/vertical search radius, matching [ChorusFruitItem]. */
    private const val TELEPORT_RANGE = 8.0
    /** Attempts to find a safe landing per teleport roll, matching [ChorusFruitItem]. */
    private const val TELEPORT_ATTEMPTS = 16

    /** HP per second of water-contact damage at L3+. */
    private const val WATER_DAMAGE = 1.0f
    /** HP per second of unconditional passive damage at L5. */
    private const val PASSIVE_DAMAGE = 1.0f
    /** Radius (blocks) scanned each second for endermen to force-aggro at L4+. */
    private const val ENDERMAN_AGGRO_RANGE = 32.0

    fun init() {
        onPlayerPostTick(::tickPlayer)
        YgannMadnessDelirium.init()
        EntityEvent.LIVING_DEATH.register(::onLivingDeath)
    }

    private fun tickPlayer(player: Player) {
        if (player !is ServerPlayer) return
        if (player.isSpectator) return
        val effect = player.getEffect(EKEffects.YGANN_MADNESS.get())
        if (effect == null) {
            YgannMadnessDelirium.clear(player)
            return
        }
        YgannMadnessDelirium.tickStagger(player)
        // 1 Hz cadence. tickCount is monotonic from spawn; modular sampling is cheaper than
        // an explicit per-player counter and produces a uniform 20-tick spacing.
        if (player.tickCount % 20 != 0) return

        val amp = effect.amplifier
        val level = player.serverLevel()

        if (amp >= 1 && player.random.nextDouble() < chanceForAmp(amp)) {
            tryRandomTeleport(player, level, amp)
        }
        YgannMadnessDelirium.rollSecond(player, amp)
        if (amp >= 2 && player.isInWater) {
            player.hurt(EKDamageSources.brink(player), WATER_DAMAGE)
        }
        // An enderman cannot hurt a Creative player; it would only crowd the player.
        if (amp >= 3 && !player.isCreative) {
            aggroEndermen(player, level)
        }
        if (amp >= 4) {
            player.hurt(EKDamageSources.brink(player), PASSIVE_DAMAGE)
        }
    }

    /**
     * Starts one server [event] on [player] now, at amplifier [amp], through the function its roll calls; the roll's
     * chance and gates do not apply. Returns false when the event found nothing to do.
     */
    fun fire(player: ServerPlayer, event: YgannMadnessEvent, amp: Int): Boolean {
        require(event.side == YgannMadnessEvent.Side.SERVER) { "not a server event: $event" }
        val level = player.serverLevel()
        return when (event) {
            YgannMadnessEvent.TELEPORT -> tryRandomTeleport(player, level, amp)
            YgannMadnessEvent.HOTBAR_SWAP -> YgannMadnessDelirium.swapHotbarSlots(player)
            YgannMadnessEvent.STAGGER -> YgannMadnessDelirium.startStagger(player)
            YgannMadnessEvent.FOOTSTEPS -> {
                YgannMadnessDelirium.sendEcho(player)
                true
            }
            YgannMadnessEvent.WATER_DAMAGE -> player.hurt(EKDamageSources.brink(player), WATER_DAMAGE)
            YgannMadnessEvent.PASSIVE_DAMAGE -> player.hurt(EKDamageSources.brink(player), PASSIVE_DAMAGE)
            YgannMadnessEvent.ENDERMAN_AGGRO -> aggroEndermen(player, level) > 0
            YgannMadnessEvent.DEATH_ENDERMAN -> spawnDeathEnderman(player)
            else -> false
        }
    }

    /** Linear interp amp 1 → amp 4 over [[TELEPORT_CHANCE_MIN], [TELEPORT_CHANCE_MAX]].
     *  Midpoints: amp 2 ≈ 0.73 %, amp 3 ≈ 1.37 %. */
    private fun chanceForAmp(amp: Int): Double {
        val capped = amp.coerceIn(1, 4)
        return TELEPORT_CHANCE_MIN +
            (capped - 1) * (TELEPORT_CHANCE_MAX - TELEPORT_CHANCE_MIN) / 3.0
    }

    /** Direct port of `ChorusFruitItem.finishUsingItem`'s teleport loop: 16 tries at ±8 in
     *  each axis, accept the first one that lands on something solid. */
    private fun tryRandomTeleport(player: ServerPlayer, level: ServerLevel, amp: Int): Boolean {
        val startX = player.x
        val startY = player.y
        val startZ = player.z
        // Vanilla chorus fruit dismounts first: a rider is moved back to the vehicle on the next
        // tick. If no landing is found, the player goes back on the vehicle, so a failed roll
        // does not push a player off a ship seat.
        val vehicle = player.vehicle
        if (vehicle != null) player.stopRiding()
        YgannMadnessDelirium.sendBlackout(player, amp)
        var teleported = false
        @Suppress("UnusedPrivateProperty") // A bounded loop that breaks early; detekt reads the counter as a property.
        for (i in 0 until TELEPORT_ATTEMPTS) {
            val x = startX + (player.random.nextDouble() - 0.5) * (TELEPORT_RANGE * 2.0)
            val y = Mth.clamp(
                startY + (player.random.nextInt(16) - 8).toDouble(),
                level.minBuildHeight.toDouble(),
                (level.minBuildHeight + level.logicalHeight - 1).toDouble(),
            )
            val z = startZ + (player.random.nextDouble() - 0.5) * (TELEPORT_RANGE * 2.0)
            if (player.randomTeleport(x, y, z, true)) {
                // Bystanders hear the chorus sound at both ends. The player hears lost_time from the blackout instead.
                level.playSound(
                    player, startX, startY, startZ,
                    SoundEvents.CHORUS_FRUIT_TELEPORT, SoundSource.PLAYERS, 1.0f, 1.0f,
                )
                player.playSound(SoundEvents.CHORUS_FRUIT_TELEPORT, 1.0f, 1.0f)
                player.resetFallDistance()
                YgannMadnessDelirium.wakeElsewhere(player)
                teleported = true
                break
            }
        }
        if (teleported) return true
        YgannMadnessDelirium.cancelBlackout(player)
        if (vehicle != null && vehicle.isAlive) player.startRiding(vehicle, true)
        return false
    }

    /** Forces nearby endermen onto the player as their target, bypassing the look-at-me
     *  trigger. Re-applied each second so endermen that drop the target via line-of-sight
     *  rules re-acquire it next pass. */
    private fun aggroEndermen(player: ServerPlayer, level: ServerLevel): Int {
        val bb = player.boundingBox.inflate(ENDERMAN_AGGRO_RANGE)
        val endermen = level.getEntitiesOfClass(EnderMan::class.java, bb)
        for (enderman in endermen) {
            if (enderman.target !== player) {
                enderman.target = player
            }
        }
        return endermen.size
    }

    /** L5 (amp 4) death penalty: spawn an enderman at the death position. Uses default
     *  construction (no `finalizeSpawn`/persistence) so it can despawn naturally if no
     *  players are around — clutter from repeated deaths isn't the goal, the immediate
     *  threat at respawn-time is. */
    private fun onLivingDeath(entity: LivingEntity, source: DamageSource): EventResult {
        if (entity !is ServerPlayer) return EventResult.pass()
        val effect = entity.getEffect(EKEffects.YGANN_MADNESS.get()) ?: return EventResult.pass()
        if (effect.amplifier < 4) return EventResult.pass()
        spawnDeathEnderman(entity)
        return EventResult.pass()
    }

    private fun spawnDeathEnderman(player: ServerPlayer): Boolean {
        val level = player.serverLevel()
        val enderman = EntityType.ENDERMAN.create(level) ?: return false
        enderman.moveTo(player.x, player.y, player.z, player.yRot, 0f)
        return level.addFreshEntity(enderman)
    }
}
