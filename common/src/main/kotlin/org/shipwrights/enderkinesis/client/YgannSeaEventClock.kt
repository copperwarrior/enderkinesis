package org.shipwrights.enderkinesis.client

import org.shipwrights.enderkinesis.dimension.DRUM_SWELLS
import org.shipwrights.enderkinesis.dimension.SeaEventPlacement
import org.shipwrights.enderkinesis.dimension.TICKS_PER_SEC
import org.shipwrights.enderkinesis.dimension.YgannSeaEvent
import org.shipwrights.enderkinesis.dimension.drumFormTime
import org.shipwrights.enderkinesis.dimension.drumFront
import kotlin.math.sqrt

/**
 * Runs the sea event the server sent, on synced game time, and tells listeners (the event sounds) about it.
 * Render thread only: [update] runs from the sky pass while the Ygann sky shows.
 */
object YgannSeaEventClock {

    /**
     * START: index = stage at the start (0, or more on a late join). STAGE: index = the new stage.
     * END: index 1 = natural end, 0 = cut short (left the sky).
     * DRUM_FORM: swell index forms (9 s apart). DRUM_LEAD: swell index crosses under the player in
     * [DRUM_LEAD_SEC]. DRUM_CROSSING: swell index crosses under the player.
     */
    enum class Signal { START, STAGE, END, DRUM_FORM, DRUM_LEAD, DRUM_CROSSING }

    /** Seconds of warning before a Drum swell crosses under the player. */
    const val DRUM_LEAD_SEC: Double = 4.0

    /** See [Signal] for [index]. */
    fun interface Listener {
        fun onSignal(event: YgannSeaEvent, signal: Signal, index: Int)
    }

    private val listeners = ArrayList<Listener>()
    internal val frame = SeaEventFrame()
    private var drumNext = 0
    private var scheduled: YgannSeaEvent? = null
    private var scheduledStart = 0.0
    /** The server places the Deep Drum, because its swells push ships there; other events go ahead of the camera. */
    private val serverPlacement = SeaEventPlacement()
    private var hasServerPlacement = false

    /** Seed of the running event, the same for all players. */
    var seed = 0L
        private set
    private var leadNext = 0
    private var formNext = 0
    private var stage = 0

    /** Register at client init. */
    fun addListener(listener: Listener) {
        listeners.add(listener)
    }

    val active: YgannSeaEvent? get() = frame.event

    /** 0..1 through the running event; 0 when none runs. */
    val phase: Double get() = if (frame.event == null) 0.0 else frame.phase

    /** World origin and unit axis of the running event (Passing travels along it; the Drum swells come against it). */
    val originX: Double get() = frame.originX
    val originZ: Double get() = frame.originZ
    val axisX: Double get() = frame.axisX
    val axisZ: Double get() = frame.axisZ

    /** From the server packet. A new event replaces the running one, which ends cut short; null clears it. */
    internal fun schedule(event: YgannSeaEvent?, startTick: Long, seed: Long, placement: SeaEventPlacement? = null) {
        scheduled = event
        scheduledStart = startTick / TICKS_PER_SEC
        this.seed = seed
        hasServerPlacement = placement != null
        if (placement != null) {
            serverPlacement.originX = placement.originX
            serverPlacement.originZ = placement.originZ
            serverPlacement.axisX = placement.axisX
            serverPlacement.axisZ = placement.axisZ
        }
    }

    /**
     * [t] is synced game time in seconds, so the event stops while the game pauses.
     * [yRotDeg] places a new event ahead of the camera, so it starts where the player looks.
     */
    internal fun update(t: Double, camX: Double, camZ: Double, yRotDeg: Float) {
        val event = scheduled
        val start = scheduledStart
        if (event == null || t >= start + event.durationSec) {
            endRunning(t)
            return
        }
        if (frame.event != event || frame.startTime != start) {
            endRunning(t)
            if (t < start) return
            begin(event, start, t, camX, camZ, yRotDeg)
        }
        // A server time packet can move the client clock back a little, to before the start.
        frame.elapsed = (t - start).coerceAtLeast(0.0)
        frame.phase = frame.elapsed / event.durationSec
        val nowStage = event.stageAt(frame.phase)
        while (stage < nowStage) {
            stage++
            emit(event, Signal.STAGE, stage)
        }
        if (event == YgannSeaEvent.DEEP_DRUM) {
            val formed = drumSwellsFormed()
            while (formNext < formed) {
                emit(event, Signal.DRUM_FORM, formNext)
                formNext++
            }
            val led = drumSwellsPast(camX, camZ, DRUM_LEAD_SEC)
            while (leadNext < led) {
                emit(event, Signal.DRUM_LEAD, leadNext)
                leadNext++
            }
            val crossed = drumSwellsPast(camX, camZ)
            while (drumNext < crossed) {
                emit(event, Signal.DRUM_CROSSING, drumNext)
                drumNext++
            }
        }
    }

    /** Leaving the sky cuts the event short for the listeners (END index 0). */
    internal fun stop() {
        YgannTearClient.stop()
        val event = frame.event ?: return
        frame.event = null
        emit(event, Signal.END, 0)
    }

    private fun endRunning(t: Double) {
        YgannTearClient.stop()
        val event = frame.event ?: return
        frame.event = null
        emit(event, Signal.END, if (t >= frame.startTime + event.durationSec) 1 else 0)
    }

    private fun begin(event: YgannSeaEvent, start: Double, t: Double, camX: Double, camZ: Double, yRotDeg: Float) {
        if (hasServerPlacement) {
            frame.originX = serverPlacement.originX
            frame.originZ = serverPlacement.originZ
            frame.axisX = serverPlacement.axisX
            frame.axisZ = serverPlacement.axisZ
        } else {
            frame.place(event, camX, camZ, yRotDeg)
        }
        frame.event = event
        frame.startTime = start
        frame.elapsed = (t - start).coerceAtLeast(0.0)
        frame.phase = frame.elapsed / event.durationSec
        // A late join must not fire the signals that are already past; the swell at 0 s forms with the start.
        val drum = event == YgannSeaEvent.DEEP_DRUM
        drumNext = if (drum) drumSwellsPast(camX, camZ) else 0
        leadNext = if (drum) drumSwellsPast(camX, camZ, DRUM_LEAD_SEC) else 0
        formNext = if (drum && frame.elapsed > 0.5) drumSwellsFormed() else 0
        stage = event.stageAt(frame.phase)
        emit(event, Signal.START, stage)
    }

    private fun drumSwellsFormed(): Int {
        var formed = 0
        for (i in 0 until DRUM_SWELLS) if (frame.elapsed >= drumFormTime(i)) formed = i + 1
        return formed
    }

    /** Swells whose peak has reached the player, or will within [lead] seconds at the swell speed. */
    private fun drumSwellsPast(camX: Double, camZ: Double, lead: Double = 0.0): Int {
        val dx = camX - frame.drumSourceX()
        val dz = camZ - frame.drumSourceZ()
        val ds = sqrt(dx * dx + dz * dz)
        var past = 0
        for (i in 0 until DRUM_SWELLS) if (drumFront(i, frame.elapsed + lead) >= ds) past = i + 1
        return past
    }

    private fun emit(event: YgannSeaEvent, signal: Signal, index: Int) {
        for (i in listeners.indices) listeners[i].onSignal(event, signal, index)
    }
}
