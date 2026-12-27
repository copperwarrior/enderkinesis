package org.shipwrights.enderkinesis.client

import org.shipwrights.enderkinesis.util.smootherstep
import org.shipwrights.enderkinesis.util.smoothstep
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.sqrt

// Placement and look of the writhing-sea tentacles. Pure math, so tests run without Minecraft.

internal const val SEA_EYE_SUBMERGE: Double = 22.0

internal const val TENT_SPACING: Double = 40.0
internal const val TENT_JITTER: Double = 0.9
/** Fraction of cells that hold a tentacle next to the camera. */
internal const val TENT_FILL: Double = 0.65
/** The faint far floor (× [TENT_FILL]) past [TENT_DENSITY_FAR_R]: the horizon giants. */
internal const val TENT_FAR_FILL: Double = 0.007
internal const val TENT_DENSE_R: Double = 0.0
internal const val TENT_DENSITY_FAR_R: Double = 750.0
internal const val TENT_FIELD_R: Double = 6000.0
internal const val TENT_FIELD_FADE: Double = 180.0
internal val TENT_JITTER_MAG: Double = 0.5 * TENT_SPACING * TENT_JITTER * sqrt(2.0)

private const val TENT_VOID_LO = 0.12
private const val TENT_VOID_HI = 0.34
private const val TENT_NOISE_SCALE = 170.0
private const val TENT_CLUMP_LO = 0.40
private const val TENT_CLUMP_HI = 0.62
private const val TENT_DRIFT_X = 2.5
private const val TENT_DRIFT_Z = 1.7
private const val TENT_PRESENCE_BAND = 0.16

private const val EYE_NOISE_SCALE = 78.0
private const val EYE_CLUMP_LO = 0.44
private const val EYE_CLUMP_HI = 0.72
private const val EYE_DRIFT_X = 4.0
private const val EYE_DRIFT_Z = 2.6

/** Base of a near tentacle (blocks under the sea); far bases stay at the eye plane. */
internal const val TENT_BASE_DEPTH_NEAR: Double = 4.0
internal const val TENT_SIZE_NEAR_R: Double = 300.0
internal const val TENT_SIZE_FAR_R: Double = 2400.0

internal const val TENT_SINK: Double = 55.0
/** A curling tentacle draws under on a shorter path; 0.7 × 55 still clears a near column (33.6 + 4). */
internal const val TENT_CURL_SINK: Double = 0.7
private const val TENT_CURL_DEG = 55.0
private const val TENT_CURL_POWER = 1.4

internal const val TENT_HAZE_START: Double = 1200.0
internal const val TENT_HAZE_END: Double = 4000.0
internal const val TENT_HAZE_MAX: Double = 0.35

/** Bases within this ride the grid's own swell and lean down-current. */
internal const val TENT_RIDE_R: Double = 600.0
internal const val TENT_LEAN: Double = 0.09
/** Under the water line the alpha falls to 3 % over this depth. */
private const val TENT_WATER_FADE = 7.0
private const val TENT_WATER_KEEP = 0.03

// Rest curves (degrees of extra X turn on joints 1..5): straight, hook, S, tip coil.
private val TENT_REST = arrayOf(
    doubleArrayOf(0.0, 0.0, 0.0, 0.0, 0.0),
    doubleArrayOf(0.0, 0.0, 15.0, 25.0, 32.0),
    doubleArrayOf(12.0, -14.0, -16.0, 14.0, 18.0),
    doubleArrayOf(0.0, 10.0, 25.0, 45.0, 62.0),
)

internal fun seaEyeDensity(wx: Double, wz: Double, t: Double): Double {
    val s = EYE_NOISE_SCALE
    val n1 = seaValueNoise((wx + t * EYE_DRIFT_X) / s, (wz + t * EYE_DRIFT_Z) / s, 7)
    val n2 = seaValueNoise((wx - t * EYE_DRIFT_Z) / (s * 0.6), (wz + t * EYE_DRIFT_X) / (s * 0.6), 9)
    return smoothstep(EYE_CLUMP_LO, EYE_CLUMP_HI, 0.62 * n1 + 0.38 * n2)
}

