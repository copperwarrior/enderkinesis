@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.Mth
import net.minecraft.world.level.levelgen.Heightmap
import org.joml.Vector3d
import org.joml.Vector3dc
import org.joml.primitives.AABBd
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Finds land for a drake, a little each tick, and never gives up: first the [preferredShip] (the ship the owner fell
 * from), then the loaded upright ships, nearest first, in a box that doubles in size up to [MAX_RANGE], each scanned over
 * its whole hull for the deck cell nearest the drake. Only when no ship has one, the world surface in rings out to
 * [WORLD_RANGE]. Then it starts over, as ships move.
 * One instance per goal; server thread only.
 */
internal class VoidDrakeLandSearch {
    var preferredShip = NO_SHIP

    /** Land points that are never taken, such as ones a drake failed to reach; null for none. */
    var rejects: VoidDrakeSeatRejects? = null

    /** Free cells a land point needs over it: the drake, and a rider when it carries one. */
    var headroom = DEFAULT_HEADROOM

    /** The found land: its ship, or [NO_SHIP] for world ground, and its feet point in that frame. */
    val targetShip: Long get() = if (spotOnShip) spot.shipId else NO_SHIP
    val targetLocal: Vector3dc get() = spot.local

    private val spot = ShipPoint()
    private var spotOnShip = false
    private var found = false
    private var bestSq = Double.MAX_VALUE
    private var range = START_RANGE
    private var phase = PHASE_PREFERRED
    // The ship being scanned, and the next column of its coarse grid.
    private var scanShip = NO_SHIP
    private var col = 0
    private val queue = LongArray(MAX_QUEUE)
    private val queueDist = DoubleArray(MAX_QUEUE)
    private val scanBox = AABBd()
    private var queued = 0
    private var queueAt = 0
    private val seen = LongArray(MAX_SEEN)
    private var seenCount = 0
    private var ring = 0
    private var ringIndex = 0
    private var originX = 0
    private var originZ = 0
    private val local = Vector3d()
    private val world = Vector3d()
    private val up = Vector3d()
    private val cursor = BlockPos.MutableBlockPos()
    private val cell = BlockPos.MutableBlockPos()

    fun reset() {
        found = false
        bestSq = Double.MAX_VALUE
        range = START_RANGE
        phase = PHASE_PREFERRED
        scanShip = NO_SHIP
        col = 0
        queued = 0
        queueAt = 0
        seenCount = 0
        ring = 0
        ringIndex = 0
    }

    /** The land point in the world this tick, or null while none is known; see [guide] for where to fly meanwhile. */
    fun step(level: ServerLevel, drake: VoidDrakeEntity): Vector3d? {
        var budget = COLUMNS_PER_TICK
        // Each pass uses budget or moves on a phase, so the loop ends; the pass cap is a second bound.
        var passes = 0
        while (budget > 0 && phase != PHASE_DONE && passes++ < MAX_PASSES) budget = advance(level, drake, budget)
        if (!found) return null
        if (spotOnShip && spot.resolve(level) == null) {
            reset()
            return null
        }
        return spot.world
    }

    /** Where to fly while nothing is found: over the middle of the preferred ship, or null to hold. */
    fun guide(level: ServerLevel, out: Vector3d): Vector3d? {
        if (preferredShip == NO_SHIP) return null
        val box = level.shipObjectWorld.loadedShips.getById(preferredShip)?.worldAABB ?: return null
        return out.set((box.minX() + box.maxX()) * HALF, box.maxY() + GUIDE_ABOVE, (box.minZ() + box.maxZ()) * HALF)
    }

