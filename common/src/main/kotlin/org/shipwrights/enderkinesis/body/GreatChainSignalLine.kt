package org.shipwrights.enderkinesis.body

/**
 * The redstone power inside one chain: two shift registers of [count] links. [forward] moves from end A toward end B
 * and [backward] the other way. One [shift] moves each front by one link. A link shows the larger of its two values.
 */
class GreatChainSignalLine(val count: Int) {
    init {
        require(count > 0) { "a chain has at least one link" }
    }

    private val forward = ByteArray(count)
    private val backward = ByteArray(count)

    /** What clients last saw, per link. */
    private val sent = ByteArray(count)

    private var pendingA = 0
    private var pendingB = 0

    private val chargeA = GreatChainCharge()
    private val chargeB = GreatChainCharge()

    /** True while an end still lets its charge fall, so the line needs more shifts. */
    val decaying: Boolean get() = chargeA.decaying || chargeB.decaying

    /** The power that enters at end A (or B) for a [raw] anchor input at game time [now]. */
    fun charged(atA: Boolean, raw: Int, now: Long): Int = (if (atA) chargeA else chargeB).update(raw, now)

    /** Power that arrives at end B. */
    val arrivingAtB: Int get() = forward[count - 1].toInt()

    /** Power that arrives at end A. */
    val arrivingAtA: Int get() = backward[0].toInt()

    fun shown(link: Int): Int = maxOf(forward[link].toInt(), backward[link].toInt())

    /** Remembers an input between two shifts, so a pulse shorter than one shift still enters the chain. */
    fun sample(atA: Boolean, power: Int) {
        if (atA) pendingA = maxOf(pendingA, power) else pendingB = maxOf(pendingB, power)
    }

    /** Moves both fronts one link; [inA] and [inB] enter link 0 and the last link. */
    fun shift(inA: Int, inB: Int) {
        val a = maxOf(inA, pendingA).coerceIn(0, MAX_POWER)
        val b = maxOf(inB, pendingB).coerceIn(0, MAX_POWER)
        pendingA = 0
        pendingB = 0
        for (i in count - 1 downTo 1) forward[i] = forward[i - 1]
        forward[0] = a.toByte()
        for (i in 0 until count - 1) backward[i] = backward[i + 1]
        backward[count - 1] = b.toByte()
    }

    /** True when more shifts with these inputs change nothing. A newer input that waits to enter keeps the line live. */
    fun isSteady(inA: Int, inB: Int): Boolean {
        if (pendingA > inA || pendingB > inB) return false
        for (i in 0 until count) if (forward[i].toInt() != inA || backward[i].toInt() != inB) return false
        return true
    }

    /** True when no link carries power. */
    fun isDark(): Boolean {
        for (i in 0 until count) if (shown(i) != 0) return false
        return true
    }

    /** Number of links whose shown power differs from the last [markSent]. */
    fun unsentCount(): Int {
        var n = 0
        for (i in 0 until count) if (shown(i) != sent[i].toInt()) n++
        return n
    }

    /** True if link [link] shows a different power than the clients know; then records it as sent. */
    fun takeUnsent(link: Int): Boolean {
        val p = shown(link)
        if (p == sent[link].toInt()) return false
        sent[link] = p.toByte()
        return true
    }

    /** True if clients know link [link] as lit. */
    fun sentLit(link: Int): Boolean = sent[link].toInt() != 0

    fun clearSent(link: Int) {
        sent[link] = 0
    }

    companion object {
        const val MAX_POWER = 15

        /**
         * An anchor ignores a reading that is below the power its own chain delivers to it. A reflection of that
         * delivery through dust or a neighbour is always at least 2 below it, so it never re-enters the chain.
         * A real source weaker than the delivery is masked while the delivery lasts.
         */
        fun externalInput(read: Int, delivered: Int): Int = if (read < delivered) 0 else read
    }
}