/** Drifting cloud field in [0, 1]: where tentacle groups sit. */
internal fun seaTentacleField(wx: Double, wz: Double, t: Double): Double {
    val s = TENT_NOISE_SCALE
    val n1 = seaValueNoise((wx + t * TENT_DRIFT_X) / s, (wz + t * TENT_DRIFT_Z) / s, 30)
    val n2 = seaValueNoise((wx - t * TENT_DRIFT_Z) / (s * 0.55), (wz + t * TENT_DRIFT_X) / (s * 0.55), 31)
    return smoothstep(TENT_CLUMP_LO, TENT_CLUMP_HI, 0.6 * n1 + 0.4 * n2)
}

/** Cloud presence × eye-void gate, in [0, 1]; [cellRand] is the cell's seed-27 hash. */
internal fun tentLife(x: Double, z: Double, cellRand: Double, t: Double): Double =
    smoothstep(cellRand, cellRand + TENT_PRESENCE_BAND, seaTentacleField(x, z, t)) *
        (1.0 - smoothstep(TENT_VOID_LO, TENT_VOID_HI, seaEyeDensity(x, z, t)))

private fun frac(x: Double): Double = x - floor(x)

/** Rest curve 0..3 from the cell's seed-29 hash: 30 % straight, 30 % hook, 25 % S, 15 % tip coil. */
internal fun tentRestType(hash: Double): Int {
    val h = frac(hash * 31.7)
    return when {
        h < 0.3 -> 0
        h < 0.6 -> 1
        h < 0.85 -> 2
        else -> 3
    }
}

/** Extra X turn (degrees) of [joint] 1..5 for a rest curve. */
internal fun tentRestDeg(type: Int, joint: Int): Double = TENT_REST[type][joint - 1]

internal fun tentLengthMul(hash: Double): Double = 0.8 + 0.4 * frac(hash * 13.7)
internal fun tentThickMul(hash: Double): Double = 0.75 + 0.5 * frac(hash * 7.3)

/** Extra X turn (radians) of [joint] 1..5: coiled while low in life, open when fully up. */
internal fun tentCurlRad(life: Double, joint: Int): Double =
    (1.0 - life).pow(TENT_CURL_POWER) * Math.toRadians(TENT_CURL_DEG) * (0.6 + 0.15 * joint)

/** Linear size ramp, 0 near to 1 far. */
internal fun tentSizeT(dist: Double): Double =
    ((dist - TENT_SIZE_NEAR_R) / (TENT_SIZE_FAR_R - TENT_SIZE_NEAR_R)).coerceIn(0.0, 1.0)

/** Blocks under the sea of the base: near columns stand up out of the water, far ones keep the eye plane. */
internal fun tentBaseDepth(sizeT: Double): Double =
    TENT_BASE_DEPTH_NEAR + (SEA_EYE_SUBMERGE - TENT_BASE_DEPTH_NEAR) * sizeT

internal fun tentHaze(dist: Double): Double = TENT_HAZE_MAX * smoothstep(TENT_HAZE_START, TENT_HAZE_END, dist)

// Life can cross its whole alpha band in a few frames when the noise slope is steep, so alpha is slewed in time.
internal const val TENT_FADE_NEAR_S: Double = 2.0
internal const val TENT_FADE_FAR_S: Double = 5.0
private const val FADE_INVERSE_STEPS = 24

internal fun tentFadeWindow(sizeT: Double): Double = TENT_FADE_NEAR_S + (TENT_FADE_FAR_S - TENT_FADE_NEAR_S) * sizeT

/** Shown alpha of a fade ramp. */
internal fun tentFadeEase(ramp: Double): Double = smootherstep(ramp)

