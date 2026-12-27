package org.shipwrights.enderkinesis.client

import net.minecraft.Util
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.resources.sounds.SimpleSoundInstance
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundSource
import net.minecraft.util.RandomSource
import org.joml.Vector3d
import org.shipwrights.enderkinesis.dimension.TEAR_MAX
import org.shipwrights.enderkinesis.dimension.TEAR_POPPED_WORDS
import org.shipwrights.enderkinesis.dimension.TEAR_REGIONS_MAX
import org.shipwrights.enderkinesis.dimension.TICKS_PER_SEC
import org.shipwrights.enderkinesis.dimension.TearPlan
import org.shipwrights.enderkinesis.dimension.TearState
import org.shipwrights.enderkinesis.dimension.YgannAbyss
import org.shipwrights.enderkinesis.dimension.YgannSeaEvent
import org.shipwrights.enderkinesis.dimension.tearRegionSeed
import org.shipwrights.enderkinesis.registry.EKSounds
import kotlin.math.roundToLong

/** One tear that shows this frame. */
internal class TearView {
    val s = TearState()
    var eyeX = 0.0
    var eyeZ = 0.0
    var cellX = 0
    var cellZ = 0
    var seaY = 0.0
}

/**
 * The Lantern Rise tears on this client. In the Abyss they are the server's plans, with its pops;
 * in another dimension (the Absent view) one plan goes ahead of the camera and never pops. Render thread only.
 */
internal object YgannTearClient {

    private const val RELEASE_HEAR_RANGE = 96.0
    private const val FLASH_MAX = 16
    private val heard = Vector3d()
    internal const val FLASH_MS = 500L

    private var serverStart = Long.MIN_VALUE
    private var serverRegions = 0
    private val rOriginX = DoubleArray(TEAR_REGIONS_MAX)
    private val rOriginZ = DoubleArray(TEAR_REGIONS_MAX)
    private val rAxisX = DoubleArray(TEAR_REGIONS_MAX)
    private val rAxisZ = DoubleArray(TEAR_REGIONS_MAX)
    private val rSeed = LongArray(TEAR_REGIONS_MAX)
    private val rPopped = Array(TEAR_REGIONS_MAX) { LongArray(TEAR_POPPED_WORDS) }
    private var dirty = false

    private val plans = Array(TEAR_REGIONS_MAX) { TearPlan() }
    private var planCount = 0
    private var builtStart = Double.NaN
    private var builtLocal = false
    private var lastPhase = 0.0

    val views = Array(TEAR_REGIONS_MAX * TEAR_MAX) { TearView() }
    var viewCount = 0
        private set

    private val flashX = DoubleArray(FLASH_MAX)
    private val flashY = DoubleArray(FLASH_MAX)
    private val flashZ = DoubleArray(FLASH_MAX)
    private val flashMs = LongArray(FLASH_MAX)
    private var flashNext = 0
    private val scratch = TearState()
    private val random = RandomSource.create()

    /** From the state packet: the regions of the running Lantern Rise (none for other events). */
    internal fun schedule(startTick: Long, count: Int, data: DoubleArray, seeds: LongArray, popped: Array<LongArray>) {
        serverStart = startTick
        serverRegions = count.coerceIn(0, TEAR_REGIONS_MAX)
        for (r in 0 until serverRegions) {
            rOriginX[r] = data[r * 4]
            rOriginZ[r] = data[r * 4 + 1]
            rAxisX[r] = data[r * 4 + 2]
            rAxisZ[r] = data[r * 4 + 3]
            rSeed[r] = seeds[r]
            popped[r].copyInto(rPopped[r])
        }
        dirty = true
    }

    /** From the pop packet. The tear hides, and a flash and a sound show the pop where the server saw it. */
    internal fun pop(startTick: Long, region: Int, tear: Int, popTick: Long) {
        if (startTick != serverStart || region !in 0 until serverRegions || tear !in 0 until TEAR_MAX) return
        val words = rPopped[region]
        words[tear ushr 6] = words[tear ushr 6] or (1L shl (tear and 63))
        if (builtLocal || region >= planCount) return
        val plan = plans[region]
        if (tear >= plan.count || plan.isPopped(tear)) return
        plan.pop(tear)
        val elapsed = (popTick - startTick) / TICKS_PER_SEC
        if (!plan.state(tear, elapsed / YgannSeaEvent.LANTERN_RISE.durationSec, elapsed, scratch)) return
        val k = flashNext
        flashX[k] = scratch.x
        flashY[k] = scratch.y
        flashZ[k] = scratch.z
        flashMs[k] = Util.getMillis()
        flashNext = (k + 1) % FLASH_MAX
        play(EKSounds.YGANN_SEA_TEAR_POP.get(), scratch.x, scratch.y, scratch.z)
    }

