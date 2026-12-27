package org.shipwrights.enderkinesis.client

import dev.architectury.registry.registries.RegistrySupplier
import net.minecraft.client.Minecraft
import net.minecraft.client.resources.sounds.SimpleSoundInstance
import net.minecraft.client.resources.sounds.SoundInstance
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundSource
import net.minecraft.util.RandomSource
import org.shipwrights.enderkinesis.dimension.YgannSeaEvent
import org.shipwrights.enderkinesis.registry.EKSounds

/** Plays the Ygann sea event sounds from the [YgannSeaEventClock] signals. Render thread only. */
object YgannSeaEventSounds {

    /** A late join does not start a long track partway through. */
    private const val LATE_JOIN_SEC = 0.5

    private const val CRY_WINDOW_START = 56.0
    private const val CRY_WINDOW_END = 112.0
    private const val CRY_MIN_GAP = 8.0
    private const val MAX_CRIES = 4

    // Passing 1, or Lantern Rise 1 + 4 cries, or Deep Drum 3 impacts + 3 rolls.
    private const val MAX_STARTED = 6

    private val random = RandomSource.create()
    private val cryTimes = DoubleArray(MAX_CRIES)
    private val cryPick = IntArray(MAX_CRIES)
    private var cryCount = 0
    private var cryNext = 0
    private val started = arrayOfNulls<SoundInstance>(MAX_STARTED)
    private var startedCount = 0

    fun init() {
        YgannSeaEventClock.addListener { event, signal, index -> onSignal(event, signal, index) }
    }

    /** Runs each frame after [YgannSeaEventClock.update]; plays the Lantern Rise cries on time. */
    internal fun tick() {
        if (YgannSeaEventClock.active != YgannSeaEvent.LANTERN_RISE) return
        val elapsed = YgannSeaEventClock.frame.elapsed
        while (cryNext < cryCount && elapsed >= cryTimes[cryNext]) {
            play(EKSounds.YGANN_SEA_RISE_CRIES[cryPick[cryNext]])
            cryNext++
        }
    }

    private fun onSignal(event: YgannSeaEvent, signal: YgannSeaEventClock.Signal, index: Int) {
        when (signal) {
            YgannSeaEventClock.Signal.START -> begin(event)
            YgannSeaEventClock.Signal.DRUM_FORM -> play(EKSounds.YGANN_SEA_DRUM_IMPACTS[index])
            YgannSeaEventClock.Signal.DRUM_LEAD -> play(EKSounds.YGANN_SEA_DRUM_ROLLS[index])
            YgannSeaEventClock.Signal.END -> end(natural = index == 1)
            else -> {}
        }
    }

    private fun begin(event: YgannSeaEvent) {
        startedCount = 0
        cryCount = 0
        cryNext = 0
        val fresh = YgannSeaEventClock.frame.elapsed <= LATE_JOIN_SEC
        when (event) {
            YgannSeaEvent.PASSING -> if (fresh) play(EKSounds.YGANN_SEA_PASSING)
            YgannSeaEvent.LANTERN_RISE -> {
                if (fresh) play(EKSounds.YGANN_SEA_RISE)
                random.setSeed(YgannSeaEventClock.seed)
                pickCries()
                // Skip the cries whose time has passed on a late join.
                val elapsed = YgannSeaEventClock.frame.elapsed
                while (cryNext < cryCount && cryTimes[cryNext] <= elapsed) cryNext++
            }
            YgannSeaEvent.DEEP_DRUM -> {}
            // YgannTendrilClient plays these, because they are positional and need the Abyss.
            YgannSeaEvent.TENDRIL_RISE -> {}
        }
    }

    /** 3 or 4 cries at random times in the window, at least [CRY_MIN_GAP] apart, never the same cry twice in a row. */
    private fun pickCries() {
        val n = 3 + random.nextInt(2)
        val slack = CRY_WINDOW_END - CRY_WINDOW_START - (n - 1) * CRY_MIN_GAP
        for (i in 0 until n) cryTimes[i] = random.nextDouble() * slack
        // Insertion sort of at most 4 values, then spread by the minimum gap.
        for (i in 1 until n) {
            val v = cryTimes[i]
            var j = i - 1
            while (j >= 0 && cryTimes[j] > v) {
                cryTimes[j + 1] = cryTimes[j]
                j--
            }
            cryTimes[j + 1] = v
        }
        for (i in 0 until n) {
            cryTimes[i] += CRY_WINDOW_START + i * CRY_MIN_GAP
            val pick = random.nextInt(if (i == 0) MAX_CRIES else MAX_CRIES - 1)
            cryPick[i] = if (i > 0 && pick >= cryPick[i - 1]) pick + 1 else pick
        }
        cryCount = n
    }

    private fun end(natural: Boolean) {
        cryCount = 0
        cryNext = 0
        if (!natural) {
            val manager = Minecraft.getInstance().soundManager
            for (i in 0 until startedCount) started[i]?.let { manager.stop(it) }
        }
        for (i in 0 until startedCount) started[i] = null
        startedCount = 0
    }

    private fun play(event: RegistrySupplier<SoundEvent>) {
        val sound = SimpleSoundInstance(
            event.get().location, SoundSource.AMBIENT, 1.0f, 1.0f, SoundInstance.createUnseededRandom(),
            false, 0, SoundInstance.Attenuation.NONE, 0.0, 0.0, 0.0, true,
        )
        Minecraft.getInstance().soundManager.play(sound)
        if (startedCount < MAX_STARTED) started[startedCount++] = sound
    }
}
