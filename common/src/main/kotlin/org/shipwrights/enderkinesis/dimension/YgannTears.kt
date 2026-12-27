package org.shipwrights.enderkinesis.dimension

import org.shipwrights.enderkinesis.client.SEA_EYE_SUBMERGE
import org.shipwrights.enderkinesis.client.seaEyeDensity
import org.shipwrights.enderkinesis.client.seaValueNoise
import org.shipwrights.enderkinesis.util.smoothstep
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

// Lantern Rise tears. The server and each client build the same TearPlan from the region seed and origin,
// so a (region, index) pair names one tear everywhere. Only the server decides when a tear pops.

/** The sea-eye lattice of YgannAbyssWrithingSea.drawEyes; a tear leaves one of its eyes. */
internal const val YGANN_EYE_SPACING: Double = 21.0
internal const val YGANN_EYE_JITTER: Double = 0.85
internal const val YGANN_EYE_PRESENCE_BAND: Double = 0.13

/** Share of sea eyes that cry: ~25 tears in the air within the 460-block eye field at mid-event (pick E3). */
internal const val TEAR_CHANCE: Double = 0.195
private const val TEAR_REACH = 420.0
private const val TEAR_DRIFT = 60.0
/** Bound (blocks) from the origin outside which no eye cries. */
internal const val TEAR_BOUND: Double = TEAR_REACH * 1.2 + TEAR_DRIFT + YGANN_EYE_SPACING
internal const val TEAR_RISE_HEIGHT: Double = 320.0
private const val TEAR_LIFT_START = 0.1
/** life = phase × this − release hash × [TEAR_RELEASE_SPREAD]. */
private const val TEAR_LIFE_RATE = 1.7
private const val TEAR_RELEASE_SPREAD = 0.7

/** Hard cap per region. About 2.3k eye cells lie in the bound; the chance tests leave far fewer. */
internal const val TEAR_MAX: Int = 256
internal const val TEAR_REGIONS_MAX: Int = 4
internal const val TEAR_POPPED_WORDS: Int = TEAR_MAX / 64

/** Radius (blocks) of the tear core that pops on contact. */
internal const val TEAR_HIT_RADIUS: Double = 0.4

/** Blocks a tear has risen from its start under the waves at [life] 0..1. */
internal fun tearLift(life: Double): Double = TEAR_RISE_HEIGHT * smoothstep(TEAR_LIFT_START, 1.0, life)

/** World y of the visual sea surface for a level whose lowest block is [minBuildHeight]. */
internal fun ygannSeaWorldY(minBuildHeight: Int): Double = minBuildHeight - 64.0 + YGANN_SEA_ABOVE_KILL_PLANE

/** True when a tear core at ([x], [y], [z]) with radius [r] touches the box. */
@Suppress("LongParameterList") // Scalars, so the per-tear test does not allocate.
internal fun tearTouchesBox(
    x: Double, y: Double, z: Double, r: Double,
    minX: Double, minY: Double, minZ: Double, maxX: Double, maxY: Double, maxZ: Double,
): Boolean {
    val dx = x - x.coerceIn(minX, maxX)
    val dy = y - y.coerceIn(minY, maxY)
    val dz = z - z.coerceIn(minZ, maxZ)
    return dx * dx + dy * dy + dz * dz <= r * r
}

/** One tear at one moment; [TearPlan.state] fills it. */
internal class TearState {
    var x = 0.0
    var y = 0.0
    var z = 0.0
    /** 0..1 through this tear's own life. */
    var life = 0.0
    var rise = 0.0
    /** Glow radius (blocks): 5 under the waves, 0.8 in the air. */
    var radius = 0.0
    var intensity = 0.0
    /** Per-tear hashes for the look (trail sway, shader seed). */
    var h = 0.0
    var h2 = 0.0
}

internal class TearPlan {
    var count = 0
        private set
    var seed = 0L
        private set
    var originX = 0.0
        private set
    var originZ = 0.0
        private set
    var axisX = 1.0
        private set
    var axisZ = 0.0
        private set
    var seaY = 0.0
        private set

    val cellX = IntArray(TEAR_MAX)
    val cellZ = IntArray(TEAR_MAX)
    val eyeX = DoubleArray(TEAR_MAX)
    val eyeZ = DoubleArray(TEAR_MAX)
    private val releaseHash = DoubleArray(TEAR_MAX)
    private val swayX = DoubleArray(TEAR_MAX)
    private val swayZ = DoubleArray(TEAR_MAX)
    private val strength = DoubleArray(TEAR_MAX)
    private val lookH = DoubleArray(TEAR_MAX)
    private val lookH2 = DoubleArray(TEAR_MAX)
    val popped = LongArray(TEAR_POPPED_WORDS)

    fun clear() {
        count = 0
        popped.fill(0L)
    }

