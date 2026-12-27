package org.shipwrights.enderkinesis.client

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sqrt

// CPU copies of the ship material and crease outline shader math, for the tests and for the CPU gates.
// The GLSL is in shaders/include/ship_material/*.glsl and shaders/core/rendertype_lattice_crease_outline.fsh.

const val HULL_OUTLINE_END_SECONDS = 1.7f
const val HULL_WASH_END_SECONDS = 2.1f

// The front reaches the far end of the hull just before the fade of its effect starts (outline 0.8 s, wash 1.3 s).
const val HULL_OUTLINE_SWEEP_SECONDS = 0.75f
const val HULL_WASH_SWEEP_SECONDS = 1.25f
private const val MIN_REACH = 1f
private const val MAX_FRONT_SPEED = 2000f

// The wash packs its front speed into the time param: whole speed steps of 1/16 block/s, times 4, plus the seconds.
private const val SPEED_STEPS_PER_BLOCK = 16f
private const val TIME_SLOT = 4f

/**
 * Distance from the used-lattice centre to the farthest corner of the ship box. The max values are the exclusive
 * shipAABB max, so they are already the far block faces.
 */
@Suppress("LongParameterList") // A point and a box.
fun hullReach(
    cx: Float, cy: Float, cz: Float,
    minX: Int, minY: Int, minZ: Int, maxX: Int, maxY: Int, maxZ: Int,
): Float {
    val dx = maxOf(abs(cx - minX), abs(maxX - cx))
    val dy = maxOf(abs(cy - minY), abs(maxY - cy))
    val dz = maxOf(abs(cz - minZ), abs(maxZ - cz))
    return sqrt(dx * dx + dy * dy + dz * dz)
}

/** Blocks per second for a front that crosses [reach] blocks in [sweepSeconds]. */
fun hullFrontSpeed(reach: Float, sweepSeconds: Float): Float =
    (maxOf(reach, MIN_REACH) / sweepSeconds).coerceAtMost(MAX_FRONT_SPEED)

/** How far the assembly front is past a point [distance] blocks from the used lattice. */
fun hullFrontBehind(seconds: Float, speed: Float, distance: Float): Float = seconds * speed - distance

/** The wash time param. Rounds the speed up, so the front is never late. */
fun packWashTime(seconds: Float, speed: Float): Float = ceil(speed * SPEED_STEPS_PER_BLOCK) * TIME_SLOT + seconds

fun unpackWashSeconds(packed: Float): Float = packed - floor(packed / TIME_SLOT) * TIME_SLOT

fun unpackWashSpeed(packed: Float): Float = floor(packed / TIME_SLOT) / SPEED_STEPS_PER_BLOCK

/** The +3 outline strength on an edge pixel: 0 before the front, a bright head at the front, a fade to 1.7 s. */
fun hullOutlineAlpha(seconds: Float, behind: Float): Float {
    if (behind < 0f) return 0f
    val h = behind / 0.8f
    val head = exp(-h * h)
    return (1f - revealSmoothstep(0.8f, HULL_OUTLINE_END_SECONDS, seconds)) * (0.75f + 0.25f * head)
}

/** The +10 wash strength on a hull face, before the 0.32 colour scale. */
fun hullWashStrength(seconds: Float, behind: Float): Float =
    revealSmoothstep(-0.6f, 0.3f, behind) * exp(-maxOf(behind, 0f) / 3.5f) *
        (1f - revealSmoothstep(1.3f, HULL_WASH_END_SECONDS, seconds))

/**
 * Crease measure of three depth buffer values in a screen line. The buffer value is affine in 1 / view depth, so a
 * plane gives 0. A crease gives about the change of the surface slope, in tangent units.
 * [p22] is the projection z scale, [pixelTan] the tangent-space size of one pixel along the line.
 */
fun creaseMeasure(before: Float, centre: Float, after: Float, p22: Float, pixelTan: Float): Float {
    val ndcPlusP22 = abs(centre * 2f - 1f + p22)
    return abs(before + after - 2f * centre) * 2f / (maxOf(ndcPlusP22, 1e-9f) * pixelTan)
}

const val WYLLAND_RING_GLOW = 0.3f
const val WYLLAND_RING_WIDTH = 0.2f

/** The Wylland grip ring glow at [distance] blocks from the grip point. Zero at and past [radius]. */
fun wyllandRingGlow(distance: Float, ring: Float, radius: Float): Float {
    val x = distance / radius
    if (x >= 1f) return 0f
    val e = distance - ring
    val fall = (1f - x * x) * (1f - x * x)
    return WYLLAND_RING_GLOW * exp(-e * e / WYLLAND_RING_WIDTH) * fall
}
