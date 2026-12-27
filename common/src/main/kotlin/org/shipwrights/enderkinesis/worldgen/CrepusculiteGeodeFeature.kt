package org.shipwrights.enderkinesis.worldgen

import org.shipwrights.enderkinesis.util.staticDebug // STATIC-DEBUG: strip
import com.mojang.serialization.Codec
import net.minecraft.core.BlockPos
import net.minecraft.server.TickTask
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.WorldGenRegion
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.WorldGenLevel
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.levelgen.feature.Feature
import net.minecraft.world.level.levelgen.feature.FeaturePlaceContext
import net.minecraft.world.level.levelgen.feature.configurations.NoneFeatureConfiguration
import org.shipwrights.enderkinesis.blockentity.CrepusculiteLatticeBlockEntity
import org.shipwrights.enderkinesis.compat.distanthorizons.DistantHorizonsCompat
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import kotlin.math.PI

/** Places one leaning crepusculite tear (W1..W8 at a random yaw) free in the void, then makes it a lattice ship. */
class CrepusculiteGeodeFeature(codec: Codec<NoneFeatureConfiguration>) : Feature<NoneFeatureConfiguration>(codec) {

    // C2ME runs features in parallel, so all scratch is local to the call.
    override fun place(ctx: FeaturePlaceContext<NoneFeatureConfiguration>): Boolean {
        val rng = ctx.random()
        val level = ctx.level()
        val origin = ctx.origin()
        val variants = LeaningTear.entries
        val variant = variants[rng.nextInt(variants.size)]
        val tear = buildLeaningTear(variant, rng.nextDouble() * 2 * PI, rng)
        if (tear.reach > MAX_REACH) return false
        val dx = origin.x - tear.anchor.x
        val dy = origin.y - tear.anchor.y
        val dz = origin.z - tear.anchor.z
        val cursor = BlockPos.MutableBlockPos()
        if (!fitsInAir(level, tear, dx, dy, dz, cursor)) return false

        val placed = HashSet<BlockPos>()
        for (i in tear.cells.indices) {
            val state = stateOf(tear.cells[i]) ?: continue
            cursor.set(dx + i % TEAR_GRID, dy + i / (TEAR_GRID * TEAR_GRID), dz + (i / TEAR_GRID) % TEAR_GRID)
            // No neighbour updates: glass and lattice must not react at gen time.
            level.setBlock(cursor, state, Block.UPDATE_CLIENTS)
            placed.add(cursor.immutable())
        }
        val center = BlockPos(dx + tear.lattice.x, dy + tear.lattice.y, dz + tear.lattice.z)
        // A ProtoChunk keeps only pending BE NBT, so the sea level is stamped in the deferred task.
        @Suppress("DEPRECATION") // WorldGenRegion.getLevel: the only path to the ServerLevel here in 1.20.1.
        val server: ServerLevel = (level as? WorldGenRegion)?.level ?: (level as? ServerLevel) ?: return true
        // A DH LOD chunk is never saved; assembling would force-load and shipify a far real chunk.
        if (DistantHorizonsCompat.isLodGeneration()) return true
        scheduleShipAssembly(server, placed, center, ASSEMBLY_ATTEMPTS)
        return true
    }

    // Any island or other feature in the way cancels the whole tear, so no partial tear stays.
    private fun fitsInAir(
        level: WorldGenLevel, tear: TearStructure, dx: Int, dy: Int, dz: Int, cursor: BlockPos.MutableBlockPos,
    ): Boolean {
        for (i in tear.cells.indices) {
            if (tear.cells[i] == TEAR_AIR && !tear.hollow[i]) continue
            cursor.set(dx + i % TEAR_GRID, dy + i / (TEAR_GRID * TEAR_GRID), dz + (i / TEAR_GRID) % TEAR_GRID)
            if (level.isOutsideBuildHeight(cursor) || !level.getBlockState(cursor).isAir) return false
        }
        return true
    }