/** Ramp whose [tentFadeEase] is [alpha]; bisection, since smootherstep has no closed inverse. */
internal fun tentFadeInverse(alpha: Double): Double {
    if (alpha <= 0.0) return 0.0
    if (alpha >= 1.0) return 1.0
    var lo = 0.0
    var hi = 1.0
    repeat(FADE_INVERSE_STEPS) {
        val mid = 0.5 * (lo + hi)
        if (smootherstep(mid) < alpha) lo = mid else hi = mid
    }
    return 0.5 * (lo + hi)
}

/** Moves [ramp] toward the ramp of [target] alpha by at most dt / [windowS], up and down. */
internal fun tentFadeRamp(ramp: Double, target: Double, dt: Double, windowS: Double): Double {
    val goal = tentFadeInverse(target)
    val step = dt / windowS
    return if (goal > ramp) minOf(goal, ramp + step) else maxOf(goal, ramp - step)
}

/** Alpha factor for a point [above] blocks over the local water line (negative = under it). */
internal fun tentWaterAlpha(above: Double): Double =
    1.0 - (1.0 - TENT_WATER_KEEP) * smoothstep(0.0, -TENT_WATER_FADE, above)

// ---- Cell-list cache (option 11)

private const val CAM_CELL_MARGIN = TENT_SPACING * 0.7071067811865476
/** A cell stays listed this far past its gate, so a fast camera does not drop it before its fade-out ends. */
private const val TENT_FADE_REACH = 120.0
// Changes when a gate constant changes, so a stale list from another gate never matches.
private val GATE_SIGNATURE: Int = (
    TENT_FILL.toBits() xor TENT_FAR_FILL.toBits() * 31 xor TENT_DENSITY_FAR_R.toBits() * 961 xor
        TENT_FIELD_R.toBits() * 29791 xor TENT_SPACING.toBits() * 923521
    ).let { (it xor (it ushr 32)).toInt() and 0xFF }

internal fun tentCamCell(cam: Double): Int = floor(cam / TENT_SPACING).toInt()

/** The camera cell, the render distance and the gate constants. Equal keys share one cell list. */
internal fun tentCacheKey(camCellX: Int, camCellZ: Int, renderDistance: Int): Long =
    ((camCellX.toLong() and 0xFFFFFF) shl 40) or ((camCellZ.toLong() and 0xFFFFFF) shl 16) or
        ((renderDistance.toLong() and 0xFF) shl 8) or GATE_SIGNATURE.toLong()

/** Radius within which a cell with gate hash [h] can pass the density gate; −1 = never. */
internal fun tentPassDist(h: Double): Double = when {
    h >= TENT_FILL -> -1.0
    h <= TENT_FILL * TENT_FAR_FILL -> TENT_FIELD_R
    else -> TENT_DENSE_R + ((1.0 - h / TENT_FILL) / (1.0 - TENT_FAR_FILL)) * (TENT_DENSITY_FAR_R - TENT_DENSE_R)
}

/** Exact per-frame density gate at [dist]. */
internal fun tentPassesGate(h: Double, dist: Double): Boolean {
    val distT = ((dist - TENT_DENSE_R) / (TENT_DENSITY_FAR_R - TENT_DENSE_R)).coerceIn(0.0, 1.0)
    return h < TENT_FILL * (1.0 - (1.0 - TENT_FAR_FILL) * distT)
}

/**
 * Cells that can pass the fixed gate for any camera inside cell ([camCellX], [camCellZ]), in (z, x) scan
 * order. Writes cell coords to [cx]/[cz] and returns the count, at most [cx].size.
 */
