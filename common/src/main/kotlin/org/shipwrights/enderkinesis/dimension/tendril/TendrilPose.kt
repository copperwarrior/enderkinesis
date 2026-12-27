package org.shipwrights.enderkinesis.dimension.tendril

import org.joml.Quaterniond
import org.joml.Vector3d
import org.shipwrights.enderkinesis.dimension.TICKS_PER_SEC
import org.shipwrights.enderkinesis.dimension.ygannHash01
import org.shipwrights.enderkinesis.util.smoothstep
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

// The Tendril Rise timeline (180 s): warning, rise, up, leave. YgannSeaEvent.TENDRIL_RISE uses the same stage starts.
internal const val TENDRIL_WARN_SEC = 15.0
internal const val TENDRIL_RISE_SEC = 20.0
internal const val TENDRIL_UP_SEC = 125.0
internal const val TENDRIL_LEAVE_SEC = 20.0
internal const val TENDRIL_RISE_START = TENDRIL_WARN_SEC
internal const val TENDRIL_UP_START = TENDRIL_RISE_START + TENDRIL_RISE_SEC
internal const val TENDRIL_LEAVE_START = TENDRIL_UP_START + TENDRIL_UP_SEC
internal const val TENDRIL_TOTAL_SEC = TENDRIL_LEAVE_START + TENDRIL_LEAVE_SEC

/** Cross-fade from the rise clip into the sweep at the up start, and from the sweep into the leave at the leave start. */
internal const val TENDRIL_BLEND_SEC = 5.0

internal const val TENDRIL_COUNT = 3
internal val TENDRIL_HEIGHTS = doubleArrayOf(150.0, 250.0, 400.0)

/** At full rise this share of the height stays under the sea; before the rise the body waits this many heights lower. */
private const val TENDRIL_SINK = 0.14
private const val TENDRIL_DEPTH = 1.1

class TendrilSpec(
    val x: Double,
    val z: Double,
    val height: Double,
    val yaw: Double,
    val restPose: Int,
    /** Up clips in play order (indexes into [TendrilAnimSet.up]) and the event second each one starts. */
    val upClips: IntArray,
    val upStarts: DoubleArray,
    /** Clip time where the first up clip starts, so the three tendrils do not move in step. */
    val firstPhase: Double,
) {
    /** World blocks per model px. */
    fun blocksPerPx(rig: TendrilRig): Double = height / rig.referenceHeightPx

    /** Upper bound of the reach from the base, for culls. */
    val reach: Double get() = tendrilReach(height)

    /** The up clip that started last at [elapsed], or -1 before the up start. */
    fun upSegment(elapsed: Double): Int {
        var k = -1
        while (k + 1 < upStarts.size && upStarts[k + 1] <= elapsed) k++
        return k
    }

    fun upClipTime(k: Int, elapsed: Double): Double =
        (elapsed - upStarts[k]) * TENDRIL_UP_RATE + if (k == 0) firstPhase else 0.0
}

/** Loose upper bound of the reach from the base, for culls. */
fun tendrilReach(height: Double): Double = height * 1.25

/** The up clips play at this share of their authored speed (user pick: 5x slower). */
internal const val TENDRIL_UP_RATE = 0.2

/** Clip seconds between bound samples of each up clip phase; blends sample each 0.25 s of event time. */
private const val BOUND_CLIP_STEP = 0.25
private const val BOUND_BLEND_STEPS = 20
private const val BOUND_ONE_CLIP_STEP = 1.0 / 60.0

/** Largest horizontal bone reach plus half box diagonal over every pose and blend the event can show, per block of height. */
private val TENDRIL_BOUND_PER_HEIGHT: Double by lazy {
    val anim = YGANN_TENDRIL
    val scan = TendrilBoundScan(anim)
    for (rest in anim.rig.restPoses.indices) {
        scan.spec = TendrilSpec(0.0, 0.0, 1.0, 0.0, rest, IntArray(0), DoubleArray(0), 0.0)
        scan.oneClip(anim.rise)
        scan.oneClip(anim.leave)
        for (a in anim.up) {
            scan.oneClip(a)
            val phases = phaseSteps(a)
            for (j in 0 until phases) {
                val phase = a.length * j / phases
                scan.blends(anim.rise, TENDRIL_UP_START - TENDRIL_RISE_START, 1.0, a, phase, TENDRIL_UP_RATE)
                scan.blends(a, phase, TENDRIL_UP_RATE, anim.leave, 0.0, 1.0)
                for (b in anim.up) scan.blends(a, phase, TENDRIL_UP_RATE, b, 0.0, TENDRIL_UP_RATE)
            }
        }
    }
    scan.best
}

