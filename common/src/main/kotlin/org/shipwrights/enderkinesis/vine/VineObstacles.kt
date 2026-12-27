package org.shipwrights.enderkinesis.vine

import net.minecraft.core.BlockPos
import net.minecraft.core.SectionPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.Level
import net.minecraft.world.level.chunk.ChunkStatus
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.shapes.Shapes
import net.minecraft.world.phys.shapes.VoxelShape
import org.joml.Matrix4dc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.joml.primitives.AABBd
import org.valkyrienskies.mod.common.getShipsIntersecting
import kotlin.math.floor

/** Rule 2 cap on the ships that one route looks at. */
private const val MAX_SHIPS = 4
/** In blocks of a ship: a rope that is wide against the blocks of a tiny ship counts as this wide. */
private const val MAX_LOCAL_RADIUS = 1.0
/** How far a route can go from the straight line. */
private const val SHIP_MARGIN = 4.0
/** Contact at just the radius is free. */
private const val TOUCH = 1.0 - 1e-6

/** The solid blocks of the world and of the ships near a vine that is laid. [shapeAt] gives null for no block. */
internal class VineObstacles(private val shapeAt: (BlockPos) -> VoxelShape?) {
    private val toShip = arrayOfNulls<Matrix4dc>(MAX_SHIPS)
    private val shipScale = DoubleArray(MAX_SHIPS)
    private var ships = 0
    private val local = Vector3d()
    private val pos = BlockPos.MutableBlockPos()
    private val box = AABBd()

    fun forgetShips() {
        ships = 0
    }

    fun addShip(worldToShip: Matrix4dc, scale: Double) {
        if (ships >= MAX_SHIPS || scale <= 0.0) return
        toShip[ships] = worldToShip
        shipScale[ships++] = scale
    }

    /** Takes the ships near the line from [a] to [b]. */
    fun findShips(level: Level, a: Vector3dc, b: Vector3dc) {
        forgetShips()
        box.setMin(minOf(a.x(), b.x()) - SHIP_MARGIN, minOf(a.y(), b.y()) - SHIP_MARGIN, minOf(a.z(), b.z()) - SHIP_MARGIN)
        box.setMax(maxOf(a.x(), b.x()) + SHIP_MARGIN, maxOf(a.y(), b.y()) + SHIP_MARGIN, maxOf(a.z(), b.z()) + SHIP_MARGIN)
        for (ship in level.getShipsIntersecting(box)) addShip(ship.worldToShip, ship.transform.shipToWorldScaling.x())
    }

    /** True when a ball of [radius] at the world point [p] is in a block. */
    fun blocks(p: Vector3dc, radius: Double): Boolean {
        if (hits(p, radius)) return true
        for (i in 0 until ships) {
            toShip[i]!!.transformPosition(p, local)
            if (hits(local, minOf(radius / shipScale[i], MAX_LOCAL_RADIUS))) return true
        }
        return false
    }

    private fun hits(p: Vector3dc, radius: Double): Boolean {
        for (x in cell(p.x() - radius)..cell(p.x() + radius)) for (y in cell(p.y() - radius)..cell(p.y() + radius)) {
            for (z in cell(p.z() - radius)..cell(p.z() + radius)) {
                val shape = shapeAt(pos.set(x, y, z)) ?: continue
                if (shape.isEmpty) continue
                val dx = p.x() - x; val dy = p.y() - y; val dz = p.z() - z
                if (shape === Shapes.block()) {
                    if (near(dx, 0.0, 1.0) + near(dy, 0.0, 1.0) + near(dz, 0.0, 1.0) < radius * radius * TOUCH) return true
                } else if (shape.toAabbs().any { it.nearSq(dx, dy, dz) < radius * radius * TOUCH }) return true
            }
        }
        return false
    }

    private fun AABB.nearSq(x: Double, y: Double, z: Double): Double = near(x, minX, maxX) + near(y, minY, maxY) + near(z, minZ, maxZ)

    /** Squared distance from [v] to the span from [lo] to [hi]. */
    private fun near(v: Double, lo: Double, hi: Double): Double {
        val d = maxOf(lo - v, v - hi, 0.0)
        return d * d
    }

    private fun cell(v: Double): Int = floor(v).toInt()
}

/** The blocks that vine nodes collide with in [level]; a chunk that is not here has none. */
internal fun vineObstacles(level: Level): VineObstacles = VineObstacles { pos ->
    val x = SectionPos.blockToSectionCoord(pos.x)
    val z = SectionPos.blockToSectionCoord(pos.z)
    val chunk = if (level is ServerLevel) level.chunkSource.getChunkNow(x, z) else level.chunkSource.getChunk(x, z, ChunkStatus.FULL, false)
    val state = chunk?.getBlockState(pos)
    // VS gives leaves no collision, so a vine laid on them falls through.
    if (state == null || state.isAir || state.`is`(BlockTags.LEAVES)) null else state.getCollisionShape(level, pos)
}