internal fun collectTentCells(camCellX: Int, camCellZ: Int, cx: IntArray, cz: IntArray): Int {
    val camX = (camCellX + 0.5) * TENT_SPACING
    val camZ = (camCellZ + 0.5) * TENT_SPACING
    val reachMax = TENT_FIELD_R + CAM_CELL_MARGIN + TENT_FADE_REACH
    val x0 = floor((camX - reachMax) / TENT_SPACING).toInt()
    val x1 = floor((camX + reachMax) / TENT_SPACING).toInt()
    val z0 = floor((camZ - reachMax) / TENT_SPACING).toInt()
    val z1 = floor((camZ + reachMax) / TENT_SPACING).toInt()
    var n = 0
    for (z in z0..z1) {
        for (x in x0..x1) {
            if (n == cx.size) return n
            val pass = tentPassDist(seaHash01(x, z, 28))
            if (pass < 0.0) continue
            val dx = x * TENT_SPACING - camX
            val dz = z * TENT_SPACING - camZ
            val reach = minOf(pass, TENT_FIELD_R) + TENT_JITTER_MAG + CAM_CELL_MARGIN + TENT_FADE_REACH
            if (dx * dx + dz * dz > reach * reach) continue
            cx[n] = x
            cz[n] = z
            n++
        }
    }
    return n
}

// ---- Sea reactions: ring stamps (12 rise, 13 motion) and push bases (14)

internal const val RIPPLE_MAX = 16
internal const val RIPPLE_PERIOD: Double = 2.2
internal const val RIPPLE_LOOKBACK: Double = 1.5
internal const val RIPPLE_RANGE: Double = 450.0
/** The shader fades a ring out by this age (rippleField in rendertype_ygann_writhing_sea.fsh). */
internal const val RIPPLE_LIFE: Double = 11.0
/** A stamp enters only while young, so a slot that frees late never pops in a grown ring. */
internal const val RIPPLE_ADMIT_AGE: Double = 0.4
/** Ring reach at [RIPPLE_LIFE]: front 41.6, the packet head, the noise and 10 blocks of current drift. */
internal const val RIPPLE_REACH: Double = 70.0
internal const val MOTION_PERIOD: Double = 1.2
internal const val MOTION_MIN_SPEED: Double = 0.25
internal const val MOTION_PER_SOURCE = 3
internal const val PUSH_MIN_R: Double = 2.5
internal const val PUSH_REACH_R: Double = 3.2
internal const val PUSH_FADE: Double = 0.3
internal const val STAMP_RISE = 0
internal const val STAMP_MOTION = 1
private const val CANDIDATES = 32
private const val RANK_MIN_DIST = 8.0
private const val STRETCH_SPEED = 2.0
private const val STRETCH_MAX = 0.8
private const val DIR_STEPS = 64
private const val STRETCH_STEPS = 15

internal fun cellSource(cellX: Int, cellZ: Int): Long =
    ((cellX.toLong() and 0xFFFFF) shl 20) or (cellZ.toLong() and 0xFFFFF)

/** One stamp: its source cell, kind and tick; `key ushr 23` is the source and kind. */
internal fun stampKey(cellX: Int, cellZ: Int, kind: Int, tick: Long): Long =
    (cellSource(cellX, cellZ) shl 24) or (kind.toLong() shl 23) or (tick and 0x7FFFFF)

/** Shader w: strength + 4 × code, code 0 = still, else 1 + direction (64 steps) + 64 × stretch (16 steps). */
internal fun packStamp(strength: Double, vx: Double, vz: Double): Float {
    val s = strength.coerceIn(0.0, 3.99)
    val speed = hypot(vx, vz)
    if (speed < MOTION_MIN_SPEED) return s.toFloat()
    val dir = Math.floorMod(Math.round(atan2(vz, vx) / (2.0 * PI) * DIR_STEPS).toInt(), DIR_STEPS)
    val stretch = Math.round(STRETCH_STEPS * ((speed - MOTION_MIN_SPEED) / STRETCH_SPEED).coerceIn(0.0, 1.0)).toInt()
    return (s + 4.0 * (1 + dir + DIR_STEPS * stretch)).toFloat()
}