    private fun stateOf(cell: Byte): BlockState? = when (cell) {
        TEAR_STONE -> Blocks.END_STONE.defaultBlockState()
        TEAR_ORE -> EKBlocks.CREPUSCULITE_ORE.get().defaultBlockState()
        TEAR_BLOCK -> EKBlocks.CREPUSCULITE_BLOCK.get().defaultBlockState()
        TEAR_GLASS -> EKBlocks.CREPUSCULITE_GLASS.get().defaultBlockState()
        TEAR_LATTICE -> EKBlocks.CREPUSCULITE_LATTICE.get().defaultBlockState()
        TEAR_LIGHT -> EKBlocks.CREPUSCULITE_LIGHTSTONE.get().defaultBlockState()
        else -> null
    }

    /**
     * Defer [ShipAssembler.assembleToShip] for the geode's exact block set onto the main thread.
     * The geode's chunk may not be a loaded `LevelChunk` when this runs (generated only as a
     * neighbour dependency, no player nearby), so rather than *waiting* for it — which loses the
     * race and abandons the geode as static blocks — we **force-load** the lattice's chunk to FULL
     * on the server thread, making assembly deterministic regardless of player proximity. A small
     * retry budget remains only for the rare case the chunk is still mid-pipeline. The
     * [TickTask] is the hand-off from the worldgen worker to the server thread, not a delay.
     */
    private fun scheduleShipAssembly(
        server: ServerLevel, blocks: Set<BlockPos>, latticePos: BlockPos, attemptsLeft: Int,
    ) {
        val ms = server.server
        ms.tell(TickTask(ms.tickCount + ASSEMBLY_DELAY_TICKS) {
            val cp = ChunkPos(latticePos)
            // Force the chunk to FULL on the server thread (loads/finishes it if needed), so the
            // lattice is readable even if no player is around to keep it ticketed.
            server.getChunk(cp.x, cp.z)
            if (server.getBlockState(latticePos).`is`(EKBlocks.CREPUSCULITE_LATTICE.get())) {
                try {
                    // Stamp the sea level on the (now real) BE *before* assembly so VS2 carries it
                    // through via the BE NBT — the lattice floats at its spawn Y, not a garbage
                    // unsettled-transform value.
                    val lattice = server.getBlockEntity(latticePos) as? CrepusculiteLatticeBlockEntity
                    lattice?.captureSeaLevel(latticePos.y + 0.5)
                    lattice?.parkForWorldgen()
                    val ship = ShipAssembler.assembleToShip(server, blocks)
                    // Far shipyard chunks do not tick, so a dynamic geode falls into the
                    // void. Only a parked lattice releases the ship on its first real tick.
                    if (lattice != null) {
                        staticDebug("CrepusculiteGeode.assemble", ship.id, true, null, ship.chunkClaimDimension) // STATIC-DEBUG: strip
                        ship.isStatic = true
                    }
                    org.shipwrights.enderkinesis.dimension.YgannDiscoveries.mark(
                        ms, ship.id, org.shipwrights.enderkinesis.dimension.YgannDiscoveries.KIND_GEODE,
                    )
                } catch (t: Throwable) {
                    LOG.error("[EK] geode ship assembly threw at {}", latticePos, t)
                }
                return@TickTask
            }
            if (attemptsLeft > 1) {
                // A TickTask is not a delay, so the retry waits real ticks first.
                org.shipwrights.enderkinesis.util.ServerTicks.runAfter(ms, ASSEMBLY_DELAY_TICKS) {
                    scheduleShipAssembly(server, blocks, latticePos, attemptsLeft - 1)
                }
            }
        })
    }

    private companion object {
        private val LOG = com.mojang.logging.LogUtils.getLogger()

        /** How many times to wait-and-retry the deferred ship assembly before giving up. */
        const val ASSEMBLY_ATTEMPTS = 20
        /** Ticks between assembly attempts — lets the geode's chunks finish generating. */
        const val ASSEMBLY_DELAY_TICKS = 10
        /** A feature may write only the 3x3 chunks around its origin chunk. */
        const val MAX_REACH = 16
    }
}