    private fun advance(level: ServerLevel, drake: VoidDrakeEntity, budget: Int): Int = when (phase) {
        PHASE_PREFERRED -> {
            if (scanShip == NO_SHIP) {
                markSeen(preferredShip)
                beginShip(preferredShip)
            }
            val left = scanShipColumns(level, drake, budget)
            if (scanShip == NO_SHIP) phase = if (found) PHASE_DONE else PHASE_QUERY
            left
        }
        PHASE_QUERY -> {
            queryShips(level, drake)
            phase = PHASE_SHIPS
            budget - 1
        }
        PHASE_SHIPS -> {
            if (scanShip == NO_SHIP) {
                if (queueAt < queued) {
                    beginShip(queue[queueAt++])
                } else if (found) {
                    phase = PHASE_DONE
                } else if (range < MAX_RANGE) {
                    range *= 2.0
                    phase = PHASE_QUERY
                } else {
                    // World ground only once no loaded ship in reach has a deck to land on, once per cycle.
                    originX = Math.floor(drake.x).toInt()
                    originZ = Math.floor(drake.z).toInt()
                    ring = 0
                    ringIndex = 0
                    phase = PHASE_WORLD
                }
            }
            if (scanShip != NO_SHIP) scanShipColumns(level, drake, budget) else budget - 1
        }
        PHASE_WORLD -> scanWorldColumns(level, drake, budget)
        else -> 0
    }

    private fun beginShip(id: Long) {
        scanShip = id
        col = 0
    }

    private fun markSeen(id: Long) {
        if (id != NO_SHIP && seenCount < MAX_SEEN) seen[seenCount++] = id
    }

    private fun wasSeen(id: Long): Boolean {
        for (i in 0 until seenCount) if (seen[i] == id) return true
        return false
    }

    /**
     * Queues the nearest [MAX_QUEUE] upright LOADED ships in the drake's box of half-size [range] that were not scanned
     * yet, nearest first. The all-ships query also lists unloaded ships, which have no blocks to land on and could fill
     * the queue before the loaded ones.
     */
    private fun queryShips(level: ServerLevel, drake: VoidDrakeEntity) {
        queued = 0
        queueAt = 0
        val b = drake.boundingBox
        scanBox.setMin(b.minX - range, b.minY - range, b.minZ - range).setMax(b.maxX + range, b.maxY + range, b.maxZ + range)
        for (ship in level.shipObjectWorld.loadedShips.getIntersecting(scanBox, level.dimensionId)) {
            if (wasSeen(ship.id) || !upright(ship)) continue
            val box = ship.worldAABB
            val dx = drake.x - drake.x.coerceIn(box.minX(), box.maxX())
            val dy = drake.y - drake.y.coerceIn(box.minY(), box.maxY())
            val dz = drake.z - drake.z.coerceIn(box.minZ(), box.maxZ())
            insertByDistance(ship.id, dx * dx + dy * dy + dz * dz)
        }
        for (i in 0 until queued) markSeen(queue[i])
    }

    /** Keeps the queue sorted by distance; when full, a nearer ship pushes out the farthest. */
    private fun insertByDistance(id: Long, d: Double) {
        if (queued == MAX_QUEUE && d >= queueDist[queued - 1]) return
        var i = if (queued < MAX_QUEUE) queued++ else queued - 1
        while (i > 0 && queueDist[i - 1] > d) {
            queue[i] = queue[i - 1]
            queueDist[i] = queueDist[i - 1]
            i--
        }
        queue[i] = id
        queueDist[i] = d
    }

    private fun upright(ship: Ship): Boolean {
        ship.transform.shipToWorldRotation.transform(up.set(0.0, 1.0, 0.0))
        return up.y >= MIN_UPRIGHT
    }

    /**
     * Scans [scanShip]'s whole box on a grid of at most [GRID] x [GRID] columns (every column for small ships) for the
     * deck cell nearest the drake. Returns the budget left; clears [scanShip] when the ship is done or gone.
     */
    private fun scanShipColumns(level: ServerLevel, drake: VoidDrakeEntity, budget: Int): Int {
        val ship = level.shipObjectWorld.loadedShips.getById(scanShip)
        val box = ship?.shipAABB
        if (ship == null || box == null || !upright(ship)) {
            scanShip = NO_SHIP
            return budget - 1
        }
        val sizeX = box.maxX() - box.minX()
        val sizeZ = box.maxZ() - box.minZ()
        val stepX = Math.max(1, (sizeX + GRID - 1) / GRID)
        val stepZ = Math.max(1, (sizeZ + GRID - 1) / GRID)
        val nx = (sizeX + stepX - 1) / stepX
        val nz = (sizeZ + stepZ - 1) / stepZ
        var left = budget
        while (left > 0 && col < nx * nz) {
            val x = box.minX() + (col % nx) * stepX
            val z = box.minZ() + (col / nx) * stepZ
            col++
            left--
            val feet = level.topFeetY(x, z, box.maxY() - 1, box.minY(), cursor, headroom)
            if (feet == Int.MIN_VALUE) continue
            local.set(x + HALF, feet.toDouble(), z + HALF)
            ship.transform.shipToWorld.transformPosition(local, world)
            take(world.distanceSquared(drake.x, drake.y, drake.z), ship.id, local, world)
        }
        if (col >= nx * nz) scanShip = NO_SHIP
        return left
    }

