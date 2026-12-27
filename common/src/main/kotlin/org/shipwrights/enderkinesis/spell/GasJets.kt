package org.shipwrights.enderkinesis.spell

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import net.minecraft.world.level.ChunkPos
import org.joml.Vector3d
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.valkyrienskies.mod.common.shipObjectWorld
import java.util.WeakHashMap
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.sqrt

/** The jets of a server level. Owners call [hold] each tick or two; a jet that is not held ends, and its parcels fly out. */
object GasJets {
    // Server thread only.
    private val levels = WeakHashMap<ServerLevel, Array<Long2ObjectOpenHashMap<GasJetEmitter>>>()
    private const val MOVE_RESEND = 0.2
    private const val TURN_RESEND = 0.97

    fun init() {
        onServerLevelPostTick { level -> tick(level) }
        GasFreeParcels.init()
    }

    /**
     * Keeps the jet [id] of [kind] going. [px], [py], [pz] and the unit direction are in the frame [frame] (0 is the world).
     * [mass] is the gas in cell units that it hands to the grid each tick; the vent passes what it drained.
     * [intake]: the jet may carry only the [mass] that its owner passed, summed over the holds (a vent drains it), and the
     * budget it did not send goes back to this cell. A free source such as the sack passes null.
     * [thrust] is the recoil in newtons whose impulse the parcels carry to what they hit; 0 is no push.
     * [hand]: [id] is an entity id, not a vent position.
     * [target]: a directed jet ends at this target and gives it the gas (see [JetTarget]); the caller owns the instance.
     */
    @Suppress("LongParameterList") // The whole state of an emitter.
    fun hold(
        level: ServerLevel, id: Long, kind: GasKind, frame: Long, px: Double, py: Double, pz: Double,
        dx: Double, dy: Double, dz: Double, strength: Float, mass: Float, thrust: Double = 0.0, intake: BlockPos? = null,
        hand: Boolean = false, target: JetTarget? = null,
    ) {
        require(strength in 0f..1f) { "strength $strength" }
        val map = levels.getOrPut(level) { Array(JET_CHANNELS) { Long2ObjectOpenHashMap() } }[jetChannel(kind, hand)]
        val time = level.gameTime
        var e = map.get(id)
        val fresh = e == null || !e.active
        if (e == null) {
            e = GasJetEmitter(id, kind, level.random.nextLong(), hand)
            map.put(id, e)
        }
        if (fresh) {
            e.active = true
            e.startTick = time
            e.carry = 0f
        }
        val changed = fresh || e.frame != frame || strength != e.strength ||
            moved(px - e.sentPx, py - e.sentPy, pz - e.sentPz) ||
            dx * e.sentDx + dy * e.sentDy + dz * e.sentDz < TURN_RESEND || targetChanged(e, target)
        e.frame = frame; e.px = px; e.py = py; e.pz = pz
        e.dx = dx; e.dy = dy; e.dz = dz
        e.strength = strength
        e.thrust = thrust
        e.target = target
        e.budgeted = intake != null
        if (intake != null) {
            e.budget += mass
            e.intake = intake.asLong()
        }
        // A vent jet at its parcel cap drains nothing and keeps the parcel size of its last drain.
        if (intake == null || mass > 0f) e.parcelMass = if (strength > 0f) mass / (GasJetTuning.PARCELS_PER_TICK * strength) else 0f
        e.lastHeld = time
        if (changed) send(level, e, false)
    }

    /** How much of [want] the vent may drain this tick for jet [id], so the jet never holds more than it can send. */
    fun intakeRoom(level: ServerLevel, id: Long, kind: GasKind, want: Float): Float {
        val e = vent(level, id, kind) ?: return want
        if (e.parcels.n >= GasJetTuning.PARCEL_CAP) return 0f
        return minOf(want, want * BUDGET_TICKS - e.budget).coerceAtLeast(0f)
    }

    fun hasBudget(level: ServerLevel, id: Long, kind: GasKind): Boolean =
        (vent(level, id, kind)?.budget ?: 0f) > 0f

