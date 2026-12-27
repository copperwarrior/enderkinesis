package org.shipwrights.enderkinesis.spell

import net.minecraft.util.Mth
import net.minecraft.world.level.Level
import kotlin.math.PI

/**
 * Gas out of the build height, where no cell can hold it, lives as free parcels in world space. They drift with
 * buoyancy and thin out, and give their gas to the cells when they come back inside the build height. Never saved.
 */
object GasFree {
    /** Free parcels of one kind in a level. */
    const val CAP = GasJetTuning.PARCEL_CAP
    /** Radius growth in blocks a tick out of the world, up to [GasJetTuning.RADIUS_CAP]. */
    const val GROW = 0.04
    /** Share of its mass that a parcel out of the world loses each tick. */
    const val THIN = 0.02f
    /** Gas at or below this, in cell units, is a rounding rest of a hand-off: it counts as placed. */
    const val EPSILON = 1.0e-6f
    private const val SPHERE = 4.0 / 3.0 * PI

    fun outside(level: Level, y: Double): Boolean = level.isOutsideBuildHeight(Mth.floor(y))

    fun volume(r: Double): Double = SPHERE * r * r * r

    fun radius(volume: Double): Double = Math.cbrt(volume / SPHERE).coerceIn(GasJetTuning.R0, GasJetTuning.RADIUS_CAP)

    /** True when the gas is thinner than thin gas that disperses under open sky in [GasField]. */
    fun thin(held: Float, r: Double): Boolean = held < GasField.SPREAD_MIN * volume(r)

    /**
     * One step out of the world, the same on server and client, so neither side sends a packet for it. The velocity
     * relaxes to the buoyant drift a / (1 - flowDrag). False when the parcel thinned out.
     */
    fun drift(kind: GasKind, p: GasJetParcels, i: Int): Boolean {
        p.settlePrevious(i)
        val drag = kind.flowDrag.toDouble()
        p.vx[i] *= drag
        p.vy[i] = p.vy[i] * drag + GasJetTuning.BUOYANCY_G * (1.0 - kind.airDensityRatio)
        p.vz[i] *= drag
        p.x[i] += p.vx[i]; p.y[i] += p.vy[i]; p.z[i] += p.vz[i]
        p.r[i] = minOf(GasJetTuning.RADIUS_CAP, p.r[i] + GROW)
        p.held[i] *= 1f - THIN
        if (p.age[i] < Int.MAX_VALUE) p.age[i]++
        return !thin(p.held[i], p.r[i])
    }
}

/** The free parcels of one kind, each with a wire id. Server: [dirty] marks a parcel to send this tick. */
class FreeParcels(val p: GasJetParcels) {
    val ids = IntArray(p.x.size)
    val dirty = BooleanArray(p.x.size)

    val full: Boolean get() = p.n >= ids.size

    fun indexOf(id: Int): Int {
        for (i in 0 until p.n) if (ids[i] == id) return i
        return -1
    }

    @Suppress("LongParameterList") // A parcel state, unboxed.
    fun add(id: Int, x: Double, y: Double, z: Double, vx: Double, vy: Double, vz: Double, r: Double, held: Float): Int {
        check(!full) { "free parcels full" }
        val i = p.n++
        ids[i] = id
        dirty[i] = false
        p.frame[i] = 0L; p.age[i] = 0; p.wait[i] = 0; p.tries[i] = 0; p.s[i] = 0.0
        p.push[i] = 0f; p.left[i] = true; p.cube[i] = 1.0; p.unit[i] = 1f
        set(i, x, y, z, vx, vy, vz, r, held)
        return i
    }

    /**
     * The wire carries velocity and radius as floats; the server rounds its own state the same way, so both sides
     * run the same drift from the same numbers.
     */
    @Suppress("LongParameterList") // A parcel state, unboxed.
    fun set(i: Int, x: Double, y: Double, z: Double, vx: Double, vy: Double, vz: Double, r: Double, held: Float) {
        p.x[i] = x; p.y[i] = y; p.z[i] = z
        p.vx[i] = vx.toFloat().toDouble(); p.vy[i] = vy.toFloat().toDouble(); p.vz[i] = vz.toFloat().toDouble()
        p.r[i] = r.toFloat().toDouble()
        p.held[i] = held
        p.wx[i] = x; p.wy[i] = y; p.wz[i] = z
        p.lx[i] = x; p.ly[i] = y; p.lz[i] = z; p.lastFrame[i] = 0L
        p.settlePrevious(i)
    }

    fun removeAt(i: Int) {
        val last = p.n - 1
        ids[i] = ids[last]
        dirty[i] = dirty[last]
        p.removeAt(i)
    }

    fun clear() {
        p.n = 0
    }
}
