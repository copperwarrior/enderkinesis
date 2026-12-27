package org.shipwrights.enderkinesis.worldgen.fragment

import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** SplitMix64 finaliser. Stable across runs and JVMs, unlike [Any.hashCode] of most objects. */
fun mix64(value: Long): Long {
    var z = value + -0x61c8864680b583ebL
    z = (z xor (z ushr 30)) * -0x40a7b892e31b1a47L
    z = (z xor (z ushr 27)) * -0x6b2fb644ecceee15L
    return z xor (z ushr 31)
}

fun hashOf(a: Long, b: Long): Long = mix64(a xor mix64(b))

fun hashOf(a: Long, b: Long, c: Long): Long = mix64(hashOf(a, b) xor mix64(c + 0x2545f4914f6cdd1dL))

private const val UNIT_53 = 1.0 / (1L shl 53)

/** A value in [0, 1) from the top 53 bits of [hash]. */
fun unitOf(hash: Long): Double = (hash ushr 11) * UNIT_53

const val QUARRY_MIN_RADIUS = 10_000_000.0
const val QUARRY_MAX_RADIUS = 25_000_000.0

/** A slot holds one fragment column; 3x3 chunks lets the spot move inside it and still fit the widest outline. */
const val SLOT_CHUNKS = 3
const val SLOTS_PER_SIDE = 5
const val SLOTS_PER_QUARRY = SLOTS_PER_SIDE * SLOTS_PER_SIDE
const val QUARRY_CHUNKS = SLOT_CHUNKS * SLOTS_PER_SIDE

/** vs-core ChunkAllocator makes block z 12,288,000..28,672,000 shipyard in every dimension, and VS2 skips worldgen there. */
const val SHIPYARD_MIN_BLOCK_Z = 12_288_000.0

class QuarryCorner(val chunkX: Int, val chunkZ: Int) {
    fun slotChunkX(slot: Int): Int = chunkX + (slot % SLOTS_PER_SIDE) * SLOT_CHUNKS
    fun slotChunkZ(slot: Int): Int = chunkZ + (slot / SLOTS_PER_SIDE) * SLOT_CHUNKS
}

/** The low chunk corner of quarry [index] of a source dimension: 10–25 M blocks out, fixed by the seed, south of the shipyard band. */
fun quarryCorner(seed: Long, dimensionId: String, index: Int): QuarryCorner {
    require(index >= 0) { "quarry index $index" }
    val h = hashOf(seed, dimensionId.hashCode().toLong(), index.toLong())
    val angle = unitOf(h) * 2.0 * PI
    val radius = QUARRY_MIN_RADIUS + unitOf(mix64(h)) * (QUARRY_MAX_RADIUS - QUARRY_MIN_RADIUS)
    val x = radius * cos(angle)
    val width = QUARRY_CHUNKS * 16.0
    var z = radius * sin(angle)
    if (z + width >= SHIPYARD_MIN_BLOCK_Z) z = -z - width
    return QuarryCorner(floor(x / 16.0).toInt(), floor(z / 16.0).toInt())
}

/** Smooth 2D value noise in [0, 1). */
fun valueNoise(seed: Long, x: Double, y: Double): Double {
    val x0 = floor(x)
    val y0 = floor(y)
    val fx = x - x0
    val fy = y - y0
    val sx = fx * fx * (3.0 - 2.0 * fx)
    val sy = fy * fy * (3.0 - 2.0 * fy)
    val ix = x0.toLong()
    val iy = y0.toLong()
    val a = unitOf(hashOf(seed, ix, iy))
    val b = unitOf(hashOf(seed, ix + 1, iy))
    val c = unitOf(hashOf(seed, ix, iy + 1))
    val d = unitOf(hashOf(seed, ix + 1, iy + 1))
    val top = a + (b - a) * sx
    val bottom = c + (d - c) * sx
    return top + (bottom - top) * sy
}

private val HARMONICS = intArrayOf(2, 3, 5, 7)
private val HARMONIC_AMPS = doubleArrayOf(0.16, 0.10, 0.06, 0.04)

/** Most the outline can grow past [FragmentOutline.radius]. */
val OUTLINE_GROWTH: Double = 1.0 + HARMONIC_AMPS.sum()

private const val DEPTH_PER_RADIUS = 1.5
private const val JAG_PER_RADIUS = 0.5
private const val SPIKE_PER_RADIUS = 0.6
private const val SPIKE_CHANCE = 0.1
private const val JAG_SCALE = 0.31
private const val TOP_JAG = 3.0
private const val TOP_JAG_SCALE = 0.4

/**
 * The plan outline and underside of one fragment, in blocks from its centre column.
 * Random harmonics make the rim organic; the underside tapers to a ragged keel.
 */
class FragmentOutline(seed: Long, val radius: Double) {
    private val amps = DoubleArray(HARMONICS.size)
    private val phases = DoubleArray(HARMONICS.size)
    private val jagSeed = mix64(seed xor 0x6a09e667f3bcc909L)
    private val spikeSeed = mix64(seed xor 0x3c6ef372fe94f82bL)
    private val topSeed = mix64(seed xor 0x510e527fade682d1L)

