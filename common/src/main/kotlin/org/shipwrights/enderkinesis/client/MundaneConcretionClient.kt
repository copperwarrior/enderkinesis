package org.shipwrights.enderkinesis.client

import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.client.Minecraft
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.Level
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.MundaneConcretionNetwork
import org.shipwrights.enderkinesis.body.OrbNear
import org.shipwrights.enderkinesis.body.concretionRayEnter
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/** Client mirror of the concretion body ids, the crosshair test against them, and the mine packet. */
@OptIn(GameTickOnly::class, VsBeta::class)
object MundaneConcretionClient {

    /** Same reach as the Ga'Mylan cage attack. */
    private const val MAX_REACH = 5.0

    // Client thread only: the receivers hop onto it.
    val ids = LongOpenHashSet()
    private val nearCache = OrbNear.Cache()
    private val rayOrigin = Vector3d()
    private val rayDir = Vector3d()
    private var lastPushTick = Long.MIN_VALUE

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, MundaneConcretionNetwork.ADDED) { buf, _ ->
            val id = buf.readLong()
            Minecraft.getInstance().execute {
                ids.add(id)
                nearCache.invalidate()
            }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, MundaneConcretionNetwork.REMOVED) { buf, _ ->
            val id = buf.readLong()
            Minecraft.getInstance().execute {
                ids.remove(id)
                nearCache.invalidate()
            }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, MundaneConcretionNetwork.FULL_LIST) { buf, _ ->
            val list = LongArray(buf.readVarInt()) { buf.readLong() }
            Minecraft.getInstance().execute {
                ids.clear()
                for (id in list) ids.add(id)
                nearCache.invalidate()
            }
        }
    }

    /** Ids of the concretions near a player. Client thread only; the array is shared. */
    fun near(level: Level): LongArray = nearCache.get(level, ids)

    /**
     * Called from the attack mixin each attack tick. Sends a mine packet and returns true when the crosshair finds
     * a concretion before any block or entity.
     */
    @JvmStatic
    fun tryMine(eye: Vec3, look: Vec3, vanillaHit: HitResult?): Boolean {
        if (ids.isEmpty()) return false
        val level = Minecraft.getInstance().level ?: return false
        val bodies = level.shipObjectWorld.allBodies
        var best = NONE
        var bestT = MAX_REACH
        for (id in near(level)) {
            val toModel = bodies.getById(id)?.renderTransform?.toModel ?: continue
            // The body-frame ray keeps the world ray's parameter, so t stays a world distance at any scale.
            toModel.transformPosition(rayOrigin.set(eye.x, eye.y, eye.z))
            toModel.transformDirection(rayDir.set(look.x, look.y, look.z))
            val t = concretionRayEnter(rayOrigin.x, rayOrigin.y, rayOrigin.z, rayDir.x, rayDir.y, rayDir.z)
            if (t >= 0.0 && t < bestT) {
                bestT = t
                best = id
            }
        }
        if (best == NONE) return false
        // A Great Chain hit is a MISS that still hides what is behind it.
        val blocker = vanillaHit?.takeIf { it.type != HitResult.Type.MISS || it is GreatChainHitResult }
        if (blocker != null && eye.distanceTo(blocker.location) < bestT) return false
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeLong(best)
        NetworkManager.sendToServer(MundaneConcretionNetwork.MINE, buf)
        return true
    }

    /** For the local player only, at most once for each client tick; the server checks that the lump is free and near. */
    fun sendPush(entity: Entity, level: Level, bodyId: Long, blocked: Vec3, moved: Vec3) {
        if (entity !== Minecraft.getInstance().player || level.gameTime == lastPushTick) return
        lastPushTick = level.gameTime
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeLong(bodyId)
        buf.writeFloat(blocked.x.toFloat())
        buf.writeFloat(blocked.y.toFloat())
        buf.writeFloat(blocked.z.toFloat())
        buf.writeFloat(moved.x.toFloat())
        buf.writeFloat(moved.y.toFloat())
        buf.writeFloat(moved.z.toFloat())
        NetworkManager.sendToServer(MundaneConcretionNetwork.PUSH, buf)
    }

    private const val NONE = Long.MIN_VALUE
}
