package org.shipwrights.enderkinesis.block

import net.minecraft.core.BlockPos
import net.minecraft.core.particles.SimpleParticleType
import net.minecraft.util.RandomSource
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape
import org.shipwrights.enderkinesis.registry.EKParticles

/**
 * Sselith Lantern. Sitting-on-the-bottom-only variant — there is no hanging
 * form (unlike vanilla [Blocks.LANTERN]), so we don't carry the `hanging`
 * blockstate property or the side-mounted AABB at all. Decorative lantern
 * the Sselith chunk generator places everywhere it would otherwise drop a
 * vanilla lantern.
 *
 * Light emission and durability come from the [Properties] the caller hands
 * in; support and shape come from [StandingLanternBlock].
 */
class SselithLanternBlock(properties: Properties) : StandingLanternBlock(properties, SHAPE) {

    /** Sselith Bookmoths — a small cluster of warm-yellow pixel particles that
     *  flicker and flutter around the lantern. Driven directly off
     *  [animateTick] so the moths track the client's standard random-block
     *  visit budget instead of needing a separate world scanner. The 1-in-N
     *  roll plus the engine's own per-block visit rate yields ~1 spawn every
     *  few seconds per visible lantern. */
    override fun animateTick(state: BlockState, level: Level, pos: BlockPos, random: RandomSource) {
        if (random.nextInt(BOOKMOTH_SPAWN_DENOM) != 0) return
        val rng = random
        val spawnX = pos.x + 0.5 + (rng.nextDouble() - 0.5) * BOOKMOTH_SPAWN_RADIUS_XZ
        val spawnY = pos.y + 0.6 + (rng.nextDouble() - 0.5) * BOOKMOTH_SPAWN_RADIUS_Y
        val spawnZ = pos.z + 0.5 + (rng.nextDouble() - 0.5) * BOOKMOTH_SPAWN_RADIUS_XZ
        // The xd/yd/zd slots carry the source lantern's block coords — the moth
        // constructor reads them via the Provider and queries the level for the
        // lantern's actual VoxelShape sub-AABBs to use as no-fly volumes. Safe
        // to repurpose because the particle overrides its own velocity to zero
        // in the constructor.
        level.addParticle(
            EKParticles.SSELITH_BOOKMOTH.get() as SimpleParticleType,
            spawnX, spawnY, spawnZ,
            pos.x.toDouble(), pos.y.toDouble(), pos.z.toDouble(),
        )
    }

    companion object {
        // Body and top plate only: VS2 makes a block with more boxes a full cube.
        internal val SHAPE: VoxelShape = Shapes.or(
            Block.box(5.0, 0.0, 5.0, 11.0, 12.0, 11.0),
            Block.box(2.0, 11.0, 2.0, 14.0, 13.0, 14.0),
        )

        /** 1-in-N roll per animate-tick visit. The engine selects ~667 random
         *  blocks/tick within ~16 blocks of the player, so an N of 8 yields
         *  a steady-state cluster of a few moths per visible lantern. */
        private const val BOOKMOTH_SPAWN_DENOM: Int = 8

        /** Half-extents of the moth spawn box around the lantern centre. */
        private const val BOOKMOTH_SPAWN_RADIUS_XZ: Double = 0.9
        private const val BOOKMOTH_SPAWN_RADIUS_Y: Double = 0.7
    }
}