    internal fun stop() {
        planCount = 0
        viewCount = 0
        builtStart = Double.NaN
    }

    /** Runs each sky frame while the Lantern Rise is active, after [YgannSeaEventClock.update]. */
    @Suppress("UNUSED_PARAMETER") // the caller in YgannAbyssWrithingSea passes the full camera position
    internal fun update(level: ClientLevel, camX: Double, camY: Double, camZ: Double, seaWorldY: Double) {
        val frame = YgannSeaEventClock.frame
        val inAbyss = level.dimension() == YgannAbyss.LEVEL_KEY
        if (frame.startTime != builtStart || builtLocal == inAbyss || (inAbyss && dirty)) {
            build(frame, inAbyss, seaWorldY, camX, camZ)
        }
        val phase = frame.phase
        val elapsed = frame.elapsed
        var n = 0
        for (r in 0 until planCount) {
            val plan = plans[r]
            for (i in 0 until plan.count) {
                if (plan.isPopped(i)) continue
                val release = plan.releasePhase(i)
                if (release > lastPhase && release <= phase) heardRelease(plan, i, camX, camZ)
                val v = views[n]
                if (!plan.state(i, phase, elapsed, v.s)) continue
                v.eyeX = plan.eyeX[i]
                v.eyeZ = plan.eyeZ[i]
                v.cellX = plan.cellX[i]
                v.cellZ = plan.cellZ[i]
                v.seaY = plan.seaY
                n++
            }
        }
        viewCount = n
        lastPhase = phase
    }

    /** Flash [k]'s age (0..1) at [nowMs], or −1 when it is over. */
    internal fun flashAge(k: Int, nowMs: Long): Double {
        val age = nowMs - flashMs[k]
        return if (flashMs[k] == 0L || age < 0L || age >= FLASH_MS) -1.0 else age.toDouble() / FLASH_MS
    }

    internal fun flashX(k: Int) = flashX[k]
    internal fun flashY(k: Int) = flashY[k]
    internal fun flashZ(k: Int) = flashZ[k]
    internal const val FLASHES = FLASH_MAX

    private fun build(frame: SeaEventFrame, inAbyss: Boolean, seaWorldY: Double, camX: Double, camZ: Double) {
        builtStart = frame.startTime
        builtLocal = !inAbyss
        dirty = false
        val eventTick = (frame.startTime * TICKS_PER_SEC).roundToLong()
        if (!inAbyss) {
            plans[0].build(tearRegionSeed(YgannSeaEventClock.seed, 0), frame.originX, frame.originZ, frame.axisX, frame.axisZ, seaWorldY)
            planCount = 1
        } else if (eventTick == serverStart) {
            for (r in 0 until serverRegions) {
                plans[r].build(rSeed[r], rOriginX[r], rOriginZ[r], rAxisX[r], rAxisZ[r], seaWorldY)
                rPopped[r].copyInto(plans[r].popped)
            }
            planCount = serverRegions
            aimFrameAtNearest(frame, camX, camZ)
        } else {
            planCount = 0
        }
        // A rebuild never replays the releases that are past.
        lastPhase = frame.phase
    }

    /** The sky shader's event glow follows the region this player sees. */
    private fun aimFrameAtNearest(frame: SeaEventFrame, camX: Double, camZ: Double) {
        var best = -1
        var bestD2 = Double.POSITIVE_INFINITY
        for (r in 0 until planCount) {
            val dx = plans[r].originX - camX
            val dz = plans[r].originZ - camZ
            val d2 = dx * dx + dz * dz
            if (d2 < bestD2) {
                bestD2 = d2
                best = r
            }
        }
        if (best < 0) return
        frame.originX = plans[best].originX
        frame.originZ = plans[best].originZ
        frame.axisX = plans[best].axisX
        frame.axisZ = plans[best].axisZ
    }

    private fun heardRelease(plan: TearPlan, i: Int, camX: Double, camZ: Double) {
        val x = plan.eyeX[i]
        val z = plan.eyeZ[i]
        val dx = x - camX
        val dz = z - camZ
        if (dx * dx + dz * dz > RELEASE_HEAR_RANGE * RELEASE_HEAR_RANGE) return
        play(EKSounds.YGANN_SEA_TEAR_RELEASE.get(), x, plan.seaY, z)
    }

    private fun play(event: SoundEvent, x: Double, y: Double, z: Double) {
        val at = heardPoint(x, y, z, heard)
        Minecraft.getInstance().soundManager.play(
            SimpleSoundInstance(event, SoundSource.AMBIENT, 1.0f, 1.0f, random, at.x, at.y, at.z),
        )
    }
}
