package org.shipwrights.enderkinesis.dimension

import dev.architectury.event.events.common.TickEvent
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.MobSpawnType
import org.shipwrights.enderkinesis.entity.VoidDrakeEntity
import org.shipwrights.enderkinesis.registry.EKEntities
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Spawns Void Drakes in open Abyss air near players. Biome spawners pick a height from the column heightmap, which in
 * the empty Abyss is the void floor, so the drakes would start beside the kill plane.
 */
object VoidDrakeSpawner {

    fun init() {
        TickEvent.SERVER_LEVEL_POST.register(::tickLevel)
    }

    private fun tickLevel(level: ServerLevel) {
        if (level.dimension() != YgannAbyss.LEVEL_KEY || level.gameTime % SPAWN_PERIOD != 0L) return
        for (player in level.players()) {
            if (!player.isSpectator) trySpawnNear(level, player)
        }
    }

    private fun trySpawnNear(level: ServerLevel, player: ServerPlayer) {
        if (level.random.nextFloat() > SPAWN_CHANCE) return
        val near = level.getEntitiesOfClass(VoidDrakeEntity::class.java, player.boundingBox.inflate(COUNT_RADIUS))
        if (near.size >= MAX_NEAR_PLAYER) return
        val angle = level.random.nextDouble() * 2 * PI
        val distance = MIN_DIST + level.random.nextDouble() * (MAX_DIST - MIN_DIST)
        val x = player.x + cos(angle) * distance
        val z = player.z + sin(angle) * distance
        val y = (player.y + MIN_RISE + level.random.nextDouble() * (MAX_RISE - MIN_RISE))
            .coerceIn(level.minBuildHeight + FLOOR_MARGIN, level.maxBuildHeight - CEILING_MARGIN)
        val pos = BlockPos.containing(x, y, z)
        // An entity added to an unloaded section is hidden, and the count above would not see it.
        if (!level.isPositionEntityTicking(pos)) return
        val drake = EKEntities.VOID_DRAKE.get().create(level) ?: return
        drake.moveTo(x, y, z, level.random.nextFloat() * FULL_TURN, 0f)
        if (!level.noCollision(drake)) return
        drake.finalizeSpawn(level, level.getCurrentDifficultyAt(pos), MobSpawnType.NATURAL, null, null)
        level.addFreshEntity(drake)
    }

    private const val SPAWN_PERIOD = 400L
    private const val SPAWN_CHANCE = 0.25f
    private const val COUNT_RADIUS = 96.0
    private const val MAX_NEAR_PLAYER = 3
    private const val MIN_DIST = 40.0
    private const val MAX_DIST = 72.0
    private const val MIN_RISE = -8.0
    private const val MAX_RISE = 16.0
    private const val FLOOR_MARGIN = 32.0
    private const val CEILING_MARGIN = 8.0
    private const val FULL_TURN = 360f
}
