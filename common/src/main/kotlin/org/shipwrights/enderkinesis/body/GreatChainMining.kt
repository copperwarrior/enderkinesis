package org.shipwrights.enderkinesis.body

import dev.architectury.event.events.common.PlayerEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import java.util.UUID
import net.minecraft.core.BlockPos
import net.minecraft.core.particles.BlockParticleOption
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundSource
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.LevelEvent
import net.minecraft.world.level.block.state.BlockState
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.registry.EKItems
import org.shipwrights.enderkinesis.util.onServerPostTick
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/** Mining one Great Chain link like an ancrite chain block: its break time, its tool rule, one Great Chain as the drop. */
@OptIn(GameTickOnly::class, VsBeta::class)
object GreatChainMining {

    const val START: Byte = 0
    const val CONTINUE: Byte = 1
    const val STOP: Byte = 2

    /** Eye to the link centre less the link's reach; vanilla reach is about 4.5 with some slack for ping. */
    private const val MAX_RANGE = 6.0

    /** A hit stream with a gap this long has stopped; packets lost on release must not leave a crack. */
    private const val STALE_TICKS = 5L

    /** Vanilla sends block break progress to players this near. */
    private const val CRACK_RANGE_SQR = 32.0 * 32.0
    private const val CRACK_STAGES = 10

    /** Vanilla MultiPlayerGameMode.continueDestroyBlock plays the hit sound when destroyTicks % 4 == 0. */
    private const val HIT_SOUND_TICKS = 4

    private const val HIT_VOLUME = 0.5f
    private const val HIT_PITCH = 0.8f
    private const val HIT_PARTICLES = 4

    /** Break time and tool rule. */
    private val RULE: BlockState get() = EKBlocks.ANCRITE_CHAIN.get().defaultBlockState()

    /** The look of a link for hit and break particles and sounds. */
    internal val LOOK: BlockState get() = Blocks.CHAIN.defaultBlockState()

    /** [key] is a link body id, or a native chain link's [nativeLinkKey]. */
    private class Progress(val key: Long, val level: ServerLevel, var mined: Float, var lastHitTick: Long) {
        var stage = -1
        var hits = 0
        val centre = Vector3d()
    }

    // Server thread only. One link at a time for each player, as vanilla mines one block at a time.
    private val progress = HashMap<UUID, Progress>()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.C2S, GreatChainNetwork.MINE) { buf, ctx ->
            val key = buf.readLong()
            val action = buf.readByte()
            val player = ctx.player as? ServerPlayer ?: return@registerReceiver
            ctx.queue { mine(player, key, action) }
        }
        PlayerEvent.PLAYER_QUIT.register { player -> stop(player.uuid) }
        onServerPostTick { dropStale() }
    }

    fun clearSession() = progress.clear()

    internal fun mine(player: ServerPlayer, key: Long, action: Byte) {
        if (action == STOP) {
            stop(player.uuid)
            return
        }
        val level = player.serverLevel()
        if (player.isSpectator || !player.isAlive || key == NO_GREAT_CHAIN_LINK) return
        val centre = centreOf(level, key) ?: return
        if (player.eyePosition.distanceToSqr(centre.x(), centre.y(), centre.z()) > reachSqr()) return
        val cell = BlockPos.containing(centre.x(), centre.y(), centre.z())
        // Adventure mode, spawn protection and the world border, as for a block.
        if (player.blockActionRestricted(level, cell, player.gameMode.gameModeForPlayer)) return
        if (player.abilities.instabuild) {
            breakLink(player, key, centre, cell, drops = false)
            return
        }
        val now = level.gameTime
        val held = progress[player.uuid]?.takeIf { it.key == key && it.level === level }
        // A link that the player has hit in this tick already gets no more.
        if (held != null && held.lastHitTick == now) return
        // A start or a new link credits one tick, as vanilla's first destroy tick does; a stream gap credits its ticks.
        val mining = if (held == null || action == START) {
            if (held == null) stop(player.uuid)
            Progress(key, level, 0f, now - 1).also { progress[player.uuid] = it }
        } else held
        mining.centre.set(centre)
        mining.mined += miningCredit(RULE.getDestroyProgress(player, level, cell), now - mining.lastHitTick)
        mining.lastHitTick = now
        if (mining.hits++ % HIT_SOUND_TICKS == 0) {
            level.playSound(null, centre.x(), centre.y(), centre.z(), LOOK.soundType.hitSound, SoundSource.BLOCKS, HIT_VOLUME, HIT_PITCH)
        }
        level.sendParticles(BlockParticleOption(ParticleTypes.BLOCK, LOOK), centre.x(), centre.y(), centre.z(), HIT_PARTICLES, 0.2, 0.2, 0.2, 0.05)
        if (mining.mined >= 1f) {
            progress.remove(player.uuid)
            sendCrack(mining, -1)
            breakLink(player, key, centre, cell, player.hasCorrectToolForDrops(RULE))
            return
        }
        val stage = (mining.mined * CRACK_STAGES).toInt().coerceIn(0, CRACK_STAGES - 1)
        if (stage != mining.stage) sendCrack(mining, stage)
    }

    private fun centreOf(level: ServerLevel, key: Long): Vector3dc? {
        if (isNativeLinkKey(key)) return GreatChainNative.linkCentre(level, nativeKeyChain(key), nativeKeyIndex(key))
        if (!GreatChains.isLink(level, key)) return null
        return level.shipObjectWorld.allBodies.getById(key)?.kinematics?.position
    }

    private fun stop(player: UUID) {
        val held = progress.remove(player) ?: return
        sendCrack(held, -1)
    }

    private fun dropStale() {
        if (progress.isEmpty()) return
        val it = progress.values.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.level.gameTime - p.lastHitTick <= STALE_TICKS) continue
            it.remove()
            sendCrack(p, -1)
        }
    }

    private fun sendCrack(p: Progress, stage: Int) {
        if (p.stage == stage) return
        p.stage = stage
        val c = p.centre
        for (player in p.level.players()) {
            if (player.distanceToSqr(c.x, c.y, c.z) > CRACK_RANGE_SQR) continue
            val buf = FriendlyByteBuf(Unpooled.buffer())
            buf.writeLong(p.key)
            buf.writeByte(stage)
            NetworkManager.sendToPlayer(player, GreatChainNetwork.CRACK, buf)
        }
    }

    private fun reachSqr(): Double {
        val r = MAX_RANGE + GREAT_CHAIN_LINK.boundingRadius
        return r * r
    }

    /** The drop of one link: one Great Chain at [at]. */
    internal fun dropLink(level: ServerLevel, at: Vector3dc) {
        val item = ItemEntity(level, at.x(), at.y(), at.z(), ItemStack(EKItems.GREAT_CHAIN.get()))
        item.setDefaultPickUpDelay()
        level.addFreshEntity(item)
    }

    private fun breakLink(player: ServerPlayer, key: Long, centre: Vector3dc, cell: BlockPos, drops: Boolean) {
        val level = player.serverLevel()
        // Copied first: the body's own position goes away with it.
        val at = Vector3d(centre)
        if (isNativeLinkKey(key)) {
            if (!GreatChainNative.cut(level, nativeKeyChain(key), nativeKeyIndex(key))) return
        } else {
            GreatChains.removeLink(level, key)
        }
        if (drops) dropLink(level, at)
        if (!player.abilities.instabuild) player.mainHandItem.mineBlock(level, RULE, cell, player)
        level.levelEvent(LevelEvent.PARTICLES_DESTROY_BLOCK, cell, Block.getId(LOOK))
    }
}