internal fun stampStrength(w: Float): Double = w - 4.0 * floor(w / 4.0)
internal fun stampDirAngle(w: Float): Double {
    val code = floor(w / 4.0) - 1.0
    return if (code < 0.0) Double.NaN else (code % DIR_STEPS) * 2.0 * PI / DIR_STEPS
}
internal fun stampStretch(w: Float): Double {
    val code = floor(w / 4.0) - 1.0
    return if (code < 0.0) 0.0 else floor(code / DIR_STEPS) / STRETCH_STEPS * STRETCH_MAX
}

/** Whether any part of a disc of [reach] round the camera-relative point can show in the view cone. */
internal fun ringInView(dx: Double, dy: Double, dz: Double, reach: Double, view: SeaView): Boolean {
    if (view.cullCos <= -1.0) return true
    val d = sqrt(dx * dx + dy * dy + dz * dz)
    if (d <= reach) return true
    val cosA = ((dx * view.lookX + dy * view.lookY + dz * view.lookZ) / d).coerceIn(-1.0, 1.0)
    return acos(cosA) - asin(reach / d) <= acos(view.cullCos)
}

/** The tentacle being drawn; one reused instance, so the offers take no allocation. */
internal class TentSource {
    var cellX = 0
    var cellZ = 0
    var x = 0.0
    var z = 0.0
    var dist = 0.0
    var cellRand = 0.0
    var hash = 0.0
    var sizeVar = 1.0
}

private fun rippleRank(strength: Double, dist: Double): Double = strength / maxOf(dist, RANK_MIN_DIST)

/**
 * Ring slots for the sea shader. A sent stamp keeps its slot until it expires, so a ring never vanishes
 * mid-life; new stamps take only free slots, best rank first. No allocation after init.
 */
internal class RippleSlots {
    val data = FloatArray(RIPPLE_MAX * 4)
    var count = 0
        private set
    /** Births are sent relative to this, so a float keeps sub-millisecond steps. */
    var base = 0.0
        private set
    private val key = LongArray(RIPPLE_MAX)
    private val live = BooleanArray(RIPPLE_MAX)
    private val x = DoubleArray(RIPPLE_MAX)
    private val z = DoubleArray(RIPPLE_MAX)
    private val birth = DoubleArray(RIPPLE_MAX)
    private val w = FloatArray(RIPPLE_MAX)
    private val cKey = LongArray(CANDIDATES)
    private val cX = DoubleArray(CANDIDATES)
    private val cZ = DoubleArray(CANDIDATES)
    private val cBirth = DoubleArray(CANDIDATES)
    private val cW = FloatArray(CANDIDATES)
    private val cRank = DoubleArray(CANDIDATES)
    private var cCount = 0

    fun begin(t: Double, base: Double) {
        this.base = base
        for (i in 0 until RIPPLE_MAX) if (live[i] && t - birth[i] >= RIPPLE_LIFE) live[i] = false
        cCount = 0
    }

    fun has(k: Long): Boolean {
        for (i in 0 until RIPPLE_MAX) if (live[i] && key[i] == k) return true
        for (i in 0 until cCount) if (cKey[i] == k) return true
        return false
    }

    fun liveFrom(sourceKind: Long): Int {
        var n = 0
        for (i in 0 until RIPPLE_MAX) if (live[i] && key[i] ushr 23 == sourceKind) n++
        return n
    }

    /** Keeps the best [CANDIDATES] by rank; [commit] gives them the free slots. */
    fun offer(k: Long, sx: Double, sz: Double, sBirth: Double, sw: Float, rank: Double) {
        if (has(k)) return
        var i = cCount
        if (i == CANDIDATES) {
            if (rank <= cRank[CANDIDATES - 1]) return
            i = CANDIDATES - 1
        } else {
            cCount++
        }
        while (i > 0 && cRank[i - 1] < rank) {
            cKey[i] = cKey[i - 1]; cX[i] = cX[i - 1]; cZ[i] = cZ[i - 1]
            cBirth[i] = cBirth[i - 1]; cW[i] = cW[i - 1]; cRank[i] = cRank[i - 1]
            i--
        }
        cKey[i] = k; cX[i] = sx; cZ[i] = sz; cBirth[i] = sBirth; cW[i] = sw; cRank[i] = rank
    }