private fun phaseSteps(clip: TendrilClip): Int = ceil(clip.length / BOUND_CLIP_STEP).toInt()

private class TendrilBoundScan(val anim: TendrilAnimSet) {
    val pose = TendrilPose(anim.rig.bones.size)
    lateinit var spec: TendrilSpec
    var best = 0.0

    fun oneClip(clip: TendrilClip) {
        val n = ceil(clip.length / BOUND_ONE_CLIP_STEP).toInt()
        for (k in 0..n) take(clip, clip.length * k / n, clip, 0.0, 0.0)
    }

    /** A 5 s blend: [from] runs on from [fromTime], [to] starts at [toTime]; rates turn event seconds into clip seconds. */
    fun blends(from: TendrilClip, fromTime: Double, fromRate: Double, to: TendrilClip, toTime: Double, toRate: Double) {
        for (k in 0..BOUND_BLEND_STEPS) {
            val s = TENDRIL_BLEND_SEC * k / BOUND_BLEND_STEPS
            take(from, fromTime + s * fromRate, to, toTime + s * toRate, smoothstep(0.0, TENDRIL_BLEND_SEC, s))
        }
    }

    private fun take(from: TendrilClip, fromTime: Double, to: TendrilClip, toTime: Double, w: Double) {
        anim.sample(from, fromTime, spec, pose.angles, pose.moves)
        anim.sample(to, toTime, spec, pose.anglesTo, pose.movesTo)
        anim.placeBones(spec, w, 0.0, pose)
        for (b in anim.rig.bones.indices) {
            val c = pose.centre[b]
            val hx = anim.rig.halfExtent(spec, b, 0)
            val hy = anim.rig.halfExtent(spec, b, 1)
            val hz = anim.rig.halfExtent(spec, b, 2)
            best = max(best, sqrt(c.x * c.x + c.z * c.z) + sqrt(hx * hx + hy * hy + hz * hz))
        }
    }
}

/** Horizontal bound of a tendril of [height]: the farthest any bone box reaches from the base during the event. */
fun tendrilBound(height: Double): Double = TENDRIL_BOUND_PER_HEIGHT * height

/** One Tendril Rise. Immutable, so the server, physics and render threads can share it. */
class TendrilPlan(val seed: Long, val startTick: Long, val seaY: Double, val tendrils: Array<TendrilSpec>) {
    fun elapsed(gameTick: Long, partial: Double = 0.0): Double = (gameTick - startTick + partial) / TICKS_PER_SEC
}

private fun foldSeed(seed: Long): Int = (seed xor (seed ushr 32)).toInt()

private const val SALT_UP_CLIP = 310

/** Server and clients get the same look for tendril [i] from the event seed; the packet carries only place and height. */
fun tendrilPlan(anim: TendrilAnimSet, seed: Long, startTick: Long, seaY: Double, xs: DoubleArray, zs: DoubleArray, heights: DoubleArray): TendrilPlan {
    require(xs.size == zs.size && xs.size == heights.size && xs.size <= TENDRIL_COUNT) { "Bad tendril placement" }
    val s = foldSeed(seed)
    // Each clip plays one whole loop; a clip may not start inside the last blend window, so no blend overlaps the leave.
    val shortest = anim.up.minOf { it.length } / TENDRIL_UP_RATE
    val maxClips = ceil((TENDRIL_UP_SEC - TENDRIL_BLEND_SEC) / shortest).toInt() + 1
    val specs = Array(xs.size) { i ->
        val clips = IntArray(maxClips)
        val starts = DoubleArray(maxClips)
        var n = 0
        var at = TENDRIL_UP_START
        while (n < maxClips && at <= TENDRIL_LEAVE_START - TENDRIL_BLEND_SEC) {
            val c = (ygannHash01(i, s, SALT_UP_CLIP + n) * anim.up.size).toInt().coerceIn(0, anim.up.size - 1)
            clips[n] = c
            starts[n] = at
            at += anim.up[c].length / TENDRIL_UP_RATE
            n++
        }
        TendrilSpec(
            xs[i], zs[i], heights[i],
            yaw = ygannHash01(i, s, 301) * 2.0 * Math.PI,
            restPose = i % anim.rig.restPoses.size,
            upClips = clips.copyOf(n),
            upStarts = starts.copyOf(n),
            firstPhase = ygannHash01(i, s, 302) * anim.up[clips[0]].length,
        )
    }
    return TendrilPlan(seed, startTick, seaY, specs)
}

