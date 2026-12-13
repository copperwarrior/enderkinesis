package org.shipwrights.enderkinesis.gametest

import com.mojang.logging.LogUtils
import net.minecraft.server.level.ServerLevel
import org.joml.Vector3d
import org.shipwrights.enderkinesis.entity.ConstriliarImpactSounds
import org.shipwrights.enderkinesis.physics.ConstriliarContacts
import org.shipwrights.enderkinesis.util.pointVelocity
import org.valkyrienskies.core.api.event.RegisteredListener
import org.valkyrienskies.core.api.events.CollisionEvent
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import java.util.Locale
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** Contacts that start between two walker bodies in one run. VS2 calls the listener on the physics thread. */
internal class WalkerContacts private constructor() {
    private val starts = AtomicInteger()
    private var hard = 0
    private var listener: RegisteredListener? = null
    private val pendingHard = ConcurrentLinkedQueue<Hard>()
    /** Unordered body pair → game tick of its last counted hard contact; server thread. */
    private val lastHard = HashMap<Pair<Long, Long>, Long>()

    /** The hardest touching point of one contact start; [nx]..[nz] is the normal from B to A. */
    private class Hard(
        val a: Long, val b: Long, val speed: Double,
        val x: Double, val y: Double, val z: Double, val nx: Double, val ny: Double, val nz: Double,
    )

    val count: Int get() = starts.get()

    /** Contacts that met at [HARD_SPEED] or faster: the ones a player sees as a bump. Read after [logHard]. */
    val hardCount: Int get() = hard

    @Suppress("OPT_IN_USAGE") // CollisionEvent is @VsBeta
    private fun onStart(event: CollisionEvent) {
        val dim = event.dimensionId
        if (ConstriliarImpactSounds.walkerOf(dim, event.shipIdA) == null) return
        if (ConstriliarImpactSounds.walkerOf(dim, event.shipIdB) == null) return
        starts.incrementAndGet()
        var peak = 0.0
        var at: Hard? = null
        for (contact in event.contactPoints) {
            if (contact.separation > ConstriliarContacts.TOUCH_SEPARATION) continue
            val v = contact.velocity
            val n = contact.normal
            val approach = -(v.x() * n.x() + v.y() * n.y() + v.z() * n.z())
            if (approach <= peak) continue
            peak = approach
            val p = contact.position
            at = Hard(event.shipIdA, event.shipIdB, approach, p.x(), p.y(), p.z(), n.x(), n.y(), n.z())
        }
        if (peak < HARD_SPEED || at == null) return
        if (pendingHard.size < MAX_PENDING) pendingHard.add(at)
    }

    /**
     * One line per hard contact since the last call, with both walkers' state; server thread. A pair's repeat within
     * [PAIR_REPEAT_TICKS] and a contact during a spawn intro are logged but not counted.
     */
    @OptIn(GameTickOnly::class)
    fun logHard(level: ServerLevel, buildTick: Long) {
        repeat(MAX_PENDING) {
            val h = pendingHard.poll() ?: return
            val a = ConstriliarImpactSounds.walkerOf(level.dimensionId, h.a)
            val b = ConstriliarImpactSounds.walkerOf(level.dimensionId, h.b)
            val pair = minOf(h.a, h.b) to maxOf(h.a, h.b)
            val now = level.gameTime
            val repeat = now - (lastHard[pair] ?: Long.MIN_VALUE / 2) < PAIR_REPEAT_TICKS
            val intro = a?.isSpawnAnimating() == true || b?.isSpawnAnimating() == true
            val counted = !repeat && !intro
            if (counted) {
                hard++
                lastHard[pair] = now
            }
            val note = if (counted) "" else if (repeat) " (same pair again, not counted)" else " (spawn intro, not counted)"
            LOG.info(
                "[EkGameTest] hard contact t={} {} m/s at {} n={}{} A[{}] B[{}]",
                buildTick, fmt(h.speed), "${fmt(h.x)},${fmt(h.y)},${fmt(h.z)}", "${fmt(h.nx)},${fmt(h.ny)},${fmt(h.nz)}", note,
                state(level, h.a, h), state(level, h.b, h),
            )
        }
    }

    @OptIn(GameTickOnly::class)
    private fun state(level: ServerLevel, shipId: Long, h: Hard): String {
        val w = ConstriliarImpactSounds.walkerOf(level.dimensionId, shipId) ?: return "ship $shipId gone"
        val ship = level.shipObjectWorld.loadedShips.getById(shipId)
        // Read a tick after the event: the drain runs on the server thread.
        val motion = if (ship == null) "v=?" else {
            val pv = ship.pointVelocity(Vector3d(h.x, h.y, h.z), Vector3d())
            "v=${fmt(ship.velocity.length())} w=${fmt(ship.angularVelocity.length())} vPoint=${fmt(pv.x)},${fmt(pv.y)},${fmt(pv.z)}"
        }
        val nav = w.surfaceNavigator()
        val target = w.commandTarget()
        return "walker=${w.id} claim=${w.moveClaim?.toString()?.take(CLAIM_CHARS)} $motion " +
            "at=${w.blockPosition().toShortString()} route=${nav.isInProgress()} stall=${nav.stallTicks()} " +
            "jump=${w.jumpPhase()} hold=${w.holdingForPeer()} settled=${w.orderSettledPeek()} follow=${w.followingOwner} " +
            "toGoal=${if (target == null) "-" else fmt(target.distanceTo(w.position()))} ${w.peerCapNote()}"
    }

    fun uninstall() {
        listener?.unregister()
        listener = null
    }

    companion object {
        /** The impact-sound threshold (m/s): slower is a rest contact. */
        private const val HARD_SPEED = 1.0
        /** One bump of a pair often starts twice (VS2 SEPARATION_TICKS). */
        private const val PAIR_REPEAT_TICKS = 10L
        private const val MAX_PENDING = 64
        private const val CLAIM_CHARS = 8
        private val LOG = LogUtils.getLogger()

        private fun fmt(d: Double): String = String.format(Locale.ROOT, "%.2f", d)

        @Suppress("OPT_IN_USAGE") // collisionStartEvent is @VsBeta
        fun install(): WalkerContacts = WalkerContacts().also { c ->
            c.listener = vsApi.collisionStartEvent.on { event, _ -> c.onStart(event) }
        }
    }
}
