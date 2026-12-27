package org.shipwrights.enderkinesis.physics

import com.mojang.logging.LogUtils
import dev.architectury.platform.Platform
import org.joml.Vector3dc
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

// SINK-DEBUG: strip this file and each line marked SINK-DEBUG.
internal object SinkDebug {
    /** The dev client and server only: a shipped jar never traces. */
    val ENABLED: Boolean = Platform.isDevelopmentEnvironment()
    private val LOG = LogUtils.getLogger()

    fun log(text: String) = LOG.info("[SINK-DEBUG] {}", text)
}

/** The last physics frames of one walker. The physics thread writes it and freezes a report at a trigger; the game
 *  thread takes the report and adds the blocks and the brain state, which the physics thread must not read. */
internal class SinkTrace(private val shipId: Long) {

    private val rows = DoubleArray(FRAMES * FIELDS)
    private val contacts = arrayOfNulls<ConstriliarContacts.Snapshot>(FRAMES)
    private var next = 0
    private var filled = 0
    private var frame = 0L
    private val lastReport = LongArray(SinkKind.entries.size) { -REPORT_GAP_FRAMES }
    private val pending = AtomicReference<String?>(null)

    /** Game thread: the report since the last call, or null. */
    fun take(): String? = pending.getAndSet(null)

    /** The total force the controller applied in the frame that [record] wrote last; the feet's part is in it. */
    fun close(applied: Vector3dc) {
        if (filled == 0) return
        put((next + FRAMES - 1) % FRAMES, APPLIED, applied)
    }

    /** [push] is the launch and bump force, [asked] the body force before the feet split it. */
    @Suppress("LongParameterList") // One frame's values; a holder object would only repeat them.
    fun record(
        plate: Vector3dc, vel: Vector3dc, hover: Vector3dc, up: Vector3dc, push: Vector3dc, asked: Vector3dc,
        external: Vector3dc, mass: Double, dt: Double, hoverActive: Boolean, stance: Int, topHold: Int,
    ) {
        val at = next
        next = (next + 1) % FRAMES
        filled = minOf(filled + 1, FRAMES)
        frame++
        val err = (hover.x() - plate.x()) * up.x() + (hover.y() - plate.y()) * up.y() + (hover.z() - plate.z()) * up.z()
        put(at, PLATE, plate)
        put(at, VEL, vel)
        put(at, HOVER, hover)
        put(at, UP, up)
        put(at, PUSH, push)
        put(at, ASKED, asked)
        put(at, EXTERNAL, external)
        rows.fill(Double.NaN, at * FIELDS + APPLIED, at * FIELDS + APPLIED + 3)
        rows[at * FIELDS + MASS] = mass
        rows[at * FIELDS + DT] = dt
        rows[at * FIELDS + ERR] = if (hoverActive) err else Double.NaN
        rows[at * FIELDS + STANCE] = stance.toDouble()
        rows[at * FIELDS + TOP] = topHold.toDouble()
        contacts[at] = ConstriliarContacts.recent(shipId, CONTACT_AGE_NANOS)
        val kind = sinkKind(vel.y(), err, up.y(), hoverActive) ?: return
        if (frame - lastReport[kind.ordinal] < REPORT_GAP_FRAMES) return
        lastReport[kind.ordinal] = frame
        pending.compareAndSet(null, report(kind))
    }

    private fun put(row: Int, field: Int, v: Vector3dc) {
        val i = row * FIELDS + field
        rows[i] = v.x()
        rows[i + 1] = v.y()
        rows[i + 2] = v.z()
    }

    private fun report(kind: SinkKind): String {
        val sb = StringBuilder("$kind ship=$shipId frame=$frame; oldest frame first, forces in N")
        var seen: ConstriliarContacts.Snapshot? = null
        for (k in filled - 1 downTo 0) {
            val row = (next + 2 * FRAMES - 1 - k) % FRAMES
            val i = row * FIELDS
            sb.append("\n  -").append(k)
            for ((name, field) in VECTORS) sb.append(' ').append(name).append('=').append(vec(rows, i + field))
            sb.append(" err=").append(f(rows[i + ERR])).append(" mass=").append(f(rows[i + MASS]))
                .append(" dt=").append(String.format(Locale.ROOT, "%.4f", rows[i + DT]))
                .append(" stance=").append(rows[i + STANCE].toInt().toString(2)).append(" top=").append(rows[i + TOP].toInt())
            val snap = contacts[row]
            if (snap != null && snap !== seen) appendContacts(sb, snap)
            seen = snap
        }
        return sb.toString()
    }

    private fun appendContacts(sb: StringBuilder, snap: ConstriliarContacts.Snapshot) {
        for (p in 0 until snap.count) {
            val i = p * ConstriliarContacts.STRIDE
            sb.append("\n      contact other=").append(snap.other(p, shipId)).append(" at=").append(vec(snap.data, i))
                .append(" n=").append(vec(snap.data, i + 3)).append(" closing=").append(f(snap.data[i + ConstriliarContacts.SPEED]))
                .append(" start=").append(snap.data[i + ConstriliarContacts.START] > 0.0)
                .append(" sep=").append(String.format(Locale.ROOT, "%.3f", snap.separation[p]))
        }
    }

    private fun vec(a: DoubleArray, i: Int): String = "(${f(a[i])}, ${f(a[i + 1])}, ${f(a[i + 2])})"

    private fun f(v: Double): String = String.format(Locale.ROOT, "%.2f", v)

    private companion object {
        const val FRAMES = 21
        const val PLATE = 0
        const val VEL = 3
        const val HOVER = 6
        const val UP = 9
        const val PUSH = 12
        const val ASKED = 15
        const val EXTERNAL = 18
        const val APPLIED = 21
        const val MASS = 24
        const val DT = 25
        const val ERR = 26
        const val STANCE = 27
        const val TOP = 28
        const val FIELDS = 29
        const val REPORT_GAP_FRAMES = 120L
        const val CONTACT_AGE_NANOS = 50_000_000L
        val VECTORS = listOf(
            "plate" to PLATE, "vel" to VEL, "hover" to HOVER, "up" to UP, "bump" to PUSH, "asked" to ASKED,
            "load" to EXTERNAL, "applied" to APPLIED,
        )
    }
}

internal enum class SinkKind { FAST_DOWN, BELOW_SUPPORT, PULLED_DOWN }

/** What a frame shows, or null: [err] is the hover target's height over the plate along up. Only an upright body
 *  counts: a turn onto a wall and a one-block step also move the target far for some frames. */
internal fun sinkKind(velY: Double, err: Double, upY: Double, hoverActive: Boolean): SinkKind? = when {
    !hoverActive || upY < SINK_UPRIGHT -> null
    err > SINK_ERR -> SinkKind.BELOW_SUPPORT
    err < -SINK_ERR -> SinkKind.PULLED_DOWN
    velY < -SINK_SPEED && err < 0.0 -> SinkKind.FAST_DOWN
    else -> null
}

private const val SINK_SPEED = 6.0
private const val SINK_UPRIGHT = 0.85
/** A one-block step plus the standing ride height. */
private const val SINK_ERR = 1.25