/** 0 under the sea, 1 fully up. */
fun tendrilRise(elapsed: Double): Double {
    val x = ((elapsed - TENDRIL_RISE_START) / TENDRIL_RISE_SEC).coerceIn(0.0, 1.0)
    val lv = ((elapsed - TENDRIL_LEAVE_START) / TENDRIL_LEAVE_SEC).coerceIn(0.0, 1.0)
    return x * x * (3.0 - 2.0 * x) * (1.0 - smoothstep(0.35, 1.0, lv))
}

/** Wake collar foam where the body breaks the water. */
fun tendrilFoam(elapsed: Double): Double {
    val x = (elapsed - TENDRIL_RISE_START) / TENDRIL_RISE_SEC
    val lv = (elapsed - TENDRIL_LEAVE_START) / TENDRIL_LEAVE_SEC
    val rise = if (x > 0.0 && x < 1.0) sin(Math.PI * x) else 0.0
    val leave = if (lv > 0.0 && lv < 1.0) 0.45 * sin(Math.PI * lv) else 0.0
    return max(rise, leave)
}

/** Sea signs: rings, bubbles, darkening, each 0..1. */
fun tendrilRings(elapsed: Double): Double {
    val w = TENDRIL_WARN_SEC
    val warn = smoothstep(0.0, 1.5, elapsed) * (1.0 - smoothstep(w + 0.5, w + 3.0, elapsed))
    val rise = 0.35 * smoothstep(w, w + 1.0, elapsed) *
        (1.0 - smoothstep(w + TENDRIL_RISE_SEC, w + TENDRIL_RISE_SEC + 2.0, elapsed))
    return max(warn, rise)
}

fun tendrilBubbles(elapsed: Double): Double {
    val w = TENDRIL_WARN_SEC
    return smoothstep(w * 0.25, w * 0.6, elapsed) * (1.0 - smoothstep(w + 0.5, w + 3.0, elapsed))
}

fun tendrilDark(elapsed: Double): Double =
    smoothstep(0.0, TENDRIL_WARN_SEC, elapsed) * (1.0 - smoothstep(TENDRIL_LEAVE_START, TENDRIL_TOTAL_SEC - 0.3, elapsed))

/** Half-width (blocks) of the root box, where the body meets the sea. */
fun TendrilRig.baseHalfWidth(spec: TendrilSpec): Double = bones[0].size[0] * 0.5 * spec.blocksPerPx(this)

/** World pose of each bone box. Each user owns one, so no thread shares the scratch. */
class TendrilPose(boneCount: Int) {
    /** World centre and turn of each bone box; the box half extents come from [halfExtent]. */
    val centre: Array<Vector3d> = Array(boneCount) { Vector3d() }
    val rotation: Array<Quaterniond> = Array(boneCount) { Quaterniond() }
    var baseY = 0.0
        internal set
    internal val angles = DoubleArray(boneCount * 3)
    internal val moves = DoubleArray(boneCount * 3)
    internal val anglesTo = DoubleArray(boneCount * 3)
    internal val movesTo = DoubleArray(boneCount * 3)
    internal val pivot: Array<Vector3d> = Array(boneCount) { Vector3d() }
    internal val modelRot: Array<Quaterniond> = Array(boneCount) { Quaterniond() }
    internal val local = Quaterniond()
    internal val localTo = Quaterniond()
    internal val world = Quaterniond()
    internal val tmp = Vector3d()
}

/** Half extent (blocks) of bone [b] along local [axis]. */
fun TendrilRig.halfExtent(spec: TendrilSpec, b: Int, axis: Int): Double = bones[b].size[axis] * 0.5 * spec.blocksPerPx(this)

internal fun TendrilAnimSet.sample(clip: TendrilClip, time: Double, spec: TendrilSpec, angles: DoubleArray, moves: DoubleArray) {
    rig.restPoses[spec.restPose].copyInto(angles)
    moves.fill(0.0)
    clip.addTo(time, angles, moves)
}

