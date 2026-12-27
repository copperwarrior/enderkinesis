package org.shipwrights.enderkinesis.dimension

import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import dev.architectury.event.events.common.TickEvent
import net.minecraft.core.BlockPos
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundSource
import net.minecraft.util.RandomSource
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.chunk.LevelChunk
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.valkyrienskies.mod.api.isBlockInShipyard
import org.shipwrights.enderkinesis.registry.EKSounds
import org.valkyrienskies.mod.common.getLoadedShipManagingPos
import org.valkyrienskies.core.api.util.GameTickOnly

/**
 * Second line after [YgannAbyssGuard]: removes strays that skip block-place events (`/setblock`, pistons, fluids, mods).
 * A stray outside the ticking range stays until a player comes near.
 */
@OptIn(GameTickOnly::class)
object YgannAbyssBlockSweeper {

    /** Voxels sampled per non-air section per tick — vanilla's `random_tick_speed = 3`. */
    private const val RANDOM_TICK_SPEED = 3

    // Scratch for [sweep], which runs each tick. Server thread only.
    private val visited = LongOpenHashSet()
    private val chunkProbe = BlockPos.MutableBlockPos()

    fun init() {
        onServerLevelPostTick(TickEvent.ServerLevelTick { level ->
            if (level.dimension() == YgannAbyss.LEVEL_KEY) sweep(level)
        })
    }

    private fun sweep(level: ServerLevel) {
        val players = level.players()
        if (players.isEmpty()) return                     // no players → no ticking range
        val rng = level.random
        visited.clear()
        val playerList = level.server.playerList
        // Vanilla ticks blocks one chunk past the simulation distance.
        val radius = minOf(playerList.viewDistance, playerList.simulationDistance + 1)
        for (i in players.indices) {
            val player = players[i]
            val cx = player.blockX shr 4
            val cz = player.blockZ shr 4
            for (dx in -radius..radius) for (dz in -radius..radius) {
                val ccx = cx + dx; val ccz = cz + dz
                val packed = ChunkPos.asLong(ccx, ccz)
                if (!visited.add(packed) || !level.shouldTickBlocksAt(packed)) continue
                val chunk = level.chunkSource.getChunkNow(ccx, ccz) ?: continue
                sweepChunk(level, chunk, rng)
            }
        }
    }

    private fun sweepChunk(level: ServerLevel, chunk: LevelChunk, rng: RandomSource) {
        // Whole-chunk shortcut: every block inside a VS2 shipyard chunk is, by definition,
        // a legitimate ship block — no need to look at individual voxels.
        chunkProbe.set(chunk.pos.minBlockX + 8, level.minBuildHeight + 1, chunk.pos.minBlockZ + 8)
        if (level.isBlockInShipyard(chunkProbe)) return

        val minSection = level.minSection
        val sections = chunk.sections
        val minBlockX = chunk.pos.minBlockX
        val minBlockZ = chunk.pos.minBlockZ
        for (i in sections.indices) {
            val section = sections[i]
            if (section.hasOnlyAir()) continue
            val baseY = (minSection + i) * 16
            repeat(RANDOM_TICK_SPEED) {
                val lx = rng.nextInt(16)
                val ly = rng.nextInt(16)
                val lz = rng.nextInt(16)
                val state = section.getBlockState(lx, ly, lz)
                if (state.isAir) return@repeat
                val pos = BlockPos(minBlockX + lx, baseY + ly, minBlockZ + lz)
                if (level.getLoadedShipManagingPos(pos) != null) return@repeat
                destroyStray(level, pos)
            }
        }
    }

    private fun destroyStray(level: ServerLevel, pos: BlockPos) {
        // [Level.removeBlock] is the WRONG primitive here: it preserves any fluid state at
        // the position by calling `setBlock(pos, fluidState.createLegacyBlock(), …)`. For a
        // water/lava source the fluid state IS that water/lava, so removeBlock resolves to
        // "set water to water" — a no-op. We were emitting the particle burst and then the
        // fluid stayed put. Force the block straight to air so it works for both fluids and
        // solids.
        level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_ALL)
        // Same FX as [YgannAbyssGuard.onPlace]'s rejection so placement-blocked and
        // sweep-destroyed strays read as the same dimension behaviour.
        level.sendParticles(
            ParticleTypes.PORTAL,
            pos.x + 0.5, pos.y + 0.5, pos.z + 0.5,
            24, 0.4, 0.4, 0.4, 0.6,
        )
        level.playSound(
            null, pos,
            EKSounds.YGANN_REJECT.get(), SoundSource.BLOCKS,
            1f, 1f,
        )
    }
}
