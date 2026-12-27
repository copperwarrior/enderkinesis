package org.shipwrights.enderkinesis.body

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.Level
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Quaterniond
import org.shipwrights.enderkinesis.client.GreatChainNativeClient
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.util.EntityShipCollisionUtils

/**
 * Entities stand on the drawn links of the native test chains: the link shape at each pose derived from the nodes,
 * the same way on both sides. Collision only; an entity does not push the nodes.
 */
@OptIn(VsBeta::class, GameTickOnly::class)
object GreatChainNativeEntityCollision {
    private const val COLLISION_EPSILON = 1.0e-12
    private const val CULL_MARGIN = 0.5

    private class Snapshot {
        var levelIdentity = 0
        var gameTime = Long.MIN_VALUE
        var count = 0
        var x = DoubleArray(INITIAL)
        var y = DoubleArray(INITIAL)
        var z = DoubleArray(INITIAL)
        var toWorld = Array(INITIAL) { Matrix4d() }
        val q = Quaterniond()

        fun refresh(level: Level) {
            levelIdentity = System.identityHashCode(level)
            gameTime = level.gameTime
            count = 0
            if (level is ServerLevel) {
                // GreatChainNative.tick steps the poses each game tick; collision only reads them.
                for (c in level.greatChainNative.chains.values) add(c.poses)
            } else if (level.isClientSide) {
                // The client draws and steps the poses each frame; collision reads the last drawn ones.
                val refs = GreatChainNativeClient.entries
                for (i in refs.indices) add(refs[i].poses)
            }
        }

        private fun add(poses: NativeLinkPoses) {
            val n = poses.count
            for (i in 0 until n) {
                if (count == x.size) grow()
                x[count] = poses.centreX(i)
                y[count] = poses.centreY(i)
                z[count] = poses.centreZ(i)
                toWorld[count].translationRotate(x[count], y[count], z[count], poses.rotation(i, q))
                count++
            }
        }

        private fun grow() {
            val size = x.size * 2
            x = x.copyOf(size)
            y = y.copyOf(size)
            z = z.copyOf(size)
            val old = toWorld
            toWorld = Array(size) { if (it < old.size) old[it] else Matrix4d() }
        }
    }

    // Entity.move runs on both the server and client threads.
    private val snapshots: ThreadLocal<Snapshot> = ThreadLocal.withInitial { Snapshot() }

    fun mayCollide(level: Level): Boolean =
        if (level is ServerLevel) level.greatChainNative.chains.isNotEmpty() else level.isClientSide && GreatChainNativeClient.hasAny()

    private fun snapshotOf(level: Level): Snapshot {
        val snapshot = snapshots.get()
        if (snapshot.gameTime != level.gameTime || snapshot.levelIdentity != System.identityHashCode(level)) snapshot.refresh(level)
        return snapshot
    }

    fun mayMeet(box: AABB, movement: Vec3, level: Level): Boolean {
        if (!mayCollide(level)) return false
        val s = snapshotOf(level)
        val cx = (box.minX + box.maxX + movement.x) * 0.5
        val cy = (box.minY + box.maxY + movement.y) * 0.5
        val cz = (box.minZ + box.maxZ + movement.z) * 0.5
        val halfExt = maxOf(box.maxX - box.minX, box.maxY - box.minY, box.maxZ - box.minZ) * 0.5
        val r = halfExt + 1.5 * Math.sqrt(movement.lengthSqr()) + CULL_MARGIN + GREAT_CHAIN_LINK.boundingRadius
        for (i in 0 until s.count) if (near(s, i, cx, cy, cz, r)) return true
        return false
    }

    fun adjustMovement(entity: Entity, movement: Vec3, box: AABB, level: Level): Vec3 {
        if (movement.lengthSqr() <= COLLISION_EPSILON || !mayCollide(level)) return movement
        val s = snapshotOf(level)
        val cx = (box.minX + box.maxX) * 0.5
        val cy = (box.minY + box.maxY) * 0.5
        val cz = (box.minZ + box.maxZ) * 0.5
        val halfExt = maxOf(box.maxX - box.minX, box.maxY - box.minY, box.maxZ - box.minZ) * 0.5
        val r = halfExt + Math.sqrt(movement.lengthSqr()) + CULL_MARGIN + GREAT_CHAIN_LINK.boundingRadius
        var adjusted = movement
        for (i in 0 until s.count) {
            if (!near(s, i, cx, cy, cz, r)) continue
            adjusted = EntityShipCollisionUtils.adjustEntityMovementForPrimitiveShapeCollision(entity, adjusted, box, greatChainLinkShape, s.toWorld[i])
        }
        return adjusted
    }

    private fun near(s: Snapshot, i: Int, cx: Double, cy: Double, cz: Double, r: Double): Boolean {
        val dx = s.x[i] - cx
        val dy = s.y[i] - cy
        val dz = s.z[i] - cz
        return dx * dx + dy * dy + dz * dz <= r * r
    }

    private const val INITIAL = 64
}
