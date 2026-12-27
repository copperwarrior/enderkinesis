package org.shipwrights.enderkinesis.vine

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.phys.BlockHitResult
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.joml.Vector3dc
import org.joml.primitives.AABBdc
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

private const val LINE_EPS = 1e-9
/** A line that starts on a block face starts this far on, so the block that it leaves does not stop it. */
private const val LEAVE_FACE = 0.02

/** What a line in the world meets first: a block, or with a null [ground] the edge of the loaded chunks. */
private class LineEnd(val ground: StrikeGround?)

/** The blocks round one captured [ship], read where they are loaded; no look loads or makes a chunk. */
@OptIn(GameTickOnly::class)
internal class ShipStrikeField(private val level: ServerLevel, private val ship: ServerShip) : StrikeField {
    private val centre = Vector3d()
    /** The other ships near enough for a vine: a vine can hold on to their blocks as to the ground. */
    private val others: List<ServerShip>

    init {
        val box = requireNotNull(ship.shipAABB) { "Ship ${ship.id} has no blocks" }
        centre.set((box.minX() + box.maxX()) * 0.5, (box.minY() + box.maxY()) * 0.5, (box.minZ() + box.maxZ()) * 0.5)
        ship.shipToWorld.transformPosition(centre)
        others = level.shipObjectWorld.loadedShips.filter {
            it.id != ship.id && it.chunkClaimDimension == level.dimensionId && it.worldAABB.distanceSquared(centre) <= STRIKE_REACH * STRIKE_REACH
        }
    }

    override fun hull(from: Vector3dc, to: Vector3dc): HullHit? {
        val hit = level.traceShip(ship, from, to) ?: return null
        val pos = hit.blockPos
        val box = level.getBlockState(pos).getCollisionShape(level, pos).bounds()
        return HullHit(
            level.latchPoint(hit, ship.id), hit.direction,
            Vector3d(pos.x + box.minX, pos.y + box.minY, pos.z + box.minZ), Vector3d(pos.x + box.maxX, pos.y + box.maxY, pos.z + box.maxZ),
        )
    }

    override fun isClear(from: Vector3dc, to: Vector3dc): Boolean {
        val start = ship.shipToWorld.transformPosition(from, Vector3d())
        val end = ship.shipToWorld.transformPosition(to, Vector3d())
        val length = start.distance(end)
        if (length <= LEAVE_FACE) return true
        return firstOutside(start.lerp(end, LEAVE_FACE / length), end) == null
    }

    /** The first block from the ship's centre along the world [direction], or null when none is in range. */
    fun ground(direction: Vector3dc): StrikeGround? = firstOutside(centre, Vector3d(centre).fma(STRIKE_RANGE, direction))?.ground

    /** The first block of the world or of another ship on the line. The world grid holds no ship blocks, so the captured ship is not there. */
    private fun firstOutside(from: Vector3dc, to: Vector3dc): LineEnd? {
        val hit = level.traceWorld(from, to)
        var best = when {
            hit == null -> null
            hit.type == HitResult.Type.MISS -> LineEnd(null)
            else -> level.latchPoint(hit, null).let { LineEnd(StrikeGround(it, it.local)) }
        }
        var bestAt = hit?.location?.let { from.distance(it.x, it.y, it.z) } ?: Double.POSITIVE_INFINITY
        for (other in others) {
            val fromShip = other.worldToShip.transformPosition(from, Vector3d())
            val toShip = other.worldToShip.transformPosition(to, Vector3d())
            val shipHit = level.traceShip(other, fromShip, toShip) ?: continue
            val at = shipHit.location.let { other.shipToWorld.transformPosition(Vector3d(it.x, it.y, it.z)) }.distance(from)
            if (at >= bestAt) continue
            bestAt = at
            val anchor = level.latchPoint(shipHit, other.id)
            best = LineEnd(StrikeGround(anchor, other.shipToWorld.transformPosition(anchor.local, Vector3d())))
        }
        return best
    }
}