    fun commit() {
        var c = 0
        count = 0
        for (i in 0 until RIPPLE_MAX) {
            if (!live[i] && c < cCount) {
                live[i] = true
                key[i] = cKey[c]; x[i] = cX[c]; z[i] = cZ[c]; birth[i] = cBirth[c]; w[i] = cW[c]
                c++
            }
            val o = i * 4
            if (live[i]) {
                data[o] = x[i].toFloat()
                data[o + 1] = z[i].toFloat()
                data[o + 2] = (birth[i] - base).toFloat()
                data[o + 3] = w[i]
                count = i + 1
            } else {
                data[o] = 0f; data[o + 1] = 0f; data[o + 2] = 0f; data[o + 3] = 0f
            }
        }
        cCount = 0
    }
}

/** Option 12: a ring on the tick where life rose over the [RIPPLE_LOOKBACK] before it. */
internal fun RippleSlots.offerRise(view: SeaView, src: TentSource) {
    if (src.dist > RIPPLE_RANGE) return
    val t = view.t
    val n = floor(t / RIPPLE_PERIOD + src.hash)
    val birth = (n - src.hash) * RIPPLE_PERIOD
    if (t - birth > RIPPLE_ADMIT_AGE) return
    val k = stampKey(src.cellX, src.cellZ, STAMP_RISE, n.toLong())
    if (has(k)) return
    val l1 = tentLife(src.x, src.z, src.cellRand, birth)
    val rise = (l1 - tentLife(src.x, src.z, src.cellRand, birth - RIPPLE_LOOKBACK)) / RIPPLE_LOOKBACK
    if (rise <= 0.002 || l1 < 0.05 || l1 > 0.985) return
    if (!ringInView(src.x - view.camX, -view.depth, src.z - view.camZ, RIPPLE_REACH, view)) return
    val strength = (rise * 40.0).coerceIn(0.5, 1.0) * src.sizeVar.coerceIn(0.0, 1.2)
    offer(k, src.x, src.z, birth, packStamp(strength, 0.0, 0.0), rippleRank(strength, src.dist))
}

/** Option 13: on the source's [MOTION_PERIOD] tick, a ring stretched along the waterline crossing's motion. */
internal fun RippleSlots.offerMotion(view: SeaView, src: TentSource, x: Double, z: Double, vx: Double, vz: Double) {
    if (src.dist > RIPPLE_RANGE) return
    val speed = hypot(vx, vz)
    if (speed <= MOTION_MIN_SPEED) return
    val t = view.t
    val n = floor(t / MOTION_PERIOD + src.hash)
    val birth = (n - src.hash) * MOTION_PERIOD
    if (t - birth > RIPPLE_ADMIT_AGE) return
    val k = stampKey(src.cellX, src.cellZ, STAMP_MOTION, n.toLong())
    if (has(k) || liveFrom(k ushr 23) >= MOTION_PER_SOURCE) return
    if (!ringInView(x - view.camX, -view.depth, z - view.camZ, RIPPLE_REACH, view)) return
    val strength = 2.0 * ((speed - MOTION_MIN_SPEED) / 1.2).coerceIn(0.0, 1.0)
    offer(k, x, z, birth, packStamp(strength, vx, vz), rippleRank(strength, src.dist))
}

/**
 * Push bases for the sea shader. A base keeps its slot while its tentacle crosses the water, and fades over
 * [PUSH_FADE] when it leaves, so the heap never pops. No allocation after init.
 */
