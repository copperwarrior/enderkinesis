package org.shipwrights.enderkinesis.body

import net.minecraft.world.entity.Entity
import net.minecraft.world.level.Level
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.util.TICKS_PER_SECOND
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.shape.BodyShapeData
import org.valkyrienskies.core.api.world.ShipWorld
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.util.EntityShipCollisionUtils

/**
 * Entity collision against one kind of standalone VS body, with the body's own [shape]. VS2 does not collide entities
 * with standalone bodies. Body positions are read one time for each level and game tick, so a move far from every body
 * costs only a few distance checks. [boundingRadius] holds all of [shape] around the body origin.
 */
@OptIn(VsBeta::class)
abstract class BodyEntityCollision(
    private val shape: BodyShapeData,
    private val boundingRadius: Double,
    /** Runs of this many [nearIds] share one cull sphere; above 1 only when [nearIds] lists neighbours together. */
    private val groupSize: Int = 1,
) {
    init {
        require(groupSize >= 1) { "groupSize must be at least 1" }
    }

    /** False when this side has no body of this kind, so `Entity.move` can skip the collision pass. */
    abstract fun mayCollide(level: Level): Boolean

    /** Ids of the bodies of this kind near a player in [level]. The array can be shared; do not change it. */
    protected abstract fun nearIds(level: Level): LongArray

    private inner class Snapshot {
        var levelIdentity = 0
        var gameTime = Long.MIN_VALUE
        var count = 0
        var ids = LongArray(INITIAL_CAPACITY)
        var x = DoubleArray(INITIAL_CAPACITY)
        var y = DoubleArray(INITIAL_CAPACITY)
        var z = DoubleArray(INITIAL_CAPACITY)
        var reach = DoubleArray(INITIAL_CAPACITY)
        var scaledRadius = DoubleArray(INITIAL_CAPACITY)

        /** Group g holds bodies groupStart[g] until groupStart[g + 1]. */
        var groups = 0
        var groupStart = IntArray(INITIAL_CAPACITY + 1)
        var gx = DoubleArray(INITIAL_CAPACITY)
        var gy = DoubleArray(INITIAL_CAPACITY)
        var gz = DoubleArray(INITIAL_CAPACITY)

        /** Holds each member's cull sphere. */
        var groupRadius = DoubleArray(INITIAL_CAPACITY)

        fun refresh(level: Level) {
            levelIdentity = System.identityHashCode(level)
            gameTime = level.gameTime
            count = 0
            val shipWorld = level.shipObjectWorld
            for (bodyId in nearIds(level)) add(shipWorld, bodyId)
            buildGroups()
        }

        private fun buildGroups() {
            groups = 0
            var start = 0
            while (start < count) {
                val end = minOf(start + groupSize, count)
                var minX = x[start]
                var maxX = minX
                var minY = y[start]
                var maxY = minY
                var minZ = z[start]
                var maxZ = minZ
                for (i in start + 1 until end) {
                    minX = minOf(minX, x[i])
                    maxX = maxOf(maxX, x[i])
                    minY = minOf(minY, y[i])
                    maxY = maxOf(maxY, y[i])
                    minZ = minOf(minZ, z[i])
                    maxZ = maxOf(maxZ, z[i])
                }
                val cx = (minX + maxX) * 0.5
                val cy = (minY + maxY) * 0.5
                val cz = (minZ + maxZ) * 0.5
                var r = 0.0
                for (i in start until end) {
                    val dx = x[i] - cx
                    val dy = y[i] - cy
                    val dz = z[i] - cz
                    r = maxOf(r, Math.sqrt(dx * dx + dy * dy + dz * dz) + scaledRadius[i] + reach[i])
                }
                groupStart[groups] = start
                gx[groups] = cx
                gy[groups] = cy
                gz[groups] = cz
                groupRadius[groups] = r
                groups++
                start = end
            }
            groupStart[groups] = count
        }

        fun groupMeets(g: Int, cx: Double, cy: Double, cz: Double, baseR: Double): Boolean =
            within(gx[g] - cx, gy[g] - cy, gz[g] - cz, baseR + groupRadius[g])

        fun bodyMeets(i: Int, cx: Double, cy: Double, cz: Double, baseR: Double): Boolean =
            within(x[i] - cx, y[i] - cy, z[i] - cz, baseR + scaledRadius[i] + reach[i])

        private fun add(shipWorld: ShipWorld, bodyId: Long) {
            val kinematics = shipWorld.allBodies.getById(bodyId)?.kinematics ?: return
            if (count == ids.size) grow()
            val pos = kinematics.position
            ids[count] = bodyId
            x[count] = pos.x()
            y[count] = pos.y()
            z[count] = pos.z()
            // The snapshot is up to one tick old; widen the cull by the distance the body can cover.
            reach[count] = kinematics.velocity.length() / TICKS_PER_SECOND
            scaledRadius[count] = boundingRadius * kinematics.scaling.x()
            count++
        }

        private fun grow() {
            val size = ids.size * 2
            ids = ids.copyOf(size)
            x = x.copyOf(size)
            y = y.copyOf(size)
            z = z.copyOf(size)
            reach = reach.copyOf(size)
            scaledRadius = scaledRadius.copyOf(size)
            groupStart = groupStart.copyOf(size + 1)
            gx = gx.copyOf(size)
            gy = gy.copyOf(size)
            gz = gz.copyOf(size)
            groupRadius = groupRadius.copyOf(size)
        }
    }

    private fun within(dx: Double, dy: Double, dz: Double, r: Double): Boolean = dx * dx + dy * dy + dz * dz <= r * r

    // Entity.move runs on both the server and client threads.
    private val snapshots: ThreadLocal<Snapshot> = ThreadLocal.withInitial { Snapshot() }

    /** Called when a body of this kind stops part of [movement]. [tickMovement] is the entity's whole move this tick. */
    protected open fun onBlocked(entity: Entity, level: Level, bodyId: Long, blocked: Vec3, tickMovement: Vec3) {}

    private fun snapshotOf(level: Level): Snapshot {
        val snapshot = snapshots.get()
        if (snapshot.gameTime != level.gameTime || snapshot.levelIdentity != System.identityHashCode(level)) {
            snapshot.refresh(level)
        }
        return snapshot
    }

    /**
     * False when no body of this kind can meet [box] anywhere along [movement]. Its sphere holds the cull sphere of
     * each substep that [adjustMovement] gets, so a false here skips only moves that the substeps would not change.
     */
    fun mayMeet(box: AABB, movement: Vec3, level: Level): Boolean {
        if (!mayCollide(level)) return false
        val snapshot = snapshotOf(level)
        if (snapshot.count == 0) return false
        val length = Math.sqrt(movement.lengthSqr())
        val cx = (box.minX + box.maxX + movement.x) * 0.5
        val cy = (box.minY + box.maxY + movement.y) * 0.5
        val cz = (box.minZ + box.maxZ + movement.z) * 0.5
        val halfExt = maxOf(box.maxX - box.minX, box.maxY - box.minY, box.maxZ - box.minZ) * 0.5
        // A substep centre is at most length / 2 from the sweep centre, and a substep is at most length long.
        val sweepR = halfExt + 1.5 * length + CULL_MARGIN
        for (g in 0 until snapshot.groups) {
            if (!snapshot.groupMeets(g, cx, cy, cz, sweepR)) continue
            for (i in snapshot.groupStart[g] until snapshot.groupStart[g + 1]) {
                // A one-body group sphere is the body sphere.
                if (groupSize == 1 || snapshot.bodyMeets(i, cx, cy, cz, sweepR)) return true
            }
        }
        return false
    }

    fun adjustMovement(entity: Entity, movement: Vec3, entityBoundingBox: AABB, level: Level, tickMovement: Vec3): Vec3 {
        if (movement.lengthSqr() <= COLLISION_EPSILON) return movement
        val snapshot = snapshotOf(level)
        if (snapshot.count == 0) return movement

        // The VS2 polygon build in the primitive-shape collision is the expensive part; most pairs are far apart.
        val cx = (entityBoundingBox.minX + entityBoundingBox.maxX) * 0.5
        val cy = (entityBoundingBox.minY + entityBoundingBox.maxY) * 0.5
        val cz = (entityBoundingBox.minZ + entityBoundingBox.maxZ) * 0.5
        val halfExt = maxOf(
            entityBoundingBox.maxX - entityBoundingBox.minX,
            entityBoundingBox.maxY - entityBoundingBox.minY,
            entityBoundingBox.maxZ - entityBoundingBox.minZ,
        ) * 0.5
        val baseCullR = halfExt + Math.sqrt(movement.lengthSqr()) + CULL_MARGIN

        var adjusted = movement
        val shipWorld = level.shipObjectWorld
        for (g in 0 until snapshot.groups) {
            if (!snapshot.groupMeets(g, cx, cy, cz, baseCullR)) continue
            for (i in snapshot.groupStart[g] until snapshot.groupStart[g + 1]) {
                if (groupSize > 1 && !snapshot.bodyMeets(i, cx, cy, cz, baseCullR)) continue
                val body = shipWorld.allBodies.getById(snapshot.ids[i]) ?: continue
                val before = adjusted
                adjusted = EntityShipCollisionUtils.adjustEntityMovementForPrimitiveShapeCollision(
                    entity, adjusted, entityBoundingBox, shape, body.kinematics.transform.toWorld,
                )
                if (adjusted.distanceToSqr(before) > COLLISION_EPSILON) {
                    onBlocked(entity, level, snapshot.ids[i], before.subtract(adjusted), tickMovement)
                }
            }
        }
        return adjusted
    }

    private companion object {
        const val COLLISION_EPSILON: Double = 1.0e-12
        const val CULL_MARGIN: Double = 0.5
        const val INITIAL_CAPACITY = 16
    }
}
