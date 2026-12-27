package org.shipwrights.enderkinesis.client

import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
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
                MundaneConcretionRenderer.forgetLight(id)
                nearCache.invalidate()
            }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, MundaneConcretionNetwork.FULL_LIST) { buf, _ ->
            val list = LongArray(buf.readVarInt()) { buf.readLong() }
            Minecraft.getInstance().execute {
                ids.clear()
                MundaneConcretionRenderer.clearLight()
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
        val level = Minecraft.getInstance().level ?: return false
        val best = nearestOnRay(level, eye, look, MAX_REACH)
        if (best == NONE) return false
        val bestT = hitT
        // A Great Chain hit is a MISS that still hides what is behind it.
        val blocker = vanillaHit?.takeIf { it.type != HitResult.Type.MISS || it is GreatChainHitResult }
        if (blocker != null && eye.distanceTo(blocker.location) < bestT) return false
        // The same gate as the server: a refused hit still takes the attack, so the block behind the lump is not hit.
        if (mineRestricted(level, best)) return true
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeLong(best)
        NetworkManager.sendToServer(MundaneConcretionNetwork.MINE, buf)
        return true
    }

    // Ray parameter of the last [nearestOnRay] hit; client thread only.
    private var hitT = 0.0

    /** The id of the nearest concretion near a player that the ray meets within [maxT], or [NONE]. Client thread only. */
    fun nearestOnRay(level: ClientLevel, eye: Vec3, look: Vec3, maxT: Double): Long {
        if (ids.isEmpty()) return NONE
        val bodies = level.shipObjectWorld.allBodies
        var best = NONE
        var bestT = maxT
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
        hitT = bestT
        return best
    }

    private fun mineRestricted(level: ClientLevel, id: Long): Boolean {
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return true
        val mode = mc.gameMode?.playerMode ?: return true
        val toWorld = level.shipObjectWorld.allBodies.getById(id)?.renderTransform?.toWorld ?: return true
        val centre = toWorld.transformPosition(rayOrigin.set(0.0, 0.0, 0.0))
        return player.blockActionRestricted(level, BlockPos.containing(centre.x, centre.y, centre.z), mode)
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

    const val NONE = Long.MIN_VALUE
}
