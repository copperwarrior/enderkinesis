package org.shipwrights.enderkinesis.client

import org.shipwrights.enderkinesis.dimension.ygannHash01
import org.shipwrights.enderkinesis.util.smoothstep
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.tanh

// Height field of the Ygann Abyss writhing sea. The hash, value noise, far swell, swell region and flow
// angle have twins in rendertype_ygann_writhing_sea.fsh; change both together.

internal const val SEA_HEIGHT: Double = 30.0
/** fBm output peaks near ±0.5, so this is the height that maps to full shade. */
internal const val SEA_SHADE_AMP: Double = SEA_HEIGHT * 0.5

/** Wave-travel angle of writhing_mass_sea.png in uv space; its crests run at 138°. */
internal const val SEA_TILE_TRAVEL: Double = 48.0 * Math.PI / 180.0

/** Soft cap on crest height. It must stay under the sky pass DEPTH_MIN (24), or crests cross the horizon. */
internal const val SEA_CREST_CAP: Double = 22.0
private const val CREST_KNEE: Double = 16.0

/** Upper bound of |height| for the flat-proxy view cull: 200k samples gave −24 to +21.7, and the Deep Drum adds up to ±12. */
internal const val SEA_HEIGHT_BOUND: Double = 44.0

/** Radii (blocks): the finest octave fades out from DETAIL_NEAR to DETAIL_FAR; the grid's own waves from DETAIL_FAR to GRID_RIM. */
internal const val SEA_DETAIL_NEAR: Double = 150.0
internal const val SEA_DETAIL_FAR: Double = 360.0
internal const val SEA_GRID_RIM: Double = 576.0

private const val RICH_BASE_LEN = 400.0
private const val RICH_OCTAVES = 5
private const val RICH_RIDGED_OCTAVE = 2
private const val GOLDEN_C = -0.7373666964241158 // cos(2.39996)
private const val GOLDEN_S = 0.6754926757593941 // sin(2.39996)

private const val WARP_LEN = 200.0
private const val WARP_FLOW = 0.05
private const val WARP_BLOCKS = 40.0

private const val SWELL_REGION_LEN = 1700.0
private const val SWELL_DRIFT_X = 0.0011
private const val SWELL_DRIFT_Z = -0.0007

private const val FAR_SWELL_LEN = 400.0
private const val FAR_SWELL_HEIGHT = 21.0

private const val FLOW_DIR_LEN = 2600.0
private const val FLOW_SPEED_LEN = 1300.0
private const val FLOW_PHASE_LEN = 900.0
private const val FLOW_PERIOD = 48.0
private const val FLOW_SPEED = 1.2
private const val FLOW_TURN = 5.0

private const val FBM_ROT_C = 0.80
private const val FBM_ROT_S = 0.60
private const val FBM_GAIN = 0.58

// A table, not cos/sin per corner: a grid frame makes ~200k gradient lookups.
private const val GRAD_STEPS = 1024
private val GRAD_X = DoubleArray(GRAD_STEPS) { cos(it * 2.0 * Math.PI / GRAD_STEPS) }
private val GRAD_Z = DoubleArray(GRAD_STEPS) { sin(it * 2.0 * Math.PI / GRAD_STEPS) }

/** Integer hash to [0, 1]. Stable per (x, z, seed). */
internal fun seaHash01(x: Int, z: Int, seed: Int): Double = ygannHash01(x, z, seed)

/** Smoothstep-weighted value noise in [0, 1]. */
internal fun seaValueNoise(px: Double, pz: Double, seed: Int): Double {
    val xi = floor(px).toInt()
    val zi = floor(pz).toInt()
    val fx = px - xi
    val fz = pz - zi
    val u = fx * fx * (3.0 - 2.0 * fx)
    val w = fz * fz * (3.0 - 2.0 * fz)
    val a = seaHash01(xi, zi, seed).let { it + (seaHash01(xi + 1, zi, seed) - it) * u }
    val b = seaHash01(xi, zi + 1, seed).let { it + (seaHash01(xi + 1, zi + 1, seed) - it) * u }
    return a + (b - a) * w
}

/** Quintic-faded gradient noise in about [−0.71, 0.71]. */
internal fun seaGradientNoise(px: Double, pz: Double, seed: Int): Double {
    val xi = floor(px).toInt()
    val zi = floor(pz).toInt()
    val fx = px - xi
    val fz = pz - zi
    val u = fx * fx * fx * (fx * (fx * 6.0 - 15.0) + 10.0)
    val w = fz * fz * fz * (fz * (fz * 6.0 - 15.0) + 10.0)
    val a = gradDot(xi, zi, seed, fx, fz)
    val b = gradDot(xi + 1, zi, seed, fx - 1.0, fz)
    val c = gradDot(xi, zi + 1, seed, fx, fz - 1.0)
    val d = gradDot(xi + 1, zi + 1, seed, fx - 1.0, fz - 1.0)
    val ab = a + (b - a) * u
    val cd = c + (d - c) * u
    return ab + (cd - ab) * w
}

