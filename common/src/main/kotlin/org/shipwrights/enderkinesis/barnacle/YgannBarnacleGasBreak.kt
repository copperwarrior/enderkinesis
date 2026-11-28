package org.shipwrights.enderkinesis.barnacle

import com.mojang.logging.LogUtils
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.blockentity.YgannBarnacleBlockEntity
import org.shipwrights.enderkinesis.entity.ConstriliarMoveLog
import org.shipwrights.enderkinesis.spell.GasField
import org.shipwrights.enderkinesis.spell.GasJets
import org.shipwrights.enderkinesis.spell.GasKind
import org.shipwrights.enderkinesis.spell.ParcelVisitor
import org.slf4j.Logger
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld

/** Gas density at a path-local arc (px) of one limb. */
fun interface ArcDensity {
    fun at(arcPx: Double): Float
}

/**
 * The arc (px) nearest the core where the limb is in gas of [minDensity] or more, sampled every [stepPx], or -1.
 * Only arcs that leave at least [minBreakPx] of revealed limb past them count, so a regrowing tip in gas breaks
 * again only after it grows that far.
 */
fun firstGassedArc(revealPx: Double, stepPx: Double, minBreakPx: Double, minDensity: Float, density: ArcDensity): Double {
    require(stepPx > 0.0 && minBreakPx > 0.0) { "step and break length must be positive" }
    val last = revealPx - minBreakPx
    if (last.isNaN() || last < 0.0) return -1.0
    val samples = Math.min(Math.floor(last / stepPx).toInt(), MAX_SAMPLES)
    for (n in 0..samples) {
        val arc = n * stepPx
        if (density.at(arc) >= minDensity) return arc
    }
    return -1.0
}

private const val MAX_SAMPLES = 4096

/** Drake Breath breaks the limbs of one barnacle through the player cut. Server thread only; one for each barnacle. */
class YgannBarnacleGasBreak : ArcDensity, ParcelVisitor {

    private val reveals = DoubleArray(YgannBarnacleGeometry.MAX_TENTACLES)
    private val bounds = DoubleArray(BOUNDS_SIZE)
    private val cursor = YgannBarnacleGeometry.PathCursor(true)
    private val point = Vector3d()
    private val cell = BlockPos.MutableBlockPos()
    private var level: ServerLevel? = null
    private var origin: BlockPos = BlockPos.ZERO
    private var ship: Ship? = null
    // Breath parcels near the limbs, in the barnacle's frame. A directed breath gives no gas to the cells in flight.
    private val parcelX = DoubleArray(PARCEL_SLOTS)
    private val parcelY = DoubleArray(PARCEL_SLOTS)
    private val parcelZ = DoubleArray(PARCEL_SLOTS)
    private val parcelR = DoubleArray(PARCEL_SLOTS)
    private var parcels = 0
    private var parcelsSeen = 0 // BREAK-DEBUG: strip
    private val parcelPoint = Vector3d()

    @Suppress("ReturnCount") // Early outs keep the no-gas path cheap.
    fun tick(level: ServerLevel, be: YgannBarnacleBlockEntity, pos: BlockPos) {
        val now = level.gameTime
        if ((now + (pos.asLong() and STAGGER_MASK)) % INTERVAL_TICKS != 0L) return
        if (!GasField.anyGas(level, KIND) && !GasJets.anyParcels(level, KIND)) return
        if (be.growthPx(now, 0f) <= YgannBarnacleBlockEntity.MIN_REVEAL_PX) return
        val paths = be.serverPaths(level, pos)
        be.limbReveals(paths, now, 0f, reveals)
        if (!YgannBarnacleGeometry.limbBoxBounds(pos, paths, reveals, bounds)) return
        val ship = level.getShipManagingPos(pos)
        this.level = level
        origin = pos
        this.ship = ship
        try {
            parcels = 0
            parcelsSeen = 0 // BREAK-DEBUG: strip
            GasJets.forEachParcel(level, KIND, this)
            val cells = cellsNear(level, ship)
            if (ConstriliarMoveLog.ENABLED && (parcelsSeen > 0 || cells)) logHeader(pos, ship, cells) // BREAK-DEBUG: strip
            if (parcels == 0 && !cells) return
            var broke = false
            for (i in paths.indices) {
                cursor.reset(paths[i].points)
                val arc = if (broke) -1.0 else firstGassedArc(reveals[i], SAMPLE_STEP_PX, MIN_BREAK_PX, MIN_DENSITY, this)
                if (arc >= 0.0) {
                    sample(arc)
                    val world = if (ship != null) ship.shipToWorld.transformPosition(point) else point
                    // The cut has a short cooldown, so one break for each barnacle in each check.
                    broke = YgannBarnacleLimbNetwork.cut(level, be, i, arc, Vec3(world.x, world.y, world.z))
                    if (ConstriliarMoveLog.ENABLED) logLimb(paths[i], i, arc, if (broke) "CUT" else "cut refused") // BREAK-DEBUG: strip
                } else if (ConstriliarMoveLog.ENABLED) {
                    logLimb(paths[i], i, arc, if (broke) "skipped, one break per check" else "no break") // BREAK-DEBUG: strip
                }
                if (broke && !ConstriliarMoveLog.ENABLED) return
            }
        } finally {
            this.level = null
            this.ship = null
        }
    }