private fun AABBdc.distanceSquared(p: Vector3dc): Double {
    val x = max(0.0, max(minX() - p.x(), p.x() - maxX()))
    val y = max(0.0, max(minY() - p.y(), p.y() - maxY()))
    val z = max(0.0, max(minZ() - p.z(), p.z() - maxZ()))
    return x * x + y * y + z * z
}

/** The point of [hit] where a vine holds on, snapped as a placed vine end is. The hit is in the frame of its block. */
private fun ServerLevel.latchPoint(hit: BlockHitResult, shipId: Long?): VinePoint {
    val snapped = snapToShapeAnchor(hit.blockPos, hit.direction, hit.location)
    return VinePoint(hit.blockPos, Vector3d(snapped.x, snapped.y, snapped.z), shipId)
}

/** The first world block with a collision shape on the line; a miss result where the line leaves the loaded chunks. */
private fun ServerLevel.traceWorld(from: Vector3dc, to: Vector3dc): BlockHitResult? = traceBlocks(from, to) { pos ->
    // Nothing is above or below the build height, and the line can come back in.
    if (isOutsideBuildHeight(pos) || isLoaded(pos)) null
    else BlockHitResult.miss(Vec3(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5), Direction.UP, pos.immutable())
}

/** The first block of [ship] on the shipyard line. A line through empty shipyard loads chunks, so it is cut to the ship's box. */
@OptIn(GameTickOnly::class)
private fun ServerLevel.traceShip(ship: ServerShip, from: Vector3dc, to: Vector3dc): BlockHitResult? {
    val box = ship.shipAABB ?: return null
    val start = Vector3d(from)
    val end = Vector3d(to)
    val boxMin = Vector3d(box.minX() - 1.0, box.minY() - 1.0, box.minZ() - 1.0)
    val boxMax = Vector3d(box.maxX() + 1.0, box.maxY() + 1.0, box.maxZ() + 1.0)
    return if (clipToBox(start, end, boxMin, boxMax)) traceBlocks(start, end) { null } else null
}

/** The first loaded block with a collision shape on the line, or the first result of [stop]. Fluids have no such shape. */
private inline fun ServerLevel.traceBlocks(from: Vector3dc, to: Vector3dc, crossinline stop: (BlockPos) -> BlockHitResult?): BlockHitResult? {
    val fromV = Vec3(from.x(), from.y(), from.z())
    val toV = Vec3(to.x(), to.y(), to.z())
    // The traversal hands out one mutable pos.
    val hit = BlockGetter.traverseBlocks<BlockHitResult?, ServerLevel>(fromV, toV, this, { level, pos ->
        stop(pos) ?: if (!level.isLoaded(pos)) null else {
            val state = level.getBlockState(pos)
            if (state.isAir) null else state.getCollisionShape(level, pos).clip(fromV, toV, pos)
        }
    }, { null }) ?: return null
    return hit.withPosition(hit.blockPos.immutable())
}

/** Cuts the segment [from]..[to] to the box [boxMin]..[boxMax] in place; false when it misses the box. */
internal fun clipToBox(from: Vector3d, to: Vector3d, boxMin: Vector3dc, boxMax: Vector3dc): Boolean {
    var t0 = 0.0
    var t1 = 1.0
    for (axis in 0..2) {
        val a = from.get(axis); val b = to.get(axis)
        val lo = boxMin.get(axis); val hi = boxMax.get(axis)
        val delta = b - a
        if (abs(delta) < LINE_EPS) {
            if (a < lo || a > hi) return false
            continue
        }
        var e0 = (lo - a) / delta
        var e1 = (hi - a) / delta
        if (e0 > e1) { val t = e0; e0 = e1; e1 = t }
        t0 = max(t0, e0)
        t1 = min(t1, e1)
        if (t0 > t1) return false
    }
    val sx = from.x; val sy = from.y; val sz = from.z
    from.set(sx + (to.x - sx) * t0, sy + (to.y - sy) * t0, sz + (to.z - sz) * t0)
    to.set(sx + (to.x - sx) * t1, sy + (to.y - sy) * t1, sz + (to.z - sz) * t1)
    return true
}