/** Weight of the later clip; the clips before and after go to [TendrilPose.angles] and [TendrilPose.anglesTo]. */
private fun TendrilAnimSet.sampleClips(spec: TendrilSpec, elapsed: Double, out: TendrilPose): Double {
    val k = spec.upSegment(elapsed)
    if (k < 0) {
        sample(rise, elapsed - TENDRIL_RISE_START, spec, out.angles, out.moves)
        return 0.0
    }
    val clip = up[spec.upClips[k]]
    val clipTime = spec.upClipTime(k, elapsed)
    val leaveT = elapsed - TENDRIL_LEAVE_START
    val from: TendrilClip
    val fromTime: Double
    val to: TendrilClip
    val toTime: Double
    val w: Double
    if (leaveT >= 0.0) {
        from = clip
        fromTime = clipTime
        to = leave
        toTime = leaveT
        w = smoothstep(0.0, TENDRIL_BLEND_SEC, leaveT)
    } else {
        from = if (k == 0) rise else up[spec.upClips[k - 1]]
        fromTime = if (k == 0) elapsed - TENDRIL_RISE_START else spec.upClipTime(k - 1, elapsed)
        to = clip
        toTime = clipTime
        w = smoothstep(0.0, TENDRIL_BLEND_SEC, elapsed - spec.upStarts[k])
    }
    if (w < 1.0) sample(from, fromTime, spec, out.angles, out.moves)
    if (w > 0.0) sample(to, toTime, spec, out.anglesTo, out.movesTo)
    return w
}

private fun blendMove(out: TendrilPose, k: Int, w: Double): Double = when {
    w <= 0.0 -> out.moves[k]
    w >= 1.0 -> out.movesTo[k]
    else -> out.moves[k] + (out.movesTo[k] - out.moves[k]) * w
}

/** The one pose function: server physics, entity pushes and the renderer all call it with the event time. */
fun TendrilAnimSet.pose(spec: TendrilSpec, elapsed: Double, seaY: Double, out: TendrilPose) {
    val w = sampleClips(spec, elapsed, out)
    val r = tendrilRise(elapsed)
    placeBones(spec, w, seaY - TENDRIL_SINK * spec.height - (1.0 - r) * TENDRIL_DEPTH * spec.height, out)
}

/** World boxes from the sampled clips in [out], blended by [w] (slerp for turns). */
internal fun TendrilAnimSet.placeBones(spec: TendrilSpec, w: Double, baseY: Double, out: TendrilPose) {
    val bones = rig.bones
    out.baseY = baseY
    // Model px are y down; a turn of pi about z puts them y up, as the entity renderer's (-1, -1, 1) scale does.
    out.world.rotationY(spec.yaw).rotateZ(Math.PI)
    val scale = spec.blocksPerPx(rig)
    val deg = Math.PI / 180.0
    for (i in bones.indices) {
        val bone = bones[i]
        val a = if (w >= 1.0) out.anglesTo else out.angles
        out.local.rotationZYX(a[i * 3 + 2] * deg, a[i * 3 + 1] * deg, a[i * 3] * deg)
        if (w > 0.0 && w < 1.0) {
            val b = out.anglesTo
            out.local.slerp(out.localTo.rotationZYX(b[i * 3 + 2] * deg, b[i * 3 + 1] * deg, b[i * 3] * deg), w)
        }
        val mx = blendMove(out, i * 3, w)
        val my = blendMove(out, i * 3 + 1, w)
        val mz = blendMove(out, i * 3 + 2, w)
        val p = out.pivot[i]
        val q = out.modelRot[i]
        if (bone.parent < 0) {
            p.set(mx, my, mz)
            q.set(out.local)
        } else {
            val pq = out.modelRot[bone.parent]
            pq.transform(out.tmp.set(bone.offset[0] + mx, bone.offset[1] + my, bone.offset[2] + mz), p).add(out.pivot[bone.parent])
            pq.mul(out.local, q)
        }
        val c = out.centre[i]
        q.transform(
            out.tmp.set(
                bone.from[0] + bone.size[0] * 0.5,
                bone.from[1] + bone.size[1] * 0.5,
                bone.from[2] + bone.size[2] * 0.5,
            ),
            c,
        ).add(p).mul(scale)
        out.world.transform(c).add(spec.x, out.baseY, spec.z)
        out.world.mul(q, out.rotation[i])
    }
}
