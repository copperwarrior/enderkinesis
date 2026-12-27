package org.shipwrights.enderkinesis.body

import com.mojang.logging.LogUtils
import net.minecraft.core.particles.BlockParticleOption
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundSource
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.registry.EKSounds
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.chains.ChainAttachmentState
import org.valkyrienskies.core.api.chains.ChainLifecycle
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/** The links of [brokenLinks] that a chain of [links] links has, rising and each one time. */
internal fun nativeTornLinks(brokenLinks: Set<Int>, links: Int): IntArray {
    require(links >= 0) { "links $links" }
    if (brokenLinks.isEmpty()) return IntArray(0)
    var count = 0
    for (i in brokenLinks) if (i in 0 until links) count++
    val out = IntArray(count)
    count = 0
    for (i in brokenLinks) if (i in 0 until links) out[count++] = i
    out.sort()
    return out
}

/**
 * Native Great Chain links tear at VS's own break force (ChainCreateData.breakForce). VS leaves torn links and pins in
 * the chain, so each torn chain goes through [GreatChainNative.split] in one pass: every torn link drops, every torn pin
 * lets go. A cap on links would leave a torn link to heal in a new piece, so the cap is on chains; a chain has fewer than
 * [NATIVE_MAX_LINKS] links.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
internal object GreatChainNativeBreak {
    private val LOG = LogUtils.getLogger()

    /** One bar thickness (3 px) past the 17 px rest gap is 1.18: a pinned end this far past its hole has torn. */
    const val BREAK_STRETCH = 1.2

    private const val MAX_BREAKS_PER_TICK = 4
    private const val SNAP_PARTICLES = 12

    // Server thread only.
    private val breakChains = LongArray(MAX_BREAKS_PER_TICK)

    fun step(level: ServerLevel, data: GreatChainNativeData) {
        var count = 0
        val chains = level.shipObjectWorld.allChains
        val now = level.gameTime
        for (c in data.chains.values) {
            if (count >= MAX_BREAKS_PER_TICK) break
            if (now < c.tearRetryAt) continue
            val status = chains.getById(c.chainId)?.status ?: continue
            // Under two nodes VS reports no link; nativeTornLinks would refuse the count.
            if (status.lifecycle != ChainLifecycle.ACTIVE || !status.hasSnapped || status.nodeCount < 2) continue
            val startTorn = pinTorn(status.startAttachment) && c.anchorA != null
            val endTorn = pinTorn(status.endAttachment) && c.anchorB != null
            if (status.brokenLinks.isEmpty() && !startTorn && !endTorn) continue
            breakChains[count++] = c.chainId.value
        }
        // After the loop: a split replaces records in data.chains.
        for (i in 0 until count) tear(level, breakChains[i])
    }

    private fun pinTorn(state: ChainAttachmentState): Boolean = state == ChainAttachmentState.BROKEN

    private fun tear(level: ServerLevel, chainId: Long) {
        val status = GreatChainNative.liveChain(level, chainId)?.status?.takeIf { it.nodeCount >= 2 } ?: return
        val cuts = nativeTornLinks(status.brokenLinks, status.nodeCount - 1)
        val record = level.greatChainNative.chains[chainId] ?: return
        // A torn pin with no anchor frees nothing, so it gets no snap.
        val freeStart = pinTorn(status.startAttachment) && record.anchorA != null
        val freeEnd = pinTorn(status.endAttachment) && record.anchorB != null
        // Centres before the split: the old chain goes with it.
        val at = Array(cuts.size) { GreatChainNative.linkCentre(level, chainId, cuts[it]) }
        val startAt = if (freeStart) GreatChainNative.linkCentre(level, chainId, 0) else null
        val endAt = if (freeEnd) GreatChainNative.linkCentre(level, chainId, status.nodeCount - 2) else null
        when (GreatChainNative.split(level, chainId, cuts, freeStart, freeEnd)) {
            GreatChainNative.SplitResult.DONE -> Unit
            GreatChainNative.SplitResult.STALE -> return
            GreatChainNative.SplitResult.REFUSED -> {
                // Each try makes and deletes the pieces, so a refusal waits a check period.
                record.tearRetryAt = level.gameTime + GreatChainNative.CHECK_TICKS
                LOG.warn(
                    "[native chain] {} tore, but VS refused a piece; next try in {} ticks", chainId, GreatChainNative.CHECK_TICKS,
                )
                return
            }
        }
        for (centre in at) centre?.let {
            GreatChainMining.dropLink(level, it)
            snap(level, it)
        }
        startAt?.let { snap(level, it) }
        endAt?.let { snap(level, it) }
        LOG.info(
            "[native chain] {} tore under tension: links {}, start pin {}, end pin {}",
            chainId, cuts.contentToString(), freeStart, freeEnd,
        )
    }

    private fun snap(level: ServerLevel, at: Vector3dc) {
        level.sendParticles(
            BlockParticleOption(ParticleTypes.BLOCK, GreatChainMining.LOOK),
            at.x(), at.y(), at.z(), SNAP_PARTICLES, 0.25, 0.25, 0.25, 0.1,
        )
        level.playSound(null, at.x(), at.y(), at.z(), EKSounds.GREAT_CHAIN_SNAP.get(), SoundSource.BLOCKS, 1.0f, 1.0f)
    }
}
