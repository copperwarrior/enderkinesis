package org.shipwrights.enderkinesis.spell

import it.unimi.dsi.fastutil.longs.LongArrayList
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.util.Mth
import org.joml.Matrix4dc
import org.joml.Vector3d
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.events.CollisionEvent
import org.valkyrienskies.core.api.physics.ContactPoint
import org.valkyrienskies.core.api.world.properties.DimensionId
import org.valkyrienskies.mod.api.vsApi
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.api.util.UnavailableInKrunch

// VS2 reports contacts on the physics thread; the game thread drains them (see [RuneTriggers]).
@OptIn(VsBeta::class)
object RuneCollisionRouter {

    /** Host positions are in the host's own frame: world or shipyard. */
    private val runes = ConcurrentHashMap<DimensionId, ConcurrentHashMap<BlockPos, MutableSet<Direction>>>()
    private val contacts = ConcurrentLinkedQueue<Pair<DimensionId, BlockPos>>()
    private val pending = AtomicInteger()

    @Volatile private var registered = false

    private class Scratch {
        val point = Vector3d()
        val normal = Vector3d()
        val host = BlockPos.MutableBlockPos()
        /** Trigger cells queued in this event; substep contacts repeat the same face many times. */
        val queued = LongArrayList()
    }

    // Per thread: two dimensions can step physics at the same time.
    private val physScratch: ThreadLocal<Scratch> = ThreadLocal.withInitial(::Scratch)

    // Subscribes on the game thread; the callback runs on the physics thread.
    @OptIn(PhysTickOnly::class, UnavailableInKrunch::class)
    fun register() {
        if (registered) return
        registered = true
        vsApi.collisionStartEvent.on { event, _ -> handle(event) }
    }

    fun add(dimension: DimensionId, host: BlockPos, face: Direction) {
        runes.computeIfAbsent(dimension) { ConcurrentHashMap() }
            .computeIfAbsent(host.immutable()) { ConcurrentHashMap.newKeySet() }
            .add(face)
    }

    fun remove(dimension: DimensionId, host: BlockPos, face: Direction) {
        val byHost = runes[dimension] ?: return
        byHost.computeIfPresent(host) { _, faces -> faces.apply { remove(face) }.takeIf { it.isNotEmpty() } }
    }

    /** Game thread only. */
    fun drain(action: (DimensionId, BlockPos) -> Unit) {
        // A count snapshot: the physics thread keeps adding while this drains.
        repeat(pending.get()) {
            val (dimension, pos) = contacts.poll() ?: return
            pending.decrementAndGet()
            action(dimension, pos)
        }
    }

    @OptIn(PhysTickOnly::class)
    private fun handle(event: CollisionEvent) {
        val byHost = runes[event.dimensionId] ?: return
        if (byHost.isEmpty()) return
        val shipA = event.physLevel.getShipById(event.shipIdA)
        val shipB = event.physLevel.getShipById(event.shipIdB)
        val dimension = event.dimensionId
        val scratch = physScratch.get()
        scratch.queued.clear()
        for (contact in event.contactPoints) {
            if (contact.separation > SEPARATION_EPSILON) continue
            // Ship blocks are in shipyard space. The world body has no ship.
            shipA?.let { check(dimension, byHost, contact, it.transform.worldToShip, scratch) }
            shipB?.let { check(dimension, byHost, contact, it.transform.worldToShip, scratch) }
            if (shipA == null || shipB == null) check(dimension, byHost, contact, null, scratch)
        }
    }

    @OptIn(PhysTickOnly::class)
    private fun check(
        dimension: DimensionId, byHost: Map<BlockPos, Set<Direction>>, contact: ContactPoint, worldToShip: Matrix4dc?,
        scratch: Scratch,
    ) {
        val point = scratch.point.set(contact.position.x(), contact.position.y(), contact.position.z())
        val normal = scratch.normal.set(contact.normal.x(), contact.normal.y(), contact.normal.z())
        if (worldToShip != null) {
            worldToShip.transformPosition(point)
            worldToShip.transformDirection(normal)
        }
        for (sign in SIGNS) {
            val host = scratch.host.set(
                Mth.floor(point.x + sign * normal.x * PROBE_DEPTH),
                Mth.floor(point.y + sign * normal.y * PROBE_DEPTH),
                Mth.floor(point.z + sign * normal.z * PROBE_DEPTH),
            )
            val faces = byHost[host] ?: continue
            for (face in faces) {
                val n = face.normal
                if (Math.abs(normal.x * n.x + normal.y * n.y + normal.z * n.z) < NORMAL_ALIGNMENT) continue
                // The contact must lie on that face of the host, not the opposite one.
                val outward = (point.x - (host.x + 0.5)) * n.x + (point.y - (host.y + 0.5)) * n.y + (point.z - (host.z + 0.5)) * n.z
                if (outward < FACE_OFFSET) continue
                val key = BlockPos.asLong(host.x + face.stepX, host.y + face.stepY, host.z + face.stepZ)
                if (scratch.queued.contains(key)) continue
                scratch.queued.add(key)
                // A stalled game thread must not let the queue grow without bound; ConcurrentLinkedQueue.size is O(n).
                if (pending.get() >= MAX_PENDING) continue
                pending.incrementAndGet()
                contacts.add(dimension to host.relative(face))
            }
        }
    }

    /** In singleplayer the JVM lives across worlds. */
    fun clearSession() {
        runes.clear()
        contacts.clear()
        pending.set(0)
    }

    private val SIGNS = doubleArrayOf(-1.0, 1.0)
    private const val PROBE_DEPTH = 0.1
    private const val SEPARATION_EPSILON = 0.05f
    /** |cos| between the contact normal and the face normal: approximately 25 degrees. */
    private const val NORMAL_ALIGNMENT = 0.9
    /** The face is at 0.5 from the host centre. */
    private const val FACE_OFFSET = 0.35
    /** Far over the trigger cells of one tick; reached only while the game thread stalls. */
    private const val MAX_PENDING = 4096
}
