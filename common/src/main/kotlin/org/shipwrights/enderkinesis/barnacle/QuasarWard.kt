package org.shipwrights.enderkinesis.barnacle

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.chunk.ChunkStatus
import net.minecraft.world.level.chunk.LevelChunk
import org.shipwrights.enderkinesis.blockentity.YgannBarnacleBlockEntity
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.mod.common.getShipManagingPos

/**
 * The ward of a Quasar of Purity is its whole ship hull: the spreader puts no new barnacle
 * on that hull, and the Quasar disintegrates the barnacles on it.
 */
object QuasarWard {

    /** Inclusive chunk span of a hull box; shipyard chunks in it belong to that ship only. */
    data class ChunkSpan(val minX: Int, val minZ: Int, val maxX: Int, val maxZ: Int)

    fun hullChunkSpan(minX: Int, minZ: Int, maxX: Int, maxZ: Int): ChunkSpan =
        ChunkSpan(minX shr 4, minZ shr 4, maxX shr 4, maxZ shr 4)

    /** One pulse each [PURGE_INTERVAL] ticks, staggered by position so Quasars do not pulse together. */
    fun isPurgePulse(gameTime: Long, posLong: Long): Boolean =
        (gameTime + (posLong and PURGE_STAGGER_MASK)) % PURGE_INTERVAL == 0L

    /** Visits each block entity in loaded chunks of [span]; stops when [visit] returns false. */
    inline fun forEachBlockEntity(level: ServerLevel, span: ChunkSpan, visit: (BlockEntity) -> Boolean) {
        for (cx in span.minX..span.maxX) {
            for (cz in span.minZ..span.maxZ) {
                val chunk = level.getChunk(cx, cz, ChunkStatus.FULL, false) as? LevelChunk ?: continue
                for (be in chunk.blockEntities.values) {
                    if (!visit(be)) return
                }
            }
        }
    }

    fun hullSpan(ship: Ship): ChunkSpan? {
        val aabb = ship.shipAABB ?: return null
        return hullChunkSpan(aabb.minX(), aabb.minZ(), aabb.maxX(), aabb.maxZ())
    }

    /** The barnacle on the Quasar's own hull nearest to [quasar], or null when the hull is clean or the Quasar is not on a ship. */
    fun nearestWardedBarnacle(level: ServerLevel, quasar: BlockPos): BlockPos? {
        val ship = level.getShipManagingPos(quasar) ?: return null
        val span = hullSpan(ship) ?: return null
        var best: BlockPos? = null
        var bestDist = Double.MAX_VALUE
        forEachBlockEntity(level, span) { be ->
            if (be is YgannBarnacleBlockEntity && !be.isRemoved) {
                val d = be.blockPos.distSqr(quasar)
                if (d < bestDist) {
                    bestDist = d
                    best = be.blockPos
                }
            }
            true
        }
        return best
    }

    const val PURGE_INTERVAL = 20L
    private const val PURGE_STAGGER_MASK = 15L
}