    /** The unsent budget of vent jet [id], in cell units. */
    internal fun budget(level: ServerLevel, id: Long, kind: GasKind): Float = vent(level, id, kind)?.budget ?: 0f

    private fun vent(level: ServerLevel, id: Long, kind: GasKind): GasJetEmitter? =
        levels.get(level)?.get(jetChannel(kind, false))?.get(id)

    /**
     * Puts the unsent budget of every jet and the gas of every parcel in flight back into the grid, then ends all jets.
     * Call before the gas grid freezes at server stop, so a save keeps all gas mass.
     */
    fun returnAll() {
        for ((level, maps) in levels) for (map in maps) for (e in map.values) {
            // Gas that finds no room within the spill walk of forceDeposit is lost; at most a full jet's worth.
            if (e.budget > 0f) e.budget = GasField.forceDeposit(level, intakePos.set(e.intake), e.budget, e.kind)
            val ps = e.parcels
            for (i in 0 until ps.n) {
                if (ps.held[i] <= 0f) continue
                // A parcel whose ship is gone goes back at its last world point.
                val inFrame = ps.frame[i] == 0L || level.shipObjectWorld.allShips.getById(ps.frame[i]) != null
                val x = if (inFrame) ps.x[i] else ps.wx[i]
                val y = if (inFrame) ps.y[i] else ps.wy[i]
                val z = if (inFrame) ps.z[i] else ps.wz[i]
                // Out of its frame, the gas goes to the world in world cell units.
                val toWorld = if (inFrame) 1f else ps.cube[i].toFloat()
                ps.held[i] = GasField.forceDeposit(level, shedPos.set(x, y, z), ps.held[i] * toWorld, e.kind) / toWorld
            }
        }
        levels.clear()
        GasFreeParcels.returnAll()
    }

    /** Visits every jet and free parcel of [kind] that still holds gas. */
    fun forEachParcel(level: ServerLevel, kind: GasKind, visitor: ParcelVisitor) {
        levels.get(level)?.let { maps ->
            for (hand in 0..1) {
                val it = maps[jetChannel(kind, hand == 1)].values.iterator()
                while (it.hasNext()) visitParcels(it.next().parcels, visitor)
            }
        }
        GasFreeParcels.forEachParcel(level, kind, visitor)
    }

    /** False when [forEachParcel] would visit no parcel. */
    fun anyParcels(level: ServerLevel, kind: GasKind): Boolean {
        levels.get(level)?.let { maps ->
            for (hand in 0..1) {
                val it = maps[jetChannel(kind, hand == 1)].values.iterator()
                while (it.hasNext()) if (it.next().parcels.n > 0) return true
            }
        }
        return GasFreeParcels.anyParcels(level, kind)
    }

    internal fun visitParcels(ps: GasJetParcels, visitor: ParcelVisitor) {
        for (i in 0 until ps.n) {
            if (ps.held[i] > 0f) visitor.visit(ps.frame[i], ps.x[i], ps.y[i], ps.z[i], ps.r[i], ps.held[i])
        }
    }

    private fun targetChanged(e: GasJetEmitter, target: JetTarget?): Boolean {
        if (target !== e.target) return true
        if (target == null) return false
        return moved(target.point.x - e.sentTx, target.point.y - e.sentTy, target.point.z - e.sentTz)
    }

    private fun moved(x: Double, y: Double, z: Double): Boolean = x * x + y * y + z * z > MOVE_RESEND * MOVE_RESEND

    private fun send(level: ServerLevel, e: GasJetEmitter, stop: Boolean) {
        e.sentPx = e.px; e.sentPy = e.py; e.sentPz = e.pz
        e.sentDx = e.dx; e.sentDy = e.dy; e.sentDz = e.dz
        e.target?.let { e.sentTx = it.point.x; e.sentTy = it.point.y; e.sentTz = it.point.z }
        e.lastSent = level.gameTime
        val world = Vector3d(e.px, e.py, e.pz)
        if (e.frame != 0L) level.shipObjectWorld.allShips.getById(e.frame)?.transform?.shipToWorld?.transformPosition(world)
        val at = BlockPos.containing(world.x, world.y, world.z)
        SpellNetwork.sendJet(level, ChunkPos(at), e, stop)
    }

