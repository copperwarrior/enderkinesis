// TEMPORARY checklist GameTests: delete when the set is signed off
@file:OptIn(GameTickOnly::class, VsBeta::class)

package org.shipwrights.enderkinesis.gametest.checklist

import com.mojang.logging.LogUtils
import net.minecraft.server.level.ServerLevel
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GreatChainAnchorRef
import org.shipwrights.enderkinesis.body.GreatChainNative
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.body.greatChainNative
import org.shipwrights.enderkinesis.body.localStaple
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Load, gaps and shake of one native chain. It reads VS's published nodes once a game tick, so a shorter peak is missed,
 * and a pin gap on a moving ship also holds up to one tick of that ship's motion. Call [sample] each tick.
 */
internal class ChainMeter(private val level: ServerLevel, val id: Long, private val label: String, private val restAfter: Int = 200) {
    private var nodes = DoubleArray(0)
    private var last = DoubleArray(0)
    private var ticks = 0
    private var links = 0
    private var worstLink = -1
    private var restSpeedSum = 0.0
    private var restTicks = 0
    private var maxPin = 0.0

    /** Blocks past the rest pitch, for the most stretched link. */
    var maxStretch = 0.0
        private set
    var torn: String? = null
        private set

    fun sample() {
        if (torn != null) return
        torn = tearOf(level, id)
        val chain = GreatChainNative.liveChain(level, id) ?: return
        ticks++
        val status = chain.status
        val size = status.nodeCount * 3
        if (status.nodeCount < 2) return
        if (nodes.size != size) {
            nodes = DoubleArray(size)
            last = DoubleArray(0)
        }
        val n = chain.copyNodePositions(nodes)
        if (n * 3 != size) return
        links = n - 1
        if (torn == null) stretch(status.currentRestLength / links)
        if (torn == null) pins(n)
        if (last.size == size && ticks in restAfter until restAfter + REST_WINDOW) {
            restSpeedSum += topSpeed(n)
            restTicks++
        }
        last = if (last.size == size) nodes.copyInto(last) else nodes.copyOf()
    }

    private fun stretch(rest: Double) {
        for (i in 0 until links) {
            val a = i * 3
            val s = sqrt(square(nodes[a + 3] - nodes[a]) + square(nodes[a + 4] - nodes[a + 1]) + square(nodes[a + 5] - nodes[a + 2])) - rest
            if (s <= maxStretch) continue
            maxStretch = s
            worstLink = i
        }
    }

    private fun pins(n: Int) {
        val record = level.greatChainNative.chains[id] ?: return
        maxPin = max(maxPin, max(pinGap(record.anchorA, 0), pinGap(record.anchorB, n - 1)))
    }

    private fun pinGap(ref: GreatChainAnchorRef?, node: Int): Double {
        val hook = Vector3d((ref?.let { level.localStaple(it) } ?: return 0.0).hook)
        if (ref.shipId != NO_SHIP) {
            val ship = level.shipObjectWorld.loadedShips.getById(ref.shipId) ?: return 0.0
            ship.transform.shipToWorld.transformPosition(hook)
        }
        return hook.distance(nodes[node * 3], nodes[node * 3 + 1], nodes[node * 3 + 2])
    }

    /** m/s of the fastest node, without the drift of the whole chain. */
    private fun topSpeed(n: Int): Double {
        val drift = Vector3d()
        for (i in 0 until n * 3 step 3) drift.add(nodes[i] - last[i], nodes[i + 1] - last[i + 1], nodes[i + 2] - last[i + 2])
        drift.div(n.toDouble())
        var most = 0.0
        for (i in 0 until n * 3 step 3) {
            most = max(
                most,
                square(nodes[i] - last[i] - drift.x) + square(nodes[i + 1] - last[i + 1] - drift.y) + square(nodes[i + 2] - last[i + 2] - drift.z),
            )
        }
        return sqrt(most) * TICKS_PER_SECOND
    }

    fun log() {
        val shake = if (restTicks == 0) "not reached" else "%.3f m/s".format(restSpeedSum / restTicks)
        LOG.info(
            "[chain meter] {} chain {}: links {}, max force {} MN and gap {} blocks (link {}), max pin gap {} blocks, node speed after {} ticks {}, tear {}",
            label, id, links, "%.2f".format(maxStretch * GreatChainNative.LINK_STIFFNESS / 1.0e6), "%.3f".format(maxStretch), worstLink,
            "%.3f".format(maxPin), restAfter, shake, torn ?: "none",
        )
    }

    private fun square(v: Double): Double = v * v

    private companion object {
        val LOG = LogUtils.getLogger()
        const val REST_WINDOW = 40
        const val TICKS_PER_SECOND = 20.0
    }
}
