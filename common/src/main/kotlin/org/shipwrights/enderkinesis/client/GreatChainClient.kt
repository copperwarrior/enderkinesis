package org.shipwrights.enderkinesis.client

import dev.architectury.event.events.client.ClientTickEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.world.level.Level
import net.minecraft.world.phys.HitResult
import org.joml.Matrix4dc
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GreatChainMining
import org.shipwrights.enderkinesis.body.GreatChainNetwork
import org.shipwrights.enderkinesis.body.NO_GREAT_CHAIN_LINK
import org.shipwrights.enderkinesis.body.OrbNear
import org.shipwrights.enderkinesis.body.isNativeLinkKey
import org.shipwrights.enderkinesis.body.nativeLinkKey
import org.shipwrights.enderkinesis.util.ancriteDust
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/** Client mirror of the Great Chain link body ids, and the attack on the picked link. */
@OptIn(GameTickOnly::class, VsBeta::class)
object GreatChainClient {

    private const val NONE = NO_GREAT_CHAIN_LINK

    /** Vanilla MultiPlayerGameMode.destroyDelay after a creative break. */
    private const val CREATIVE_DELAY = 5
    private const val DUST_CHANCE_PER_POWER = 0.04f
    private const val DUST_RANGE_SQR = 32.0 * 32.0
    private const val DUST_SPREAD = 0.3

    // Client thread only: the receivers hop onto it. Insertion order keeps chain order for the collision group cull.
    val ids = LongLinkedOpenHashSet()
    /** Link body id or [nativeLinkKey] to redstone power; a link with power 0 has no entry. Client thread only. */
    val power = Long2ByteOpenHashMap()
    private val dustAt = Vector3d()
    private val nearCache = OrbNear.Cache()

    /** Link key to the crack stage 0..9 that the server sent. Client thread only. */
    val cracks = Long2ByteOpenHashMap()
    private var miningKey = NONE
    private var creativeDelay = 0

    fun init() {
        BodyMiningClient.add(object : BodyMiningClient.Picker {
            override fun tryMine(hit: HitResult?, start: Boolean): Boolean = attack(hit, start)
            override fun release() = this@GreatChainClient.release()
        })
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, GreatChainNetwork.CRACK) { buf, _ ->
            val key = buf.readLong()
            val stage = buf.readByte()
            Minecraft.getInstance().execute { if (stage < 0) cracks.remove(key) else cracks.put(key, stage) }
        }
        GreatChainNativeClient.init()
        onClientLevelPostTick(ClientTickEvent.ClientLevel { level -> spawnDust(level) })
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, GreatChainNetwork.POWER) { buf, _ ->
            val count = buf.readVarInt()
            val list = LongArray(count)
            val powers = ByteArray(count)
            for (i in 0 until count) {
                list[i] = buf.readLong()
                powers[i] = buf.readByte()
            }
            Minecraft.getInstance().execute {
                for (i in 0 until count) if (powers[i].toInt() == 0) power.remove(list[i]) else power.put(list[i], powers[i])
            }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, GreatChainNetwork.ADDED) { buf, _ ->
            val list = GreatChainNetwork.read(buf)
            Minecraft.getInstance().execute { change { for (id in list) ids.add(id) } }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, GreatChainNetwork.REMOVED) { buf, _ ->
            val list = GreatChainNetwork.read(buf)
            Minecraft.getInstance().execute { change { for (id in list) { ids.remove(id); power.remove(id); cracks.remove(id) } } }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, GreatChainNetwork.FULL_LIST) { buf, _ ->
            val list = GreatChainNetwork.read(buf)
            Minecraft.getInstance().execute {
                change {
                    ids.clear()
                    power.clear()
                    cracks.clear()
                    for (id in list) ids.add(id)
                }
            }
        }
    }

    /** Powered links shed ancrite dust; the chance per tick grows with the power. */
    private fun spawnDust(level: ClientLevel) {
        if (power.isEmpty()) return
        val player = Minecraft.getInstance().player ?: return
        val bodies = level.shipObjectWorld.allBodies
        val random = level.random
        val it = power.long2ByteEntrySet().fastIterator()
        while (it.hasNext()) {
            val entry = it.next()
            val p = entry.byteValue.toInt()
            if (random.nextFloat() >= p * DUST_CHANCE_PER_POWER) continue
            val key = entry.longKey
            if (isNativeLinkKey(key)) {
                if (!GreatChainNativeClient.linkCentre(key, dustAt)) continue
            } else {
                val body = bodies.getById(key) ?: continue
                body.renderTransform.toWorld.transformPosition(dustAt.set(0.0, 0.0, 0.0))
            }
            if (dustAt.distanceSquared(player.x, player.y, player.z) > DUST_RANGE_SQR) continue
            level.addParticle(
                ancriteDust(p),
                dustAt.x + (random.nextDouble() - 0.5) * DUST_SPREAD,
                dustAt.y + (random.nextDouble() - 0.5) * DUST_SPREAD,
                dustAt.z + (random.nextDouble() - 0.5) * DUST_SPREAD,
                0.0, 0.0, 0.0,
            )
        }
    }

    private inline fun change(edit: () -> Unit) {
        edit()
        nearCache.invalidate()
    }

    /**
     * Mines the link that [GreatChainPick] put under the crosshair. Survival sends each tick and the server counts the
     * progress; creative breaks one link each [CREATIVE_DELAY] ticks, as vanilla breaks blocks.
     */
    private fun attack(hit: HitResult?, start: Boolean): Boolean {
        if (hit !is GreatChainHitResult) {
            release()
            return false
        }
        val player = Minecraft.getInstance().player ?: return false
        if (player.isUsingItem && !start) return false
        val key = hit.key
        val action = when {
            start || key != miningKey -> GreatChainMining.START
            else -> GreatChainMining.CONTINUE
        }
        miningKey = key
        if (player.abilities.instabuild) {
            if (action == GreatChainMining.CONTINUE && creativeDelay > 0) {
                creativeDelay--
                return true
            }
            creativeDelay = CREATIVE_DELAY
        }
        sendMine(key, action)
        return true
    }

    private fun release() {
        if (miningKey == NONE) return
        sendMine(miningKey, GreatChainMining.STOP)
        miningKey = NONE
    }

    private fun sendMine(key: Long, action: Byte) {
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeLong(key)
        buf.writeByte(action.toInt())
        NetworkManager.sendToServer(GreatChainNetwork.MINE, buf)
    }

    /** Link body [id]'s drawn world-to-body transform; here so that common code never names ClientLevel. */
    fun renderToModel(level: Level, id: Long): Matrix4dc? =
        (level as ClientLevel).shipObjectWorld.allBodies.getById(id)?.renderTransform?.toModel

    /** Ids of the links near a player. Client thread only; the array is shared. */
    fun near(level: Level): LongArray = nearCache.get(level, ids)
}