    private fun tick(level: ServerLevel) {
        val maps = levels.get(level) ?: return
        val time = level.gameTime
        for (map in maps) tickChannel(level, map, time)
        if (maps.all { it.isEmpty() }) levels.remove(level)
    }

    private fun tickChannel(level: ServerLevel, map: Long2ObjectOpenHashMap<GasJetEmitter>, time: Long) {
        val it = map.long2ObjectEntrySet().fastIterator()
        while (it.hasNext()) {
            val e = it.next().value
            if (e.active && time - e.lastHeld > GasJetTuning.HOLD_TIMEOUT) {
                e.active = false
                send(level, e, true)
            } else if (e.active && time - e.lastSent >= GasJetTuning.RESEND_EVERY) {
                send(level, e, false)
            }
            GasJetSim.tick(level, e, sink, GasJetImpacts)
            GasJetImpacts.flush(e)
            if (!e.active && e.budget > 0f) {
                e.budget = GasField.forceDeposit(level, intakePos.set(e.intake), e.budget, e.kind)
            }
            if (!e.active && e.parcels.n == 0 && e.budget <= 0f) it.remove()
        }
    }

    private val sink = object : JetSink {
        override fun handOff(level: Level, kind: GasKind, parcels: GasJetParcels, i: Int, parcelMass: Float, force: Boolean): Float =
            if (parcelMass > 0f && level is ServerLevel) spreadOver27(level, kind, parcels, i, parcelMass, force) else 0f

        override fun shed(level: Level, kind: GasKind, parcels: GasJetParcels, i: Int, mass: Float): Float =
            if (level is ServerLevel) depositInCell(level, kind, parcels, i, mass) else 0f

        override fun release(level: Level, kind: GasKind, parcels: GasJetParcels, i: Int, mass: Float) {
            require(parcels.frame[i] == 0L) { "release of a ship-frame parcel" }
            if (level !is ServerLevel) return
            GasFreeParcels.release(
                level, kind, parcels.x[i], parcels.y[i], parcels.z[i], parcels.vx[i], parcels.vy[i], parcels.vz[i],
                mass, GasFree.volume(parcels.r[i]),
            )
        }
    }

    /** [spreadOver27] with force, for a free parcel ([GasFree]) back inside the build height. Returns what found no room. */
    internal fun handOffFree(level: ServerLevel, kind: GasKind, p: GasJetParcels, i: Int, mass: Float): Float =
        spreadOver27(level, kind, p, i, mass, true)

    /** Gives [mass] to the one cell that holds the parcel. Returns what the cell took. */
    private fun depositInCell(level: ServerLevel, kind: GasKind, p: GasJetParcels, i: Int, mass: Float): Float {
        val flow = flowScratch.set(p.vx[i], p.vy[i], p.vz[i])
        val ship = if (p.frame[i] == 0L) null else level.shipObjectWorld.allShips.getById(p.frame[i])
        ship?.transform?.shipToWorld?.transformDirection(flow)
        val pos = shedPos.set(floor(p.x[i]).toInt(), floor(p.y[i]).toInt(), floor(p.z[i]).toInt())
        return GasField.deposit(level, pos, mass, kind, flow.x, flow.y, flow.z)
    }

    // Server thread only.
    private val shedPos = BlockPos.MutableBlockPos()
    private val intakePos = BlockPos.MutableBlockPos()
    private val spreadPos = BlockPos.MutableBlockPos()
    private val flowScratch = Vector3d()

