package org.shipwrights.enderkinesis.entity

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.util.colliderClip

/**
 * A flying drake's way down onto a top surface: it climbs until the way to a point over the target is clear, crosses at
 * that height, then comes straight down. One instance per goal; server thread only.
 */
internal class VoidDrakeApproach {
    private var halfWidth = 0.0
    private var height = 0.0
    private var rows = 1

    /** The moving box over the drake's feet: the drake, and its rider when it carries one. */
    fun setBox(halfWidth: Double, height: Double) {
        this.halfWidth = halfWidth
        this.height = height
        rows = Math.min(MAX_ROWS, Math.ceil((height - 2 * SKIN) / ROW_GAP).toInt() + 1)
    }

    /**
     * Sets [out] to the next point to fly to for landing at ([tx], [ty], [tz]), crossing [cruiseAbove] over it; the climb
     * stops [MAX_CLIMB] over the target. Returns [out].
     */
    @Suppress("LongParameterList") // A drake, a target, the cruise height and the result.
    fun waypoint(
        level: ServerLevel, drake: VoidDrakeEntity, tx: Double, ty: Double, tz: Double, cruiseAbove: Double, out: Vector3d,
    ): Vector3d {
        val dx = tx - drake.x
        val dz = tz - drake.z
        val flatSq = dx * dx + dz * dz
        if (flatSq <= OVER_SPOT * OVER_SPOT) return out.set(tx, ty, tz)
        val cy = Math.max(ty + cruiseAbove, drake.y)
        if (drake.y >= ty + MAX_CLIMB || sweepClear(level, drake, dx, cy - drake.y, dz, 0)) return out.set(tx, cy, tz)
        if (sweepClear(level, drake, 0.0, LEAD, 0.0, rows - 1)) return out.set(drake.x, drake.y + LEAD, drake.z)
        // Under an overhang: out to the side, level, away from the point it cannot reach yet.
        val flat = Math.sqrt(flatSq)
        return out.set(drake.x - dx / flat * LEAD, drake.y, drake.z - dz / flat * LEAD)
    }

    /**
     * Whether the box moves by ([dx], [dy], [dz]) with no collider in the way: rays from its corners at each row from
     * [fromRow] up. Plain clips see ship blocks too, so the moving hull is checked in its frame of this tick.
     */
    @Suppress("LongParameterList") // A drake, a move and the first row.
    fun sweepClear(level: ServerLevel, drake: VoidDrakeEntity, dx: Double, dy: Double, dz: Double, fromRow: Int): Boolean {
        for (row in fromRow until rows) {
            val h = if (rows == 1) SKIN else SKIN + (height - 2 * SKIN) * row / (rows - 1)
            for (corner in 0 until CORNERS) {
                val ox = if ((corner and 1) == 0) -halfWidth else halfWidth
                val oz = if ((corner and 2) == 0) -halfWidth else halfWidth
                val from = Vec3(drake.x + ox, drake.y + h, drake.z + oz)
                if (level.clip(colliderClip(from, from.add(dx, dy, dz), drake)).type == HitResult.Type.BLOCK) return false
            }
        }
        return true
    }

    companion object {
        /** Within this of the target column the drake comes straight down; wider, its box would catch the next columns. */
        const val OVER_SPOT = 0.4
        const val MAX_CLIMB = 64.0
        /** How far ahead a climb or a slide aims, and how much free room it needs. */
        private const val LEAD = 3.0
        private const val SKIN = 0.1
        /** Rows of rays at most this far apart: a block cannot pass between two. */
        private const val ROW_GAP = 0.9
        private const val MAX_ROWS = 6
        private const val CORNERS = 4
    }
}

/** Seats that a drake failed to reach, by ship ([VoidDrakeLandSearch.NO_SHIP] for world ground) and cell; the oldest drops out when full. */
internal class VoidDrakeSeatRejects {
    private val ships = LongArray(SIZE)
    private val cells = LongArray(SIZE)
    private var count = 0
    private var next = 0

    fun add(ship: Long, x: Int, y: Int, z: Int) {
        ships[next] = ship
        cells[next] = BlockPos.asLong(x, y, z)
        next = (next + 1) % SIZE
        if (count < SIZE) count++
    }

    fun contains(ship: Long, x: Int, y: Int, z: Int): Boolean {
        val cell = BlockPos.asLong(x, y, z)
        for (i in 0 until count) if (ships[i] == ship && cells[i] == cell) return true
        return false
    }

    fun clear() {
        count = 0
        next = 0
    }

    private companion object {
        const val SIZE = 8
    }
}
