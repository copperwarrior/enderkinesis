package org.shipwrights.enderkinesis.dimension.tendril

import dev.architectury.event.events.common.LifecycleEvent
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundSource
import net.minecraft.util.RandomSource
import org.shipwrights.enderkinesis.dimension.YGANN_SEA_ABOVE_KILL_PLANE
import org.shipwrights.enderkinesis.dimension.YgannAbyss
import org.shipwrights.enderkinesis.dimension.killPlaneY
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.util.RestoredBodies
import org.shipwrights.enderkinesis.util.deleteStandaloneBody
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.events.CollisionEvent
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.api.vsApi
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.max
import kotlin.math.sqrt

private const val MAX_CONTACTS_PER_TICK = 16

/** The server side of the Tendril Rise: places the three tendrils, owns their bodies, and plays the hull contacts. */
@OptIn(GameTickOnly::class, VsBeta::class)
object YgannTendrilRise {

    // Server thread only.
    private var plan: TendrilPlan? = null
    private val saved = RestoredBodies(YgannTendrilMark::class.java)

    /** Body ids of the running event. The physics thread reads it for contacts, so it is replaced, never changed. */
    @Volatile private var bodyIds = LongArray(0)

    private class Contact(val x: Double, val y: Double, val z: Double, val a: Long, val b: Long)

    private val contacts = ConcurrentLinkedQueue<Contact>()

    fun init() {
        saved.init()
        LifecycleEvent.SERVER_STOPPING.register(::stop)
        LifecycleEvent.SERVER_STOPPED.register {
            saved.clear()
            contacts.clear()
        }
        onServerLevelPostTick(::levelTick)
        @Suppress("OPT_IN_USAGE") // CollisionEvent is @VsBeta
        vsApi.collisionStartEvent.on { event, _ -> onContact(event) }
    }

    val running: TendrilPlan? get() = plan

    /** Places and builds the event. False when no player is in the Abyss to place it by. */
    fun start(level: ServerLevel, seed: Long, startTick: Long, anchor: ServerPlayer?): Boolean {
        stop(level.server)
        val who = anchor?.takeIf { it.level() == level } ?: level.players().firstOrNull() ?: return false
        val anim = YGANN_TENDRIL
        val random = RandomSource.create(seed)
        val xs = DoubleArray(TENDRIL_COUNT)
        val zs = DoubleArray(TENDRIL_COUNT)
        val heights = DoubleArray(TENDRIL_COUNT)
        placeTendrils(random, who.x, who.z, xs, zs, heights) { x, z -> shipGap(level, x, z) }
        val seaY = killPlaneY(level.minBuildHeight) + YGANN_SEA_ABOVE_KILL_PLANE
        val next = tendrilPlan(anim, seed, startTick, seaY, xs, zs, heights)
        val elapsed = next.elapsed(level.gameTime)
        val ids = LongArray(TENDRIL_COUNT)
        var n = 0
        for (i in 0 until TENDRIL_COUNT) level.createTendrilBody(anim, next, i, elapsed)?.let { ids[n++] = it }
        bodyIds = ids.copyOf(n)
        plan = next
        TendrilPlans.server = next
        return true
    }

    /** Horizontal distance from (x, z) to the nearest loaded ship box of the level; negative inside one. */
    private fun shipGap(level: ServerLevel, x: Double, z: Double): Double {
        var gap = Double.POSITIVE_INFINITY
        val dim = level.dimensionId
        for (ship in level.shipObjectWorld.loadedShips) {
            if (ship.chunkClaimDimension != dim) continue
            val box = ship.worldAABB
            val dx = max(box.minX() - x, x - box.maxX())
            val dz = max(box.minZ() - z, z - box.maxZ())
            val d = if (dx <= 0.0 && dz <= 0.0) max(dx, dz) else sqrt(max(dx, 0.0).let { it * it } + max(dz, 0.0).let { it * it })
            if (d < gap) gap = d
        }
        return gap
    }

    fun stop(server: MinecraftServer) {
        val level = server.getLevel(YgannAbyss.LEVEL_KEY)
        if (level != null) for (id in bodyIds) level.deleteStandaloneBody(id)
        bodyIds = LongArray(0)
        plan = null
        TendrilPlans.server = null
    }

    /** Packet tail of the running event: count, then x, z, height of each tendril. */
    fun write(buf: FriendlyByteBuf) {
        val p = plan
        buf.writeVarInt(p?.tendrils?.size ?: 0)
        if (p == null) return
        for (spec in p.tendrils) {
            buf.writeDouble(spec.x)
            buf.writeDouble(spec.z)
            buf.writeFloat(spec.height.toFloat())
        }
    }

    private fun levelTick(level: ServerLevel) {
        if (level.dimension() != YgannAbyss.LEVEL_KEY) return
        level.deleteStrayTendrilBodies(saved.take(level))
        if (plan == null) return
        val now = level.gameTime
        for (id in bodyIds) level.feedTendrilBody(id, now)
        pushTendrilEntities(level, null)
        playContacts(level)
    }

    @Suppress("OPT_IN_USAGE") // CollisionEvent is @VsBeta
    private fun onContact(event: CollisionEvent) {
        val ids = bodyIds
        if (ids.isEmpty()) return
        val aIs = event.shipIdA in ids
        val bIs = event.shipIdB in ids
        if (aIs == bIs) return
        val p = event.contactPoints.firstOrNull()?.position ?: return
        if (contacts.size < MAX_CONTACTS_PER_TICK) contacts.add(Contact(p.x(), p.y(), p.z(), event.shipIdA, event.shipIdB))
    }

    /** One contact sound when a ship first touches a tendril; VS2 sends no new start while the contact lasts. */
    private fun playContacts(level: ServerLevel) {
        val ships = level.shipObjectWorld.allShips
        for (k in 0 until MAX_CONTACTS_PER_TICK) {
            val c = contacts.poll() ?: return
            val other = if (c.a in bodyIds) c.b else c.a
            if (ships.getById(other) == null) continue
            level.playSound(null, c.x, c.y, c.z, EKSounds.YGANN_TENDRIL_CONTACT.get(), SoundSource.AMBIENT, 1f, 1f)
        }
    }
}