    /**
     * Spreads the mass of a stopped parcel over the cells around it by distance, then spills what is left outward. Only
     * cells that a walk over cell faces through open cells reaches take gas, never cells that touch by an edge or a corner.
     * Returns the mass that found no room; the parcel keeps it. A small rest, or all of it with [force], goes farther out.
     */
    private fun spreadOver27(level: ServerLevel, kind: GasKind, p: GasJetParcels, i: Int, mass: Float, force: Boolean): Float {
        val cx = floor(p.x[i]).toInt(); val cy = floor(p.y[i]).toInt(); val cz = floor(p.z[i]).toInt()
        val reach = p.r[i] + 0.6
        val flow = flowScratch.set(p.vx[i], p.vy[i], p.vz[i])
        val ship = if (p.frame[i] == 0L) null else level.shipObjectWorld.allShips.getById(p.frame[i])
        ship?.transform?.shipToWorld?.transformDirection(flow)
        val pos = spreadPos
        var left = mass
        var count = walk(level, kind, cx, cy, cz, 1)
        var sum = 0.0
        for (n in 0 until count) sum += weightAt(p, i, cx, cy, cz, faceWalk.order[n], reach)
        if (sum > 1.0e-6) {
            for (n in 0 until count) {
                val w = weightAt(p, i, cx, cy, cz, faceWalk.order[n], reach)
                if (w <= 0.0) continue
                pos.set(cx + dx(faceWalk.order[n]), cy + dy(faceWalk.order[n]), cz + dz(faceWalk.order[n]))
                left -= GasField.deposit(level, pos, (mass * w / sum).toFloat(), kind, flow.x, flow.y, flow.z)
            }
        }
        if (left > SPILL_DONE) {
            // Nearest cells first, out to SPILL_RADIUS cells over faces.
            count = walk(level, kind, cx, cy, cz, SPILL_RADIUS)
            for (n in 0 until count) {
                if (left <= SPILL_DONE) break
                pos.set(cx + dx(faceWalk.order[n]), cy + dy(faceWalk.order[n]), cz + dz(faceWalk.order[n]))
                left -= GasField.deposit(level, pos, left, kind, flow.x, flow.y, flow.z)
            }
        }
        if (left > 0f && (force || left <= SPILL_DONE)) left = GasField.forceDeposit(level, pos.set(cx, cy, cz), left, kind)
        return left
    }

    // Server thread only.
    private val faceWalk = FaceWalk(SPILL_RADIUS)
    // A world cell that a ship block fills is closed too, so the walk cannot cross a hull to its far side.
    private val walkCells = GasField.HullCells()

    private fun dx(code: Int): Int = faceWalk.dx(code)
    private fun dy(code: Int): Int = faceWalk.dy(code)
    private fun dz(code: Int): Int = faceWalk.dz(code)

    /** Fills [FaceWalk.order] with the cells within [radius] of (cx, cy, cz) over open faces, nearest first. Returns how many. */
    private fun walk(level: ServerLevel, kind: GasKind, cx: Int, cy: Int, cz: Int, radius: Int): Int {
        walkCells.use(level, kind)
        return faceWalk.walk(cx, cy, cz, radius, walkCells)
    }

    private fun weightAt(p: GasJetParcels, i: Int, cx: Int, cy: Int, cz: Int, code: Int, reach: Double): Double =
        weight(p, i, cx + dx(code), cy + dy(code), cz + dz(code), reach)

    private fun weight(p: GasJetParcels, i: Int, x: Int, y: Int, z: Int, reach: Double): Double {
        val dx = x + 0.5 - p.x[i]; val dy = y + 0.5 - p.y[i]; val dz = z + 0.5 - p.z[i]
        return max(0.0, 1.0 - sqrt(dx * dx + dy * dy + dz * dz) / reach)
    }

    private const val BUDGET_TICKS = 4f
    private const val SPILL_RADIUS = 4
    private const val SPILL_DONE = 1.0e-4f
}

/** A parcel at ([x], [y], [z]) with radius [r] in [frame] (0 is the world, else a ship id), holding [held] gas. */
fun interface ParcelVisitor {
    @Suppress("LongParameterList") // A parcel state, unboxed.
    fun visit(frame: Long, x: Double, y: Double, z: Double, r: Double, held: Float)
}