private fun gradDot(x: Int, z: Int, seed: Int, dx: Double, dz: Double): Double {
    val k = (seaHash01(x, z, seed) * GRAD_STEPS).toInt() and (GRAD_STEPS - 1)
    return GRAD_X[k] * dx + GRAD_Z[k] * dz
}

/** Value-noise fBm in about [−0.5, 0.5]; [detail] scales only the finest octave. */
internal fun seaFbm(x0: Double, z0: Double, octaves: Int, detail: Double): Double {
    var x = x0
    var z = z0
    var amp = 0.5
    var sum = 0.0
    for (i in 0 until octaves) {
        val a = if (i == octaves - 1) amp * detail else amp
        sum += a * (seaValueNoise(x, z, 70 + i) - 0.5)
        val rx = (FBM_ROT_C * x + FBM_ROT_S * z) * 2.0
        val rz = (-FBM_ROT_S * x + FBM_ROT_C * z) * 2.0
        x = rx
        z = rz
        amp *= FBM_GAIN
    }
    return sum
}

/** 5 gradient octaves, 400 to 25 blocks, golden-angle turns, one ridged octave. [detail] scales the finest. */
internal fun seaFbmRich(wx: Double, wz: Double, detail: Double): Double {
    var qx = wx / RICH_BASE_LEN
    var qz = wz / RICH_BASE_LEN
    var amp = 0.42
    var sum = 0.0
    for (i in 0 until RICH_OCTAVES) {
        val a = if (i == RICH_OCTAVES - 1) amp * detail else amp
        if (a != 0.0) {
            var n = seaGradientNoise(qx, qz, 90 + i)
            if (i == RICH_RIDGED_OCTAVE) n = (0.32 - abs(n)) * 1.3
            sum += a * n
        }
        val lacunarity = if (i % 2 == 0) 2.07 else 1.93
        val rx = (GOLDEN_C * qx + GOLDEN_S * qz) * lacunarity
        val rz = (-GOLDEN_S * qx + GOLDEN_C * qz) * lacunarity
        qx = rx
        qz = rz
        amp *= if (i == 0) 0.75 else 0.6
    }
    return sum
}

/** 0 = calm region, 1 = heaving region. A 1.7 km mask that drifts slowly. */
internal fun seaSwellRegion(wx: Double, wz: Double, t: Double): Double = smoothstep(
    0.3, 0.7,
    seaValueNoise(wx / SWELL_REGION_LEN + t * SWELL_DRIFT_X, wz / SWELL_REGION_LEN + t * SWELL_DRIFT_Z, 11),
)

/** Shader uniform for [seaSwellRegion]'s drift, in lattice units. */
internal fun seaSwellDriftX(t: Double): Double = t * SWELL_DRIFT_X
internal fun seaSwellDriftZ(t: Double): Double = t * SWELL_DRIFT_Z

/** The one swell shared by the grid height and the backdrop shade (400 + 200 block octaves). */
internal fun seaFarSwell(wx: Double, wz: Double, region: Double): Double =
    seaFbm(wx / FAR_SWELL_LEN, wz / FAR_SWELL_LEN, 2, 1.0) * FAR_SWELL_HEIGHT * (0.4 + 1.1 * region)

/** Fades the far swell into the horizon feather, from 4° down to 0.3° below the horizon. */
internal fun seaHorizonRelief(thetaDeg: Double): Double = smoothstep(0.3, 4.0, thetaDeg)

/** Global current heading (radians): sines with incommensurate periods, so it never repeats. Per frame. */
internal fun seaFlowWander(t: Double): Double =
    1.3 * sin(t * 0.0123) + 0.9 * sin(t * 0.0115 + 1.0) + 0.6 * sin(t * 0.0031 * 2.236)

/** Local current heading (radians) in the x/z plane. */
internal fun seaFlowAngle(wx: Double, wz: Double, wander: Double): Double =
    wander + FLOW_TURN * (seaValueNoise(wx / FLOW_DIR_LEN, wz / FLOW_DIR_LEN, 17) - 0.5)

/** Warped rich fBm, in blocks. */
private fun seaCore(wx: Double, wz: Double, t: Double, detail: Double, warp: Double): Double {
    val bx = wx / WARP_LEN
    val bz = wz / WARP_LEN
    val qx = seaGradientNoise(bx + t * WARP_FLOW, bz, 31)
    val qz = seaGradientNoise(bx, bz - t * WARP_FLOW, 32)
    return seaFbmRich(wx + warp * WARP_BLOCKS * qx, wz + warp * WARP_BLOCKS * qz, detail) * SEA_HEIGHT
}

