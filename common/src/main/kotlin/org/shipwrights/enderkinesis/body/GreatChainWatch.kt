package org.shipwrights.enderkinesis.body

import dev.architectury.event.events.common.PlayerEvent
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.UUID
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.toWorldCoordinates

/**
 * Which players see which Great Chains. Link power and the native chain list go only to players whose view distance
 * holds a chain; a chain that comes into view gets its full link power, so a player never keeps a stale glow.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object GreatChainWatch {
    private const val CHECK_TICKS = 20L

    /** A chain's sample point is its middle link; 64 links at the longest pitch reach about 20 blocks from it. */
    private const val CHAIN_REACH = 32.0

    /** [body] holds the first link id of each body chain in view, [native] the native chain ids. */
    private class Seen {
        var dim = ""
        val body = LongOpenHashSet()
        val native = LongOpenHashSet()
    }

    // Server thread only.
    private val seen = HashMap<UUID, Seen>()
    private val nearBody = LongOpenHashSet()
    private val nearNative = LongOpenHashSet()
    private val nativeList = ArrayList<NativeGreatChain>()
    private val recipients = ArrayList<ServerPlayer>()

    fun init() {
        PlayerEvent.PLAYER_QUIT.register { player -> seen.remove(player.uuid) }
    }

    fun clearSession() = seen.clear()

    fun tick(level: ServerLevel) {
        val data = level.greatChainNative
        val dirty = data.listDirty
        data.listDirty = false
        if (!dirty && level.gameTime % CHECK_TICKS != 0L) return
        for (player in level.players()) refresh(player, sendList = dirty)
    }

    /** A player joined, changed dimension or respawned: sends what is in view now, as if it saw nothing before. */
    fun restart(player: ServerPlayer) {
        seen.remove(player.uuid)
        refresh(player, sendList = true)
    }

    /** Sends link power to the players who see the chain whose first link key is [firstKey]. */
    fun sendPower(level: ServerLevel, firstKey: Long, ids: LongArray, powers: ByteArray, count: Int) {
        recipients.clear()
        val dim = level.dimensionId
        for (player in level.players()) {
            val s = seen[player.uuid] ?: continue
            if (s.dim != dim) continue
            val sees = if (isNativeLinkKey(firstKey)) s.native.contains(nativeKeyChain(firstKey)) else s.body.contains(firstKey)
            if (sees) recipients.add(player)
        }
        if (recipients.isNotEmpty()) GreatChainNetwork.sendPower(recipients, ids, powers, count)
        recipients.clear()
    }

    private fun refresh(player: ServerPlayer, sendList: Boolean) {
        val level = player.serverLevel()
        val s = seen.getOrPut(player.uuid) { Seen() }
        if (s.dim != level.dimensionId) {
            s.dim = level.dimensionId
            s.body.clear()
            s.native.clear()
        }
        val rSqr = viewRangeSqr(level)
        refreshBodies(player, level, s, rSqr)
        nearNative.clear()
        for (c in level.greatChainNative.chains.values) {
            if (!nativeInView(level, c, player, rSqr)) continue
            nativeList.add(c)
            nearNative.add(c.chainId.value)
        }
        if (sendList || nearNative != s.native) GreatChainNative.sendList(player, nativeList)
        for (c in nativeList) if (!s.native.contains(c.chainId.value)) GreatChainSignal.sendState(player, c.signalKeys, c.signal)
        s.native.clear()
        s.native.addAll(nearNative)
        nativeList.clear()
    }

    private fun refreshBodies(player: ServerPlayer, level: ServerLevel, s: Seen, rSqr: Double) {
        nearBody.clear()
        val bodies = level.shipObjectWorld.allBodies
        GreatChains.inVsDim(level.dimensionId)?.values?.forEach { data ->
            val ids = data.linkIds
            if (data.removed || ids.isEmpty()) return@forEach
            val p = bodies.getById(ids[ids.size / 2])?.kinematics?.position ?: return@forEach
            if (!inView(player, p.x(), p.z(), rSqr)) return@forEach
            nearBody.add(ids[0])
            if (!s.body.contains(ids[0])) GreatChainSignal.sendState(player, ids, data.signal)
        }
        s.body.clear()
        s.body.addAll(nearBody)
        nearBody.clear()
    }

    private fun viewRangeSqr(level: ServerLevel): Double {
        val r = level.server.playerList.viewDistance * 16.0 + CHAIN_REACH
        return r * r
    }

    /** True when a player in [level] has [c] in view. */
    fun watched(level: ServerLevel, c: NativeGreatChain): Boolean {
        val rSqr = viewRangeSqr(level)
        val players = level.players()
        for (i in players.indices) if (nativeInView(level, c, players[i], rSqr)) return true
        return false
    }

    /** The middle drawn link, else the middle saved node, else an anchor; a chain with none of these counts as in view. */
    private fun nativeInView(level: ServerLevel, c: NativeGreatChain, player: ServerPlayer, rSqr: Double): Boolean {
        val poses = c.poses
        if (poses.count > 0) {
            val i = poses.count / 2
            return inView(player, poses.centreX(i), poses.centreZ(i), rSqr)
        }
        if (c.savedCount > 0) {
            val i = c.savedCount / 2 * 3
            return inView(player, c.saved[i], c.saved[i + 2], rSqr)
        }
        val pos = (c.anchorA ?: c.anchorB)?.pos ?: return true
        // A ship anchor's block is in the shipyard.
        val w = level.toWorldCoordinates(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5)
        return inView(player, w.x, w.z, rSqr)
    }

    private fun inView(player: ServerPlayer, x: Double, z: Double, rSqr: Double): Boolean {
        val dx = x - player.x
        val dz = z - player.z
        return dx * dx + dz * dz <= rSqr
    }
}