    init {
        require(radius > 0.0 && radius.isFinite()) { "radius $radius" }
        var h = seed
        for (i in HARMONICS.indices) {
            h = mix64(h)
            amps[i] = HARMONIC_AMPS[i] * (0.4 + 0.6 * unitOf(h))
            h = mix64(h)
            phases[i] = unitOf(h) * 2.0 * PI
        }
    }

    /** Largest |dx| or |dz| of a kept column. */
    val reach: Int = ceil(radius * OUTLINE_GROWTH).toInt()

    /** Largest value of [depth]. */
    val maxDepth: Int = ceil(radius * (DEPTH_PER_RADIUS + JAG_PER_RADIUS / 2.0 + SPIKE_PER_RADIUS)).toInt() + 1

    fun edge(angle: Double): Double {
        var factor = 1.0
        for (i in HARMONICS.indices) factor += amps[i] * sin(HARMONICS[i] * angle + phases[i])
        return radius * factor
    }

    fun contains(dx: Int, dz: Int): Boolean {
        val d = sqrt((dx * dx + dz * dz).toDouble())
        return d <= edge(atan2(dz.toDouble(), dx.toDouble()))
    }

    /** Blocks below the cut level that the column at (dx, dz) keeps: deep at the centre, shallow and ragged at the rim. */
    fun depth(dx: Int, dz: Int): Int {
        val d = sqrt((dx * dx + dz * dz).toDouble())
        val t = (d / edge(atan2(dz.toDouble(), dx.toDouble()))).coerceIn(0.0, 1.0)
        val taper = (1.0 - t.pow(1.6)).coerceAtLeast(0.0).pow(0.7)
        val jag = (valueNoise(jagSeed, dx * JAG_SCALE, dz * JAG_SCALE) - 0.5) * radius * JAG_PER_RADIUS
        val spikeRoll = unitOf(hashOf(spikeSeed, dx.toLong(), dz.toLong()))
        val spike = if (spikeRoll < SPIKE_CHANCE) spikeRoll / SPIKE_CHANCE * radius * SPIKE_PER_RADIUS * (1.0 - t) else 0.0
        val depth = radius * DEPTH_PER_RADIUS * taper + jag * taper + spike
        return max(1, depth.toInt()).coerceAtMost(maxDepth)
    }

    /** Blocks that the top cut drops at (dx, dz), so a cave roof sliced through does not end in a flat plane. */
    fun topDrop(dx: Int, dz: Int): Int = (valueNoise(topSeed, dx * TOP_JAG_SCALE, dz * TOP_JAG_SCALE) * TOP_JAG).toInt()
}

/**
 * Offsets for the members of one cluster: the first at the origin, the rest within [spread] blocks and at
 * least [minGap] apart. Fewer come back when the tries run out.
 */
fun clusterOffsets(seed: Long, count: Int, spread: Int, verticalSpread: Int, minGap: Int): List<IntArray> {
    require(count >= 1 && spread >= 0 && verticalSpread >= 0 && minGap >= 0)
    val out = ArrayList<IntArray>(count)
    out.add(intArrayOf(0, 0, 0))
    val gapSq = minGap.toLong() * minGap
    var h = seed
    var tries = count * CLUSTER_TRIES_PER_MEMBER
    while (out.size < count && tries-- > 0) {
        h = mix64(h)
        val angle = unitOf(h) * 2.0 * PI
        h = mix64(h)
        val r = sqrt(unitOf(h)) * spread
        h = mix64(h)
        val dy = ((unitOf(h) * 2.0 - 1.0) * verticalSpread).toInt()
        val candidate = intArrayOf((r * cos(angle)).toInt(), dy, (r * sin(angle)).toInt())
        val clear = out.all { o ->
            val dx = (o[0] - candidate[0]).toLong()
            val dz = (o[2] - candidate[2]).toLong()
            val ddy = (o[1] - candidate[1]).toLong()
            dx * dx + dz * dz + ddy * ddy >= gapSq
        }
        if (clear) out.add(candidate)
    }
    return out
}

private const val CLUSTER_TRIES_PER_MEMBER = 16

private const val YAW_SALT = 0x1f83d9abfb41bd6bL

/** Yaw of the fragment ship about world Y in radians, [0, 2π); the site seed fixes it, so a rebuild gives the same turn. */
fun fragmentYaw(siteSeed: Long): Double = unitOf(hashOf(siteSeed, YAW_SALT)) * 2.0 * PI

/** Concretions that hold [massKg] aloft when each carries [capKgPerConcretion]; never fewer than one. */
fun concretionCount(massKg: Double, capKgPerConcretion: Double): Int {
    require(capKgPerConcretion > 0.0 && capKgPerConcretion.isFinite()) { "cap $capKgPerConcretion" }
    require(massKg >= 0.0 && massKg.isFinite()) { "mass $massKg" }
    return max(1, ceil(massKg / capKgPerConcretion).toInt())
}

/**
 * The teleport newPos that puts shipyard [shipCentre] at [siteCentre] under [yaw]. VS2's teleport maps the ship's OLD
 * positionInShip (its COM) to newPos + R·(newPosInShip − old), so the point at newPos is [oldPosInShip], not newPosInShip.
 */
fun fragmentTeleportPos(siteCentre: Vector3dc, shipCentre: Vector3dc, oldPosInShip: Vector3dc, yaw: Quaterniondc, dest: Vector3d): Vector3d =
    dest.set(oldPosInShip).sub(shipCentre).rotate(yaw).add(siteCentre)