internal class PushSlots {
    val data = FloatArray(RIPPLE_MAX * 4)
    /** floor(8 R) + 0.999 × fade, the packing PushRadius0..3 carry. */
    val shape = FloatArray(RIPPLE_MAX)
    var count = 0
        private set
    private val key = LongArray(RIPPLE_MAX)
    private val live = BooleanArray(RIPPLE_MAX)
    private val seen = BooleanArray(RIPPLE_MAX)
    private val fade = DoubleArray(RIPPLE_MAX)
    private val v = DoubleArray(RIPPLE_MAX * 5)
    private val cKey = LongArray(CANDIDATES)
    private val cV = DoubleArray(CANDIDATES * 5)
    private val cRank = DoubleArray(CANDIDATES)
    private var cCount = 0

    fun begin() {
        seen.fill(false)
        cCount = 0
    }

    /** Refreshes the slot of [source]; false when it has none. */
    fun update(source: Long, x: Double, z: Double, vx: Double, vz: Double, radius: Double): Boolean {
        for (i in 0 until RIPPLE_MAX) {
            if (live[i] && key[i] == source) {
                put(v, i, x, z, vx, vz, radius)
                seen[i] = true
                return true
            }
        }
        return false
    }

    fun offer(source: Long, x: Double, z: Double, vx: Double, vz: Double, radius: Double, rank: Double) {
        var i = cCount
        if (i == CANDIDATES) {
            if (rank <= cRank[CANDIDATES - 1]) return
            i = CANDIDATES - 1
        } else {
            cCount++
        }
        while (i > 0 && cRank[i - 1] < rank) {
            cKey[i] = cKey[i - 1]; cRank[i] = cRank[i - 1]
            System.arraycopy(cV, (i - 1) * 5, cV, i * 5, 5)
            i--
        }
        cKey[i] = source; cRank[i] = rank
        put(cV, i, x, z, vx, vz, radius)
    }

    fun commit(dt: Double) {
        val step = dt.coerceIn(0.0, 0.1) / PUSH_FADE
        for (i in 0 until RIPPLE_MAX) {
            if (!live[i]) continue
            fade[i] = if (seen[i]) minOf(1.0, fade[i] + step) else fade[i] - step
            if (fade[i] <= 0.0) live[i] = false
        }
        var c = 0
        count = 0
        for (i in 0 until RIPPLE_MAX) {
            if (!live[i] && c < cCount) {
                live[i] = true
                key[i] = cKey[c]
                fade[i] = step
                System.arraycopy(cV, c * 5, v, i * 5, 5)
                c++
            }
            val o = i * 4
            if (live[i]) {
                data[o] = v[i * 5].toFloat()
                data[o + 1] = v[i * 5 + 1].toFloat()
                data[o + 2] = v[i * 5 + 2].toFloat()
                data[o + 3] = v[i * 5 + 3].toFloat()
                shape[i] = (floor(v[i * 5 + 4] * 8.0) + 0.999 * fade[i].coerceIn(0.0, 1.0)).toFloat()
                count = i + 1
            } else {
                data[o] = 0f; data[o + 1] = 0f; data[o + 2] = 0f; data[o + 3] = 0f
                shape[i] = 0f
            }
        }
        cCount = 0
    }

    private fun put(to: DoubleArray, i: Int, x: Double, z: Double, vx: Double, vz: Double, radius: Double) {
        val o = i * 5
        to[o] = x; to[o + 1] = z; to[o + 2] = vx; to[o + 3] = vz; to[o + 4] = radius
    }
}

/** Option 14: refresh a held base, or admit a new one only if its push can show. */
internal fun PushSlots.offerBase(view: SeaView, src: TentSource, x: Double, z: Double, vx: Double, vz: Double, radius: Double) {
    if (src.dist > RIPPLE_RANGE) return
    val source = cellSource(src.cellX, src.cellZ)
    if (update(source, x, z, vx, vz, radius)) return
    if (!ringInView(x - view.camX, -view.depth, z - view.camZ, PUSH_REACH_R * radius, view)) return
    offer(source, x, z, vx, vz, radius, rippleRank((hypot(vx, vz) / 1.2).coerceIn(0.0, 1.0), src.dist))
}