    /** Picks the crying eyes. Bounded by the eye cells within [TEAR_BOUND] and by [TEAR_MAX]. */
    @Suppress("LongParameterList")
    fun build(seed: Long, originX: Double, originZ: Double, axisX: Double, axisZ: Double, seaY: Double) {
        this.seed = seed
        this.originX = originX
        this.originZ = originZ
        this.axisX = axisX
        this.axisZ = axisZ
        this.seaY = seaY
        popped.fill(0L)
        val salt = (seed xor (seed ushr 32)).toInt()
        // A fixed sample time: the eye field the player sees runs on wall clock, so the cue draws the crying eye.
        val eyeTime = ((seed ushr 16) and 0xFFFFL).toDouble()
        val c0x = floor((originX - TEAR_BOUND) / YGANN_EYE_SPACING).toInt()
        val c1x = floor((originX + TEAR_BOUND) / YGANN_EYE_SPACING).toInt()
        val c0z = floor((originZ - TEAR_BOUND) / YGANN_EYE_SPACING).toInt()
        val c1z = floor((originZ + TEAR_BOUND) / YGANN_EYE_SPACING).toInt()
        var n = 0
        for (cz in c0z..c1z) {
            for (cx in c0x..c1x) {
                if (n == TEAR_MAX) break
                if (ygannHash01(cx, cz, 103 xor salt) > TEAR_CHANCE) continue
                val ex = cx * YGANN_EYE_SPACING + (ygannHash01(cx, cz, 1) - 0.5) * YGANN_EYE_SPACING * YGANN_EYE_JITTER
                val ez = cz * YGANN_EYE_SPACING + (ygannHash01(cx, cz, 2) - 0.5) * YGANN_EYE_SPACING * YGANN_EYE_JITTER
                val h = ygannHash01(cx, cz, 104 xor salt)
                // The region drifts along the axis; it is sampled once, at the release, so a tear never blinks out.
                val releasePhase = TEAR_RELEASE_SPREAD * h / TEAR_LIFE_RATE
                val dx = ex - (originX + axisX * releasePhase * TEAR_DRIFT)
                val dz = ez - (originZ + axisZ * releasePhase * TEAR_DRIFT)
                val region = 1.0 - smoothstep(
                    0.45, 1.0,
                    sqrt(dx * dx + dz * dz) / TEAR_REACH + 0.4 * (seaValueNoise(ex / 200.0, ez / 200.0, 101) - 0.5),
                )
                if (ygannHash01(cx, cz, 112 xor salt) > region) continue
                val cellRand = ygannHash01(cx, cz, 0)
                if (smoothstep(cellRand, cellRand + YGANN_EYE_PRESENCE_BAND, seaEyeDensity(ex, ez, eyeTime)) < 0.5) continue
                cellX[n] = cx
                cellZ[n] = cz
                eyeX[n] = ex
                eyeZ[n] = ez
                releaseHash[n] = h
                swayX[n] = ygannHash01(cx, cz, 107 xor salt) * 6.0
                swayZ[n] = ygannHash01(cx, cz, 108 xor salt) * 6.0
                strength[n] = 0.5 + 0.5 * ygannHash01(cx, cz, 109 xor salt)
                lookH[n] = ygannHash01(cx, cz, 110 xor salt)
                lookH2[n] = ygannHash01(cx, cz, 111 xor salt)
                n++
            }
        }
        count = n
    }

    fun isPopped(i: Int): Boolean = ((popped[i ushr 6] ushr (i and 63)) and 1L) != 0L

    fun pop(i: Int) {
        require(i in 0 until count) { "tear $i of $count" }
        popped[i ushr 6] = popped[i ushr 6] or (1L shl (i and 63))
    }

    /** Event phase at which tear [i] leaves its eye. */
    fun releasePhase(i: Int): Double = TEAR_RELEASE_SPREAD * releaseHash[i] / TEAR_LIFE_RATE

    fun life(i: Int, phase: Double): Double = phase * TEAR_LIFE_RATE - releaseHash[i] * TEAR_RELEASE_SPREAD

    /** Fills [out] for tear [i] at the event [phase] and [elapsed] seconds; false when the tear is not out. */
    fun state(i: Int, phase: Double, elapsed: Double, out: TearState): Boolean {
        val p = life(i, phase)
        if (p < 0.0 || p > 1.0) return false
        val wob = smoothstep(0.1, 0.4, p)
        out.life = p
        out.rise = smoothstep(0.0, 0.75, p)
        out.x = eyeX[i] + sin(elapsed * 0.2 + swayX[i]) * 1.5 * wob
        out.z = eyeZ[i] + cos(elapsed * 0.17 + swayZ[i]) * 1.5 * wob
        out.y = seaY - SEA_EYE_SUBMERGE + tearLift(p)
        out.radius = 5.0 + (0.8 - 5.0) * out.rise
        val bright = smoothstep(0.0, 0.25, p) * (1.0 - smoothstep(0.8, 1.0, p))
        out.intensity = bright * (0.25 + 0.75 * out.rise) * strength[i]
        out.h = lookH[i]
        out.h2 = lookH2[i]
        return true
    }
}

/** The region seed of region [index] of an event with [seed]; the server sends it, so clients never derive it. */
internal fun tearRegionSeed(seed: Long, index: Int): Long = seed xor (index + 1L) * -7046029254386353131L
