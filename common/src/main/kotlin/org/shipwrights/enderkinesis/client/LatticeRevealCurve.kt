package org.shipwrights.enderkinesis.client

import kotlin.math.exp
import kotlin.math.floor

// The "patches that join" reveal of a new lattice sea. shaders/include/lattice_reveal.glsl has the same math;
// change them together. Float math and an integer hash keep the CPU and GPU patches the same.

/** After this time, in seconds, the sea shows at full everywhere. */
const val REVEAL_END_SECONDS = 2.1f

private const val NOISE_SCALE = 0.12f
private const val DRIFT_PER_SECOND = 0.04f
private const val THRESHOLD_START = 1.05f
private const val THRESHOLD_END = -0.1f
private const val SWEEP_FROM = 0.2f
private const val SWEEP_TO = 1.9f
private const val PATCH_EDGE = 0.12f
private const val FADE_IN_SECONDS = 0.25f
private const val FOAM_OFFSET = 0.05f
private const val FOAM_WIDTH = 0.05f
private const val FOAM_FADE_FROM = 1.7f
private const val FOAM_FADE_TO = 2.0f
private const val FOAM_STRENGTH = 0.8f

/** The amplitude of the wave mesh where no patch is yet, as a part of the full swell. */
const val REVEAL_MIN_AMPLITUDE = 0.25f

internal fun revealSmoothstep(edge0: Float, edge1: Float, x: Float): Float {
    val t = ((x - edge0) / (edge1 - edge0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

internal fun revealHash(x: Int, y: Int): Float {
    var h = (x * 0x8DA6B343L.toInt()) xor (y * 0xD8163841L.toInt())
    h = h xor (h ushr 15)
    h *= 0x2C1B3C6D
    h = h xor (h ushr 12)
    h *= 0x297A2D39
    h = h xor (h ushr 15)
    return (h ushr 8) * (1f / 16_777_216f)
}

private fun valueNoise(x: Float, y: Float): Float {
    val fx = floor(x)
    val fy = floor(y)
    val ix = fx.toInt()
    val iy = fy.toInt()
    var u = x - fx
    var v = y - fy
    u = u * u * (3f - 2f * u)
    v = v * v * (3f - 2f * v)
    val a = revealHash(ix, iy)
    val b = revealHash(ix + 1, iy)
    val c = revealHash(ix, iy + 1)
    val d = revealHash(ix + 1, iy + 1)
    val low = a + (b - a) * u
    val high = c + (d - c) * u
    return low + (high - low) * v
}

/** The patch noise, 0 to 1, at a point in zone-local blocks. */
fun revealNoise(localX: Float, localZ: Float, seconds: Float, seedX: Float, seedZ: Float): Float {
    val px = localX * NOISE_SCALE + seedX + seconds * DRIFT_PER_SECOND
    val pz = localZ * NOISE_SCALE + seedZ
    return 0.55f * valueNoise(px, pz) +
        0.3f * valueNoise(px * 2.1f + 7f, pz * 2.1f + 7f) +
        0.15f * valueNoise(px * 4.3f + 3f, pz * 4.3f + 3f)
}

/** Noise above this value is sea. It sweeps down from above the noise range to below it. */
fun revealThreshold(seconds: Float): Float =
    THRESHOLD_START + (THRESHOLD_END - THRESHOLD_START) * revealSmoothstep(SWEEP_FROM, SWEEP_TO, seconds)

/** How much of the sea shows at a point with this noise, without the fade-in. */
fun revealPatch(noise: Float, seconds: Float): Float {
    val threshold = revealThreshold(seconds)
    return revealSmoothstep(threshold, threshold + PATCH_EDGE, noise)
}

fun revealFadeIn(seconds: Float): Float = revealSmoothstep(0f, FADE_IN_SECONDS, seconds)

/** The thin foam line on the young edge of a patch. */
fun revealFoam(noise: Float, seconds: Float): Float {
    val d = (noise - revealThreshold(seconds) - FOAM_OFFSET) / FOAM_WIDTH
    return exp(-d * d) * (1f - revealSmoothstep(FOAM_FADE_FROM, FOAM_FADE_TO, seconds)) * FOAM_STRENGTH
}

/** Patch coverage with the fade-in: the alpha factor of every sea draw at a point. */
fun revealCoverage(localX: Float, localZ: Float, seconds: Float, seedX: Float, seedZ: Float): Float {
    if (seconds < 0f || seconds >= REVEAL_END_SECONDS) return 1f
    return revealPatch(revealNoise(localX, localZ, seconds, seedX, seedZ), seconds) * revealFadeIn(seconds)
}

/** The swell scale of the wave mesh at a point: low where the patches have not come out yet. */
fun revealAmplitude(localX: Float, localZ: Float, seconds: Float, seedX: Float, seedZ: Float): Float {
    if (seconds < 0f || seconds >= REVEAL_END_SECONDS) return 1f
    val patch = revealPatch(revealNoise(localX, localZ, seconds, seedX, seedZ), seconds)
    return REVEAL_MIN_AMPLITUDE + (1f - REVEAL_MIN_AMPLITUDE) * revealSmoothstep(0f, 1f, patch)
}