    // Ship gas sits in shipyard cells inside the ship's block bounds and in world cells outside them.
    private fun cellsNear(level: ServerLevel, ship: Ship?): Boolean {
        val b = bounds
        if (GasField.anyIn(level, KIND, floor(b[0]), floor(b[2]), floor(b[3]), floor(b[5]))) return true
        if (ship == null) return false
        val half = (Math.sqrt(
            (b[3] - b[0]) * (b[3] - b[0]) + (b[4] - b[1]) * (b[4] - b[1]) + (b[5] - b[2]) * (b[5] - b[2]),
        ) * 0.5 * ship.transform.shipToWorldScaling.x() + 1.0).coerceAtMost(MAX_WORLD_HALF)
        val c = ship.shipToWorld.transformPosition(point.set((b[0] + b[3]) * 0.5, (b[1] + b[4]) * 0.5, (b[2] + b[5]) * 0.5))
        return GasField.anyIn(level, KIND, floor(c.x - half), floor(c.z - half), floor(c.x + half), floor(c.z + half))
    }

    /** Keeps the parcels that can touch a limb, moved into the barnacle's frame. */
    override fun visit(frame: Long, x: Double, y: Double, z: Double, r: Double, held: Float) {
        parcelsSeen++ // BREAK-DEBUG: strip
        if (parcels >= PARCEL_SLOTS) return
        val level = checkNotNull(level)
        val own = ship
        val p = parcelPoint.set(x, y, z)
        var radius = r
        if (frame != (own?.id ?: 0L)) {
            if (frame != 0L) {
                val from = level.shipObjectWorld.allShips.getById(frame) ?: return
                from.shipToWorld.transformPosition(p)
                radius *= from.transform.shipToWorldScaling.x()
            }
            if (own != null) {
                own.worldToShip.transformPosition(p)
                radius /= own.transform.shipToWorldScaling.x()
            }
        }
        val reach = radius + PARCEL_REACH
        val b = bounds
        if (p.x < b[0] - reach || p.x > b[3] + reach || p.y < b[1] - reach || p.y > b[4] + reach ||
            p.z < b[2] - reach || p.z > b[5] + reach
        ) return
        parcelX[parcels] = p.x; parcelY[parcels] = p.y; parcelZ[parcels] = p.z; parcelR[parcels] = reach
        parcels++
    }

    // The lift moves the point off the hull face into the air cell, where the gas is.
    private fun sample(arc: Double) {
        cursor.at(arc)
        val p = cursor.pos
        val n = cursor.normal
        point.set(origin.x + p.x + n.x * SURFACE_LIFT, origin.y + p.y + n.y * SURFACE_LIFT, origin.z + p.z + n.z * SURFACE_LIFT)
    }

    override fun at(arcPx: Double): Float {
        val level = checkNotNull(level)
        sample(arcPx)
        for (k in 0 until parcels) {
            val dx = point.x - parcelX[k]; val dy = point.y - parcelY[k]; val dz = point.z - parcelZ[k]
            if (dx * dx + dy * dy + dz * dz <= parcelR[k] * parcelR[k]) return PARCEL_DENSITY
        }
        val ship = ship ?: return GasField.amount(level, cell.set(point.x, point.y, point.z), KIND)
        val here = GasField.cellAmount(level, cell.set(point.x, point.y, point.z), KIND)
        ship.shipToWorld.transformPosition(point)
        return maxOf(here, GasField.amount(level, cell.set(point.x, point.y, point.z), KIND))
    }

    // BREAK-DEBUG: strip (whole block below)
    private fun logHeader(pos: BlockPos, ship: Ship?, cells: Boolean) {
        LOG.info(
            "[BREAK-DEBUG] barnacle {} ship={} parcelsInLevel={} parcelsNear={} cellChunksNear={}",
            pos, ship?.id, parcelsSeen, parcels, cells,
        )
    }

    private fun logLimb(path: YgannBarnacleGeometry.BPath, i: Int, arc: Double, result: String) {
        var max = 0f
        var maxAt = -1.0
        val reveal = reveals[i]
        var n = 0
        while (n * SAMPLE_STEP_PX < reveal && n < MAX_SAMPLES_DEBUG) {
            val d = at(n * SAMPLE_STEP_PX)
            if (d > max) { max = d; maxAt = n * SAMPLE_STEP_PX }
            n++
        }
        LOG.info(
            "[BREAK-DEBUG]   limb {} id={} reveal={} maxGas={} at={} breakArc={} -> {}",
            i, path.id, "%.1f".format(reveal), max, maxAt, arc, result,
        )
    }

    private companion object {
        val KIND = GasKind.DRAKE_BREATH
        /** Ticks between gas checks of one barnacle; at most one limb breaks in each. The cut cooldown is 4. */
        const val INTERVAL_TICKS = 5L
        const val STAGGER_MASK = 7L
        /** Least gas in a cell that breaks a limb there. */
        const val MIN_DENSITY = 0.02f
        /** A limb point inside a breath parcel counts as this much gas. */
        const val PARCEL_DENSITY = 1f
        /** Blocks past a parcel's radius that still touch a limb, about the tube's radius. */
        const val PARCEL_REACH = 0.25
        const val PARCEL_SLOTS = 64
        /** Arc between gas samples (half a block). */
        const val SAMPLE_STEP_PX = 8.0
        /** Limb past a break point (px) needed to break again: about 6 s of regrowth at the creep rate. */
        const val MIN_BREAK_PX = 4.0
        /** Blocks off the hull face along the limb normal, about the tube's centre. */
        const val SURFACE_LIFT = 0.2
        const val BOUNDS_SIZE = 6
        /** Keeps the world chunk check of a much scaled ship under the span limit of [GasField.anyIn]. */
        const val MAX_WORLD_HALF = 120.0
        const val MAX_SAMPLES_DEBUG = 128 // BREAK-DEBUG: strip
        val LOG: Logger = LogUtils.getLogger() // BREAK-DEBUG: strip
        fun floor(v: Double): Int = Math.floor(v).toInt()
    }
}
