package org.shipwrights.enderkinesis.body

import com.mojang.logging.LogUtils
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.block.Block
import org.shipwrights.enderkinesis.block.GreatChainAnchorBlock
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.util.signalInto
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId

/**
 * Carries redstone between the two anchors of a live chain, one link per [TICKS_PER_LINK] ticks, with no loss.
 * When an input falls, the power that enters falls over the time the end was charged ([GreatChainCharge]).
 * Each record has a [GreatChainSignalLine]. An anchor outputs what the line delivers to it. An anchor reads its
 * neighbours with one level of loss, as ancrite does, and ignores a reading below its own output, so a chain never
 * feeds itself. A chain that has no line work to do is not in the ticker.
 *
 * A record that a split or a mine replaces starts again with no power; the pieces have a free end and carry nothing.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object GreatChainSignal {
    const val TICKS_PER_LINK = 2

    // Server thread only. Records that have a front in transit or an input that changed, by VS dimension id.
    private val active = HashMap<String, ArrayList<GreatChainData>>()

    // Server thread only: scratch for one packet.
    private var packetIds = LongArray(0)
    private var packetPowers = ByteArray(0)

    fun clearSession() = active.clear()

    /** An anchor next to [pos] changed. Server thread. */
    fun refresh(level: ServerLevel, pos: BlockPos) {
        settle(level, pos)
        debug(level, "refresh $pos chains=${GreatChains.chainsAt(level, pos).size}") // SIGNAL-DEBUG: strip
        val input = if (isLoadedAnchor(level, pos)) inputAt(level, pos) else 0
        for (data in GreatChains.chainsAt(level, pos)) {
            val line = lineOf(data)
            val atA = data.anchorA?.pos == pos
            line.sample(atA, line.charged(atA, input, level.gameTime))
            wake(level, data)
        }
        GreatChainNative.sampleAt(level, pos, input)
    }

    /** What the anchor at [pos] feeds into its chains; 0 when it is not loaded. For the native test chains. */
    internal fun anchorInput(level: ServerLevel, pos: BlockPos): Int = if (isLoadedAnchor(level, pos)) inputAt(level, pos) else 0

    /** Sets the anchor's POWER again after a native chain changed. */
    internal fun settleAnchor(level: ServerLevel, pos: BlockPos) = settle(level, pos)

    /** The record is new or checked: starts its ticker and sets its anchors. */
    fun refreshChain(level: ServerLevel, data: GreatChainData) {
        wake(level, data)
        data.anchorA?.let { settle(level, it.pos) }
        data.anchorB?.let { settle(level, it.pos) }
    }

    /** The record is replaced or gone: its links go dark, and its anchors take what other chains give. */
    fun retired(level: ServerLevel, data: GreatChainData) {
        val line = data.signal
        data.signal = null
        data.signalActive = false
        if (line != null) sendDark(level, data.linkIds, line)
        data.anchorA?.let { settle(level, it.pos) }
        data.anchorB?.let { settle(level, it.pos) }
    }

    fun tick(level: ServerLevel) {
        val list = active[level.dimensionId] ?: return
        val live = GreatChains.inVsDim(level.dimensionId)
        var i = 0
        while (i < list.size) {
            val data = list[i]
            if (data.removed || live?.get(data.chainId) !== data) {
                data.signalActive = false
                list[i] = list[list.size - 1]
                list.removeAt(list.size - 1)
                continue
            }
            if (--data.signalCountdown <= 0) {
                data.signalCountdown = TICKS_PER_LINK
                step(level, data)
                if (!data.signalActive) {
                    list[i] = list[list.size - 1]
                    list.removeAt(list.size - 1)
                    continue
                }
            }
            i++
        }
    }

    private fun lineOf(data: GreatChainData): GreatChainSignalLine =
        data.signal ?: GreatChainSignalLine(data.linkIds.size).also { data.signal = it }

    private fun wake(level: ServerLevel, data: GreatChainData) {
        if (data.removed || data.signalActive || data.anchorA == null || data.anchorB == null) return
        lineOf(data)
        data.signalActive = true
        data.signalCountdown = TICKS_PER_LINK
        active.getOrPut(level.dimensionId) { ArrayList() }.add(data)
    }

    private fun step(level: ServerLevel, data: GreatChainData) {
        val a = data.anchorA
        val b = data.anchorB
        if (a == null || b == null || !advance(level, data.chainId, lineOf(data), data.linkIds, a.pos, b.pos)) {
            data.signalActive = false
        }
    }

    /**
     * One shift of [line] between the anchors at [a] and [b], for body and native chains. Changed links go to the
     * clients under [keys]. False when the line is steady and needs no more shifts.
     */
    internal fun advance(level: ServerLevel, chainId: Long, line: GreatChainSignalLine, keys: LongArray, a: BlockPos, b: BlockPos): Boolean {
        val inA = line.charged(true, anchorInput(level, a), level.gameTime)
        val inB = line.charged(false, anchorInput(level, b), level.gameTime)
        if (!line.decaying && line.isSteady(inA, inB)) return false
        line.shift(inA, inB)
        debug(level, "step chain $chainId links=${line.count} in=($inA,$inB) arrive=(A ${line.arrivingAtA}, B ${line.arrivingAtB}) active=${active[level.dimensionId]?.size}") // SIGNAL-DEBUG: strip
        send(level, keys, line)
        settle(level, a)
        settle(level, b)
        return line.decaying || !line.isSteady(inA, inB)
    }

    private fun send(level: ServerLevel, keys: LongArray, line: GreatChainSignalLine) {
        if (line.unsentCount() == 0) return
        ensurePacket(line.count)
        var n = 0
        for (i in 0 until line.count) {
            if (!line.takeUnsent(i)) continue
            packetIds[n] = keys[i]
            packetPowers[n++] = line.shown(i).toByte()
        }
        if (n > 0) GreatChainWatch.sendPower(level, keys[0], packetIds, packetPowers, n)
    }

    /** Sends the links of [line] that clients know as lit as dark, for a line that goes away. */
    internal fun sendDark(level: ServerLevel, keys: LongArray, line: GreatChainSignalLine) {
        ensurePacket(line.count)
        var n = 0
        for (i in 0 until line.count) {
            if (!line.sentLit(i)) continue
            packetIds[n] = keys[i]
            packetPowers[n++] = 0
        }
        if (n > 0) GreatChainWatch.sendPower(level, keys[0], packetIds, packetPowers, n)
    }

    /** Every link's power of one chain, dark ones too, for a player who did not see it; [line] null is all dark. */
    internal fun sendState(player: ServerPlayer, keys: LongArray, line: GreatChainSignalLine?) {
        if (keys.isEmpty()) return
        ensurePacket(keys.size)
        for (i in keys.indices) {
            packetIds[i] = keys[i]
            packetPowers[i] = (if (line != null && i < line.count) line.shown(i) else 0).toByte()
        }
        GreatChainNetwork.sendPower(player, packetIds, packetPowers, keys.size)
    }

    private fun ensurePacket(size: Int) {
        if (packetIds.size < size) {
            packetIds = LongArray(size)
            packetPowers = ByteArray(size)
        }
    }

    private fun isLoadedAnchor(level: ServerLevel, pos: BlockPos): Boolean =
        level.hasChunk(pos.x shr 4, pos.z shr 4) && level.getBlockState(pos).`is`(EKBlocks.GREAT_CHAIN_ANCHOR.get())

    /** Sets the anchor's POWER to the strongest delivery of its chains. */
    private fun settle(level: ServerLevel, pos: BlockPos) {
        if (!isLoadedAnchor(level, pos)) return
        val state = level.getBlockState(pos)
        var power = 0
        for (data in GreatChains.chainsAt(level, pos)) {
            val line = data.signal ?: continue
            power = maxOf(power, if (data.anchorA?.pos == pos) line.arrivingAtA else line.arrivingAtB)
        }
        power = maxOf(power, GreatChainNative.deliveredAt(level, pos))
        if (state.getValue(GreatChainAnchorBlock.POWER) != power) {
            level.setBlock(pos, state.setValue(GreatChainAnchorBlock.POWER, power), Block.UPDATE_ALL)
        }
    }

    /**
     * What the neighbours give the anchor at [pos], less its own chain's delivery. Every face counts: the anchor
     * emits nothing toward its plate side, so a block there cannot echo the anchor's own output.
     */
    private fun inputAt(level: ServerLevel, pos: BlockPos): Int {
        val state = level.getBlockState(pos)
        var best = 0
        for (dir in Direction.entries) best = maxOf(best, level.signalInto(pos, dir))
        val input = GreatChainSignalLine.externalInput(best, state.getValue(GreatChainAnchorBlock.POWER))
        debug(level, "input at $pos: read=$best power=${state.getValue(GreatChainAnchorBlock.POWER)} input=$input") // SIGNAL-DEBUG: strip
        return input
    }

    // SIGNAL-DEBUG: strip
    private var lastDebug = 0L

    // SIGNAL-DEBUG: strip
    private fun debug(level: ServerLevel, message: String) {
        if (level.gameTime - lastDebug < 10L) return
        lastDebug = level.gameTime
        LogUtils.getLogger().info("[SIGNAL-DEBUG] t={} {}", level.gameTime, message)
    }
}
