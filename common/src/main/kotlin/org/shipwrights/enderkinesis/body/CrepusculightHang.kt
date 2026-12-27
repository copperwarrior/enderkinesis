package org.shipwrights.enderkinesis.body

import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import net.minecraft.core.BlockPos
import net.minecraft.network.chat.Component
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundSource
import net.minecraft.world.InteractionHand
import net.minecraft.world.level.block.Block
import org.joml.Quaterniond
import org.joml.Vector3d
import org.joml.Vector3dc
import org.joml.Vector3i
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.block.CrepusculightBlock
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.registry.EKItems
import org.shipwrights.enderkinesis.util.onServerPostTick
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.world.ServerShipWorld
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import org.shipwrights.enderkinesis.util.staticDebug // STATIC-DEBUG: strip
import org.valkyrienskies.mod.common.vsCore
import kotlin.math.floor

/**
 * A Crepusculight used on a native Great Chain link becomes a one-block ship that hangs under the link on two
 * mini-chains, one to each end node of the link ([CrepusculightChains]). The Great Chain itself stays one chain.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object CrepusculightHang {
    /** C2S: link key and hand. */
    val HANG: ResourceLocation = EnderkinesisMod.id("crepusculight/hang")

    /** As [GreatChainMining]: vanilla reach with some slack for ping, plus the link's own reach. */
    private const val MAX_RANGE = 6.0
    private const val PLACE_PITCH = 0.8f

    /** The lamp's top loop hangs this far under the link centre; it sets the mini-chain length. */
    private const val DROP = 1.5

    /** A new ship waits static here until VS gives it a body to pin to; nothing is saved, as it takes few ticks. */
    private class Pending(
        val level: ServerLevel, val holder: GreatChainAnchorRef, val chainId: Long, val link: Int, val onAttached: ((Long) -> Unit)?,
    )

    // Server thread only.
    private val pending = ArrayList<Pending>()
    private val start = Vector3d()
    private val end = Vector3d()
    private val loop = Vector3d()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, HANG) { buf, ctx ->
            val key = buf.readLong()
            val hand = buf.readEnum(InteractionHand::class.java)
            val player = ctx.player as? ServerPlayer ?: return@registerReceiver
            ctx.queue { hang(player, key, hand) }
        }
        onServerPostTick { attachPending() }
        CrepusculightChains.init()
    }

    fun clearSession() = pending.clear()

    /** Client side. */
    fun send(key: Long, hand: InteractionHand) {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeLong(key)
        buf.writeEnum(hand)
        NetworkManager.sendToServer(HANG, buf)
    }

    private fun hang(player: ServerPlayer, key: Long, hand: InteractionHand) {
        val stack = player.getItemInHand(hand)
        if (!stack.`is`(EKItems.CREPUSCULIGHT_ITEM.get()) || player.isSpectator || !player.isAlive) return
        val level = player.serverLevel()
        // Body-link chains are a test mode; their links have no native node to pin to.
        val chainId = if (isNativeLinkKey(key)) nativeKeyChain(key) else return refuse(player)
        val link = nativeKeyIndex(key)
        if (!loopUnder(level, chainId, link)) return refuse(player)
        val reach = MAX_RANGE + GREAT_CHAIN_LINK.boundingRadius
        if (player.eyePosition.distanceToSqr(loop.x, loop.y, loop.z) > reach * reach) return
        if (player.blockActionRestricted(level, BlockPos.containing(loop.x, loop.y, loop.z), player.gameMode.gameModeForPlayer)) return
        pending.add(Pending(level, makeShip(level, loop), chainId, link, null))
        val sound = EKBlocks.CREPUSCULIGHT.get().defaultBlockState().soundType
        level.playSound(null, loop.x, loop.y, loop.z, sound.placeSound, SoundSource.BLOCKS, (sound.volume + 1f) / 2f, sound.pitch * PLACE_PITCH)
        if (!player.abilities.instabuild) stack.shrink(1)
    }

    /**
     * Hangs a lamp under link [link] of native chain [chainId] with no player, as worldgen does. [onAttached] gets the
     * lamp ship id once its mini-chains hold. False when the link is gone.
     */
    fun hangOn(level: ServerLevel, chainId: Long, link: Int, onAttached: ((Long) -> Unit)? = null): Boolean {
        if (!loopUnder(level, chainId, link)) return false
        pending.add(Pending(level, makeShip(level, loop), chainId, link, onAttached))
        return true
    }

    /** Sets [start], [end] to the link's nodes and [loop] to [DROP] under its centre; false when the link is gone. */
    private fun loopUnder(level: ServerLevel, chainId: Long, link: Int): Boolean {
        if (!GreatChainNative.linkNodes(level, chainId, link, start, end)) return false
        loop.set(start).add(end).mul(0.5).sub(0.0, DROP, 0.0)
        return true
    }

    private fun refuse(player: ServerPlayer) =
        player.displayClientMessage(Component.translatable("block.enderkinesis.crepusculight.cannot_hang"), true)

    /** As VS2's TestHingeBlock: an empty ship, the block at its claim centre, then a teleport that puts the loop on [pin]. */
    private fun makeShip(level: ServerLevel, pin: Vector3dc): GreatChainAnchorRef {
        val cell = Vector3i(floor(pin.x()).toInt(), floor(pin.y()).toInt(), floor(pin.z()).toInt())
        val ship = level.shipObjectWorld.createNewShipAtBlock(cell, false, 1.0, level.dimensionId)
        staticDebug("CrepusculightHang.makeShip", ship.id, true, level, ship.chunkClaimDimension) // STATIC-DEBUG: strip
        ship.isStatic = true
        val c = ship.transform.positionInShip
        val pos = BlockPos.containing(c.x(), c.y(), c.z())
        level.setBlock(pos, EKBlocks.CREPUSCULIGHT.get().defaultBlockState(), Block.UPDATE_ALL)
        moveTo(level, ship, pos, pin)
        return GreatChainAnchorRef(ship.id, pos)
    }

    private fun moveTo(level: ServerLevel, ship: ServerShip, pos: BlockPos, pin: Vector3dc) {
        val data = vsCore.newShipTeleportData(
            newPos = Vector3d(pin),
            newPosInShip = CrepusculightBlock.loop(pos, Vector3d()),
            newRot = Quaterniond(),
            newDimension = level.dimensionId,
            newScale = 1.0,
        )
        vsCore.teleportShip(level.shipObjectWorld as ServerShipWorld, ship, data)
    }

    /** A ship whose block or chain went before it got its body is left as a free ship. */
    private fun attachPending() {
        if (pending.isEmpty()) return
        val it = pending.iterator()
        while (it.hasNext()) {
            val p = it.next()
            val world = p.level.shipObjectWorld
            if (world.allShips.getById(p.holder.shipId) == null) {
                it.remove()
                continue
            }
            val ship = world.loadedShips.getById(p.holder.shipId) ?: continue
            if (ship.bodyId == null) continue
            it.remove()
            if (!p.level.getBlockState(p.holder.pos).`is`(EKBlocks.CREPUSCULIGHT.get())) {
                CrepusculightChains.deleteIfOnlyLamp(p.level, ship)
                continue
            }
            val found = loopUnder(p.level, p.chainId, p.link)
            if (found) moveTo(p.level, ship, p.holder.pos, loop)
            staticDebug("CrepusculightHang.attach", ship.id, false, p.level, ship.chunkClaimDimension) // STATIC-DEBUG: strip
            ship.isStatic = false
            if (found && !CrepusculightChains.attach(p.level, p.holder.shipId, p.holder.pos, p.chainId, p.link, loop, start, end)) {
                LOG.warn("Crepusculight ship {} did not hang on native chain {}", p.holder.shipId, p.chainId)
            } else if (found) {
                p.onAttached?.invoke(p.holder.shipId)
            }
        }
    }

    private val LOG: org.slf4j.Logger = com.mojang.logging.LogUtils.getLogger()
}
