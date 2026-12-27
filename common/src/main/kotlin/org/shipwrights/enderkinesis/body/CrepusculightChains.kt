package org.shipwrights.enderkinesis.body

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.PlayerEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.Tag
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvents
import net.minecraft.world.level.saveddata.SavedData
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.block.CrepusculightBlock
import org.shipwrights.enderkinesis.entity.ConstriliarMoveLog // CREPUSCULIGHT-DEBUG: strip
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.teleport.DimensionJump
import org.shipwrights.enderkinesis.teleport.DimensionJumpListener
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.shipwrights.enderkinesis.vine.JointPair
import org.shipwrights.enderkinesis.vine.JointSource
import org.shipwrights.enderkinesis.vine.NO_CONTACTS
import org.shipwrights.enderkinesis.vine.StrainGate
import org.shipwrights.enderkinesis.vine.followTarget
import org.shipwrights.enderkinesis.vine.publishJointPairs
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.chains.ChainCreateData
import org.valkyrienskies.core.api.chains.ChainEnd
import org.valkyrienskies.core.api.chains.ChainEndpoint
import org.valkyrienskies.core.api.chains.ChainId
import org.valkyrienskies.core.api.chains.ChainLifecycle
import org.valkyrienskies.core.api.chains.ServerChain
import org.valkyrienskies.core.api.particles.ParticleMaterial
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * One short chain from a lamp's top loop to node [node] of native Great Chain record [target]. Its start is pinned to
 * the lamp ship; its end is free and held by a vine-style fake joint. [chain] is the VS chain, which a reload replaces.
 */
class CrepusculightMiniChain(var chain: ChainId, var target: Long, var node: Int, val length: Double) {
    /** True once the joint broke or its target went; the end then hangs free. */
    var released = false

    // Server thread only, not saved.
    var pair: JointPair? = null

    /** Server thread only, not saved: true from a dimension jump until its target chain arrives or does not. */
    var awaitingJump = false

    /** Saved: the node positions at the last check, for a rebuild when VS did not restore the chain. */
    var saved = DoubleArray(0)
    var savedCount = 0
}

/** A hung lamp: its one-block ship, the lamp block's shipyard pos, and its two mini-chains. */
class CrepusculightLamp(val shipId: Long, val pos: BlockPos, val minis: List<CrepusculightMiniChain>) {
    val strain = StrainGate { SoundEvents.CHAIN_HIT }
}

class CrepusculightData : SavedData() {
    val lamps = ArrayList<CrepusculightLamp>()

    /** Not saved: set when the mini-chain list or a joint pair changed. */
    var listDirty = true
    var pairsDirty = true

    override fun save(tag: CompoundTag): CompoundTag {
        val list = ListTag()
        for (lamp in lamps) {
            val e = CompoundTag()
            e.putLong("ship", lamp.shipId)
            e.putLong("pos", lamp.pos.asLong())
            val minis = ListTag()
            for (m in lamp.minis) {
                val t = CompoundTag()
                t.putLong("chain", m.chain.value)
                t.putLong("target", m.target)
                t.putInt("node", m.node)
                t.putDouble("length", m.length)
                t.putBoolean("released", m.released)
                t.putLongArray("nodes", LongArray(m.savedCount * 3) { java.lang.Double.doubleToRawLongBits(m.saved[it]) })
                minis.add(t)
            }
            e.put("minis", minis)
            list.add(e)
        }
        tag.put("lamps", list)
        return tag
    }

    companion object {
        fun load(tag: CompoundTag): CrepusculightData {
            val data = CrepusculightData()
            val list = tag.getList("lamps", Tag.TAG_COMPOUND.toInt())
            for (i in 0 until list.size) {
                val e = list.getCompound(i)
                val minis = e.getList("minis", Tag.TAG_COMPOUND.toInt())
                val loaded = List(minis.size) { k ->
                    val t = minis.getCompound(k)
                    CrepusculightMiniChain(ChainId(t.getLong("chain")), t.getLong("target"), t.getInt("node"), t.getDouble("length")).apply {
                        released = t.getBoolean("released")
                        val bits = t.getLongArray("nodes")
                        if (bits.size % 3 == 0) {
                            saved = DoubleArray(bits.size) { java.lang.Double.longBitsToDouble(bits[it]) }
                            savedCount = bits.size / 3
                        }
                    }
                }
                data.lamps.add(CrepusculightLamp(e.getLong("ship"), BlockPos.of(e.getLong("pos")), loaded))
            }
            return data
        }
    }
}