/**
 * The grid's own waves (blocks), carried by the local current. Two flow-map phases half a period apart
 * hide each phase's reset; the per-region phase offset hides the blend pulse.
 */
internal fun seaOwnWaves(wx: Double, wz: Double, t: Double, detail: Double, region: Double, wander: Double): Double {
    val angle = seaFlowAngle(wx, wz, wander)
    val reach = (0.5 + 1.2 * seaValueNoise(wx / FLOW_SPEED_LEN, wz / FLOW_SPEED_LEN, 19)) * FLOW_PERIOD * FLOW_SPEED
    val fx = cos(angle) * reach
    val fz = sin(angle) * reach
    val phase = t / FLOW_PERIOD + seaValueNoise(wx / FLOW_PHASE_LEN, wz / FLOW_PHASE_LEN, 13) * 2.0
    val f1 = phase - floor(phase)
    val f2 = (phase + 0.5) - floor(phase + 0.5)
    val blend = abs(2.0 * f1 - 1.0)
    val warp = 1.6 + 3.0 * region
    val a = seaCore(wx - fx * f1, wz - fz * f1, t, detail, warp)
    val b = seaCore(wx - fx * f2, wz - fz * f2, t, detail, warp)
    return (a + (b - a) * blend) * (0.22 + 1.33 * region)
}

internal fun seaDetail(r: Double): Double = 1.0 - smoothstep(SEA_DETAIL_NEAR, SEA_DETAIL_FAR, r)

/** 0 at [SEA_GRID_RIM], so there the grid shows only the far swell, which the backdrop shows too. */
internal fun seaWaveFade(r: Double): Double = 1.0 - smoothstep(SEA_DETAIL_FAR, SEA_GRID_RIM, r)

internal fun seaGridHeight(farSwell: Double, ownWaves: Double, waveFade: Double): Double =
    seaSoftCrest(farSwell + waveFade * ownWaves)

/** Identity below the knee, then eases toward [SEA_CREST_CAP]. Troughs are not touched. */
internal fun seaSoftCrest(h: Double): Double {
    if (h <= CREST_KNEE) return h
    val room = SEA_CREST_CAP - CREST_KNEE
    return CREST_KNEE + room * tanh((h - CREST_KNEE) / room)
}

/** Grey shade for a height; the grid and the backdrop must both use it, or the rim shows a seam. */
internal fun seaShade(h: Double): Double = (0.5 + 0.62 * h / SEA_SHADE_AMP).coerceIn(0.12, 1.0)

// Crest basis of writhing_mass_sea.png (crest at 138°, normal at 48°), as in the shader.
private const val CREST_X = -0.743
private const val CREST_Z = 0.669
private const val NORMAL_X = 0.669
private const val NORMAL_Z = 0.743

/**
 * Twin of `tileCoord` in the sea shader, for tests. ([u], [v]) is a texture-space offset from the hex centre.
 * The texture maps world by a stretch of [acrossLen] along the crest normal and [alongLen] along the crest
 * (equal lengths = the base tile). Turn so the local current maps onto [SEA_TILE_TRAVEL], then apply
 * crest-keeping [state] 0..3. Result in [out].
 */
internal fun seaTileTransform(
    state: Int, flowAngle: Double, u: Double, v: Double, out: DoubleArray,
    acrossLen: Double = 1.0, alongLen: Double = 1.0,
) {
    require(state in 0..3) { "state $state" }
    // toTex = n·nᵀ/across + c·cᵀ/along; toWorld is its exact inverse.
    val m00 = NORMAL_X * NORMAL_X / acrossLen + CREST_X * CREST_X / alongLen
    val m01 = NORMAL_X * NORMAL_Z / acrossLen + CREST_X * CREST_Z / alongLen
    val m11 = NORMAL_Z * NORMAL_Z / acrossLen + CREST_Z * CREST_Z / alongLen
    val det = m00 * m11 - m01 * m01
    val dx = (m11 * u - m01 * v) / det
    val dz = (-m01 * u + m00 * v) / det
    val a = SEA_TILE_TRAVEL - flowAngle
    val c = cos(a)
    val s = sin(a)
    val rx = c * dx - s * dz
    val rz = s * dx + c * dz
    val ru = m00 * rx + m01 * rz
    val rv = m01 * rx + m11 * rz
    when (state) {
        1 -> { out[0] = -rv; out[1] = -ru }
        2 -> { out[0] = rv; out[1] = ru }
        3 -> { out[0] = -ru; out[1] = -rv }
        else -> { out[0] = ru; out[1] = rv }
    }
}