    /** World surface in square rings around the drake, out to [range]; then the range doubles and ships are asked again. */
    private fun scanWorldColumns(level: ServerLevel, drake: VoidDrakeEntity, budget: Int): Int {
        var left = budget
        val rings = (Math.min(range, WORLD_RANGE) / RING_STEP).toInt()
        while (left > 0) {
            if (ring > rings) {
                endCycle()
                return left
            }
            val side = if (ring == 0) 0 else ringIndex / (2 * ring)
            val off = if (ring == 0) 0 else ringIndex % (2 * ring)
            val gx = when (side) { 0 -> -ring + off; 1 -> ring; 2 -> ring - off; else -> -ring }
            val gz = when (side) { 0 -> -ring; 1 -> -ring + off; 2 -> ring; else -> ring - off }
            column(level, drake, originX + gx * RING_STEP, originZ + gz * RING_STEP)
            left--
            ringIndex++
            if (ringIndex >= Math.max(1, 8 * ring)) {
                ringIndex = 0
                ring++
            }
        }
        return left
    }

    private fun endCycle() {
        if (found) {
            phase = PHASE_DONE
            return
        }
        // Nothing anywhere in reach: start over, as ships move and chunks load.
        val keep = preferredShip
        reset()
        preferredShip = keep
    }

    private fun column(level: ServerLevel, drake: VoidDrakeEntity, x: Int, z: Int) {
        if (!level.hasChunk(x shr 4, z shr 4)) return
        val top = level.getHeight(Heightmap.Types.MOTION_BLOCKING_NO_LEAVES, x, z)
        if (top <= level.minBuildHeight) return
        cell.set(x, top, z)
        if (!level.standable(cell, cursor) || !level.clearAbove(x, top, z, headroom, cursor)) return
        if (!level.getFluidState(cursor.set(x, top - 1, z)).isEmpty) return
        // Leaves over the spot would close the way down from above; the open sky must reach the feet.
        if (level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, z) != top) return
        local.set(x + HALF, top.toDouble(), z + HALF)
        take(local.distanceSquared(drake.x, drake.y, drake.z), NO_SHIP, local, local)
    }

    private fun take(dSq: Double, shipId: Long, localPoint: Vector3d, worldPoint: Vector3d) {
        if (dSq >= bestSq) return
        val skip = rejects
        if (skip != null && skip.contains(shipId, Mth.floor(localPoint.x), Mth.floor(localPoint.y), Mth.floor(localPoint.z))) return
        bestSq = dSq
        found = true
        spotOnShip = shipId != NO_SHIP
        spot.shipId = shipId
        spot.local.set(localPoint)
        spot.world.set(worldPoint)
    }

    companion object {
        const val NO_SHIP = Long.MIN_VALUE
        const val DEFAULT_HEADROOM = 2
        private const val PHASE_PREFERRED = 0
        private const val PHASE_QUERY = 1
        private const val PHASE_SHIPS = 2
        private const val PHASE_WORLD = 3
        private const val PHASE_DONE = 4
        private const val COLUMNS_PER_TICK = 96
        private const val MAX_PASSES = 16
        /** A ship's box is scanned on at most this many columns a side. */
        private const val GRID = 24
        private const val START_RANGE = 32.0
        private const val MAX_RANGE = 2048.0
        private const val MAX_QUEUE = 32
        private const val MAX_SEEN = 128
        private const val RING_STEP = 4
        /** World ground is looked for this far out at most: past it, the chunks are not loaded around a lone drake. */
        private const val WORLD_RANGE = 128.0
        private const val MIN_UPRIGHT = 0.85
        private const val GUIDE_ABOVE = 4.0
        private const val HALF = 0.5
    }
}