private const val DATA_NAME = "enderkinesis_crepusculight_chains"

val ServerLevel.crepusculights: CrepusculightData
    get() = dataStorage.computeIfAbsent({ CrepusculightData.load(it) }, ::CrepusculightData, DATA_NAME)

/**
 * The two mini-chains of each hung Crepusculight. They are ship-held at the start, so VS suspends them with the lamp
 * ship as it does a ship-held vine; a chain VS did not restore comes back from its saved nodes once the ship has its
 * body. The joint follows the Great Chain record through cuts and rebuilds ([remap]) and waits while that record has
 * no live chain.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object CrepusculightChains : DimensionJumpListener {
    private val LOG = LogUtils.getLogger()

    /** S2C: the VS chain ids of the mini-chains in the player's level. */
    val LIST: ResourceLocation = EnderkinesisMod.id("crepusculight/chains")

    /** Ancrite chain width: 3 px, as the ancrite chain block. */
    const val RADIUS = 1.5 / 16.0
    private const val SPACING = 0.25
    /** Heavy enough that the joined end node (about 10 kg) can damp a lamp share of about 100 kg. */
    private const val MASS_PER_LENGTH = 40.0

    /** About 33 times the 60 kg lamp's weight on each chain; a vine joint holds VINE_BREAK_FORCE. */
    private const val BREAK_FORCE = 2.0e4

    /** The integral clears the steady gap in about 0.7 s, slower than the bounce, so it does not ring with it. */
    private const val INTEGRAL_RATE = 1.5

    /**
     * Softer than a vine's 0.2 and with extra velocity damping: with the end node m and the load share M, the bounce
     * damping ratio is about (1 + DAMPING) * sqrt(m / (4 * CORRECTION * M)), about 0.8 here.
     */
    private const val CORRECTION = 0.1
    private const val DAMPING = 0.6
    private const val CHECK_TICKS = 10L
    private const val DEBUG_TICKS = 20L // CREPUSCULIGHT-DEBUG: strip

    /** Share of extra length past the straight loop-to-node span at hang time, so each mini-chain sags a little. */
    private const val SLACK = 0.1
    private val material = ParticleMaterial()

    // Server thread only.
    private var scratch = DoubleArray(0)
    private val loop = Vector3d()

    fun init() {
        onServerLevelPostTick { level -> tick(level) }
        PlayerEvent.PLAYER_JOIN.register { player -> sendList(player) }
        PlayerEvent.CHANGE_DIMENSION.register { player, _, _ -> sendList(player) }
        PlayerEvent.PLAYER_RESPAWN.register { player, _ -> sendList(player) }
    }

    /**
     * Two mini-chains from the lamp at [pos] on ship [shipId] (its body is ready) to nodes [link] and [link] + 1 of
     * record [target], laid straight from the loop at [loopWorld] to [start] and [end].
     */
    fun attach(
        level: ServerLevel, shipId: Long, pos: BlockPos, target: Long, link: Int,
        loopWorld: Vector3dc, start: Vector3dc, end: Vector3dc,
    ): Boolean {
        val bodyId = level.shipObjectWorld.loadedShips.getById(shipId)?.bodyId ?: return false
        val local = CrepusculightBlock.loop(pos, Vector3d())
        val lengthA = loopWorld.distance(start) * (1.0 + SLACK)
        val lengthB = loopWorld.distance(end) * (1.0 + SLACK)
        val a = create(level, listOf(Vector3d(loopWorld), Vector3d(start)), bodyId, local) ?: return false
        val b = create(level, listOf(Vector3d(loopWorld), Vector3d(end)), bodyId, local)
        if (b == null) {
            level.shipObjectWorld.deleteChain(a.id)
            return false
        }
        a.setTargetLength(lengthA)
        b.setTargetLength(lengthB)
        val minis = listOf(
            CrepusculightMiniChain(a.id, target, link, lengthA),
            CrepusculightMiniChain(b.id, target, link + 1, lengthB),
        )
        val data = level.crepusculights
        data.lamps.add(CrepusculightLamp(shipId, pos.immutable(), minis))
        changed(data)
        return true
    }

    private fun create(level: ServerLevel, path: List<Vector3dc>, bodyId: Long, local: Vector3dc): ServerChain? {
        var length = 0.0
        for (i in 1 until path.size) length += path[i].distance(path[i - 1])
        if (!length.isFinite() || length <= 0.0) return null
        return try {
            level.shipObjectWorld.createChain(
                ChainCreateData(
                    dimensionId = level.dimensionId,
                    path = path,
                    start = ChainEndpoint.Body(bodyId, Vector3d(local)),
                    end = ChainEndpoint.Free,
                    targetSpacing = SPACING,
                    particleRadius = RADIUS,
                    massPerLength = MASS_PER_LENGTH,
                    material = material,
                    // The ends sit on the lamp and on a Great Chain node; contacts there would push them apart.
                    collisionMask = NO_CONTACTS,
                ),
            )
        } catch (e: IllegalArgumentException) {
            LOG.warn("[crepusculight] mini-chain create failed", e)
            null
        } catch (e: UnsupportedOperationException) {
            LOG.warn("[crepusculight] chains are not available", e)
            null
        }
    }

    /**
     * Great Chain record [old] was replaced: the joints on its nodes [first] until [first] + [count] move to record
     * [new], to the same node. A joint whose node no piece kept stays on [old] and lets go, as its record is gone.
     */
    fun remap(level: ServerLevel, old: Long, new: Long?, first: Int, count: Int) {
        if (new == null) return
        val data = level.crepusculights
        for (lamp in data.lamps) {
            for (m in lamp.minis) {
                if (m.target != old || m.node !in first until first + count) continue
                m.target = new
                m.node -= first
                m.awaitingJump = false
                // The old target particles are gone; the next tick pairs with the new chain's node.
                m.pair = null
                data.pairsDirty = true
            }
        }
    }

    /**
     * A lamp whose ship jumps leaves this level with its mini-chains. Each one waits for its Great Chain record to
     * arrive and [remap] it; a mini-chain whose record does not come hangs free.
     */
    override fun beforeJump(jump: DimensionJump) {
        val level = jump.source
        val data = level.crepusculights
        if (data.lamps.isEmpty()) return
        val going = data.lamps.filter { jump.moves(it.shipId) }
        if (going.isEmpty()) return
        for (lamp in going) {
            removeMinis(level, lamp)
            for (m in lamp.minis) {
                if (m.savedCount >= 2) m.saved = jump.move.applyNodes(m.saved, m.savedCount)
                m.awaitingJump = !m.released
            }
        }
        data.lamps.removeAll(going.toSet())
        changed(data)
        jump.onArrival { dest ->
            val destData = dest.crepusculights
            for (lamp in going) destData.lamps.add(CrepusculightLamp(lamp.shipId, jump.shifts.mapBlock(lamp.pos), lamp.minis))
            changed(destData)
            true
        }
        jump.onSettled { dest ->
            val destData = dest.crepusculights
            for (lamp in going) for (m in lamp.minis) if (m.awaitingJump) {
                m.awaitingJump = false
                release(destData, m)
            }
        }
    }

    /** The lamp block at [pos] went: its mini-chains go with it. */
    fun onLampRemoved(level: ServerLevel, pos: BlockPos) {
        val data = level.crepusculights
        val it = data.lamps.iterator()
        while (it.hasNext()) {
            val lamp = it.next()
            if (lamp.pos != pos) continue
            removeMinis(level, lamp)
            it.remove()
            changed(data)
        }
        level.getShipManagingPos(pos)?.let { deleteIfOnlyLamp(level, it) }
    }

    /**
     * Deletes [ship] when its box is the one lamp cell, or gone: VS keeps an emptied ship, warns about its mass of 0 every
     * tick and never loads it again. The box still holds the cell in onRemove, as VS updates it later.
     */
    fun deleteIfOnlyLamp(level: ServerLevel, ship: ServerShip) {
        val box = ship.shipAABB
        // A ship VS already found empty has no box. shipAABB max is exclusive, so one block is a size of 1 on each axis.
        val onlyLamp = box == null || (box.maxX() - box.minX() == 1 && box.maxY() - box.minY() == 1 && box.maxZ() - box.minZ() == 1)
        if (!onlyLamp) return
        val removed = ShipAssembler.deleteShip(level, ship, false, false)
        LOG.info("[crepusculight] deleted lamp ship {} ({} blocks)", ship.id, removed)
    }

    /** False when the first cell of [ship]'s box still is a lamp, or cannot be read: then only the record was wrong. */
    private fun isLampGone(level: ServerLevel, ship: ServerShip): Boolean {
        if (ship.chunkClaimDimension != level.dimensionId) return false
        val box = ship.shipAABB ?: return true
        val cell = BlockPos(box.minX(), box.minY(), box.minZ())
        return level.isLoaded(cell) && !level.getBlockState(cell).`is`(EKBlocks.CREPUSCULIGHT.get())
    }

    private fun removeMinis(level: ServerLevel, lamp: CrepusculightLamp) {
        val world = level.shipObjectWorld
        for (m in lamp.minis) {
            m.pair = null
            if (world.allChains.getById(m.chain) != null) world.deleteChain(m.chain)
        }
    }

    private fun changed(data: CrepusculightData) {
        data.listDirty = true
        data.pairsDirty = true
        data.setDirty()
    }

    private fun tick(level: ServerLevel) {
        val data = level.crepusculights
        if (data.lamps.isNotEmpty()) {
            val check = level.gameTime % CHECK_TICKS == 0L
            val it = data.lamps.iterator()
            while (it.hasNext()) {
                val lamp = it.next()
                val ship = level.shipObjectWorld.allShips.getById(lamp.shipId)
                // A lamp block lost without onRemove (a VS move, an edit outside the game) is caught here.
                val blockGone = ship != null && level.isLoaded(lamp.pos) && !level.getBlockState(lamp.pos).`is`(EKBlocks.CREPUSCULIGHT.get())
                if (ship == null || blockGone) {
                    removeMinis(level, lamp)
                    it.remove()
                    changed(data)
                    if (ship != null && isLampGone(level, ship)) deleteIfOnlyLamp(level, ship)
                    continue
                }
                for (m in lamp.minis) tickMini(level, data, lamp, m, check)
                if (ConstriliarMoveLog.ENABLED && level.gameTime % DEBUG_TICKS == 0L) debugLamp(level, lamp) // CREPUSCULIGHT-DEBUG: strip
            }
        }
        if (data.pairsDirty) {
            data.pairsDirty = false
            publish(level, data)
        }
        if (data.listDirty) {
            data.listDirty = false
            for (player in level.players()) sendList(player, data)
        }
    }

    private fun tickMini(level: ServerLevel, data: CrepusculightData, lamp: CrepusculightLamp, m: CrepusculightMiniChain, check: Boolean) {
        val chain = level.shipObjectWorld.allChains.getById(m.chain)
        val lifecycle = chain?.status?.lifecycle
        if (chain == null || lifecycle == ChainLifecycle.FAILED || lifecycle == ChainLifecycle.REMOVED) {
            rebuild(level, data, lamp, m)
            return
        }
        if (check) keepNodes(chain, m, data)
        if (m.released || m.awaitingJump) return
        // A new or suspended mini-chain has no node ids yet, and followTarget reads that as a lost joint.
        if (lifecycle != ChainLifecycle.ACTIVE) return
        m.pair?.let {
            if (it.broken) return release(data, m)
            it.takeStrain(level, lamp.strain)
        }
        if (!GreatChainNative.hasRecord(level, m.target)) return release(data, m)
        // A record without a live chain is unloaded or waiting for its rebuild; the joint waits with it.
        val target = GreatChainNative.liveChain(level, m.target) ?: return
        val held = level.followTarget(chain, ChainEnd.END, m.pair, target, m.node, BREAK_FORCE, INTEGRAL_RATE, CORRECTION, DAMPING) {
            m.pair = it
            data.pairsDirty = true
        }
        if (!held) release(data, m)
    }

    // The whole mini-chain has no contacts, so the freed end keeps none either.
    private fun release(data: CrepusculightData, m: CrepusculightMiniChain) {
        m.released = true
        m.pair = null
        data.pairsDirty = true
        data.setDirty()
    }

    private fun keepNodes(chain: ServerChain, m: CrepusculightMiniChain, data: CrepusculightData) {
        var n = chain.copyNodePositions(scratch)
        if (n * 3 > scratch.size) {
            scratch = DoubleArray(n * 3)
            n = chain.copyNodePositions(scratch)
        }
        if (n < 2) return
        if (m.saved.size < n * 3) m.saved = DoubleArray(n * 3)
        scratch.copyInto(m.saved, 0, 0, n * 3)
        m.savedCount = n
        data.setDirty()
    }

    /** As the native Great Chains: VS saves chains only while its physics runs, so a reload may need the saved nodes. */
    private fun rebuild(level: ServerLevel, data: CrepusculightData, lamp: CrepusculightLamp, m: CrepusculightMiniChain) {
        val world = level.shipObjectWorld
        val bodyId = world.loadedShips.getById(lamp.shipId)?.bodyId ?: return
        if (!level.isLoaded(lamp.pos) || !level.getBlockState(lamp.pos).`is`(EKBlocks.CREPUSCULIGHT.get())) return
        val path = if (m.savedCount >= 2) {
            List(m.savedCount) { Vector3d(m.saved[it * 3], m.saved[it * 3 + 1], m.saved[it * 3 + 2]) }
        } else {
            val t = world.allShips.getById(lamp.shipId)?.transform ?: return
            val from = t.shipToWorld.transformPosition(CrepusculightBlock.loop(lamp.pos, loop), Vector3d())
            listOf(from, Vector3d(from).sub(0.0, m.length, 0.0))
        }
        world.allChains.getById(m.chain)?.let { world.deleteChain(it.id) }
        val chain = create(level, path, bodyId, CrepusculightBlock.loop(lamp.pos, Vector3d())) ?: return
        chain.setTargetLength(m.length)
        m.chain = chain.id
        m.pair = null
        changed(data)
    }

    // CREPUSCULIGHT-DEBUG: strip (whole function)
    private fun debugLamp(level: ServerLevel, lamp: CrepusculightLamp) {
        val world = level.shipObjectWorld
        val line = StringBuilder("[crepusculight] lamp ship ").append(lamp.shipId)
        for (m in lamp.minis) {
            val chain = world.allChains.getById(m.chain)
            val own = chain?.let { c -> DoubleArray(c.status.nodeCount.coerceAtLeast(1) * 3).also { c.copyNodePositions(it) } }
            val ownN = chain?.status?.nodeCount ?: 0
            val target = GreatChainNative.liveChain(level, m.target)
            val tn = target?.status?.nodeCount ?: 0
            val tPos = target?.let { c -> DoubleArray(tn.coerceAtLeast(1) * 3).also { c.copyNodePositions(it) } }
            val state = when {
                m.released -> "released"
                chain?.status?.lifecycle != ChainLifecycle.ACTIVE -> "pending(${chain?.status?.lifecycle})"
                !GreatChainNative.hasRecord(level, m.target) -> "target-gone"
                target == null -> "waiting"
                m.pair == null -> "pairing"
                else -> "active"
            }
            val end = if (own != null && ownN > 0) Vector3d(own[(ownN - 1) * 3], own[(ownN - 1) * 3 + 1], own[(ownN - 1) * 3 + 2]) else null
            val k = m.node.coerceIn(0, (tn - 1).coerceAtLeast(0))
            val goal = if (tPos != null && tn > 0) Vector3d(tPos[k * 3], tPos[k * 3 + 1], tPos[k * 3 + 2]) else null
            val gap = if (end != null && goal != null) "%.3f".format(end.distance(goal)) else "?"
            val rel = m.pair?.let { p ->
                val f = world.allParticles.getById(p.follower)?.velocity
                val g = world.allParticles.getById(p.target)?.velocity
                if (f != null && g != null) "%.3f".format(Vector3d(f).sub(g).length()) else "?"
            } ?: "?"
            line.append(" | mini ").append(m.chain.value).append(" -> rec ").append(m.target).append(" node ").append(m.node)
                .append('/').append(tn).append(" ").append(state).append(" end=").append(end).append(" goal=").append(goal)
                .append(" gap=").append(gap).append(" relV=").append(rel).append(" len=").append("%.2f".format(m.length))
        }
        LOG.info(line.toString())
    }

    private fun publish(level: ServerLevel, data: CrepusculightData) {
        val pairs = ArrayList<JointPair>()
        for (lamp in data.lamps) for (m in lamp.minis) if (!m.released) m.pair?.let(pairs::add)
        level.publishJointPairs(JointSource.CREPUSCULIGHT, pairs)
    }

    fun sendList(player: ServerPlayer) = sendList(player, player.serverLevel().crepusculights)

    private fun sendList(player: ServerPlayer, data: CrepusculightData) {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        var count = 0
        for (lamp in data.lamps) count += lamp.minis.size
        buf.writeVarInt(count)
        for (lamp in data.lamps) for (m in lamp.minis) buf.writeLong(m.chain.value)
        NetworkManager.sendToPlayer(player, LIST, buf)
    }
}
