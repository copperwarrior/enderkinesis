package org.shipwrights.enderkinesis.dimension.tendril

import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.MoverType
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.Level
import net.minecraft.world.level.entity.EntityTypeTest
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Quaterniond
import org.joml.Vector3d
import org.shipwrights.enderkinesis.dimension.YgannAbyss
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.shape.BoxBodyShapeData
import org.valkyrienskies.mod.common.util.EntityShipCollisionUtils
import java.util.function.Predicate
import kotlin.math.abs

/** The running Tendril Rise of each side. Plans are immutable; the server and client threads each write their own. */
object TendrilPlans {
    @Volatile var server: TendrilPlan? = null
    @Volatile var client: TendrilPlan? = null

    fun of(level: Level): TendrilPlan? {
        if (level.dimension() != YgannAbyss.LEVEL_KEY) return null
        return if (level.isClientSide) client else server
    }
}

/** Poses at the current and the previous game tick, for one thread. Rebuilt when the plan or the tick changes. */
@OptIn(VsBeta::class)
private class TendrilScratch {
    var plan: TendrilPlan? = null
    var tick = Long.MIN_VALUE
    var now = Array(TENDRIL_COUNT) { TendrilPose(YGANN_TENDRIL.rig.bones.size) }
        private set
    var prev = Array(TENDRIL_COUNT) { TendrilPose(YGANN_TENDRIL.rig.bones.size) }
        private set
    var shapes: Array<Array<BoxBodyShapeData>> = emptyArray()
    val toWorld = Matrix4d()
    val qInv = Quaterniond()
    val a = Vector3d()
    val b = Vector3d()
    val axis = Vector3d()
    val push = Vector3d()
    val entities = ArrayList<Entity>()

    /** Server push query filter; reads [plan], so it is made one time for each thread. */
    val pushable: Predicate<Entity> = Predicate { e ->
        val p = plan
        p != null && isPushable(e) && p.tendrils.any { it.mayReach(p, e.boundingBox, 0.0) }
    }

    /** True during a push move: the entity starts inside the bone, so the bone must not block its way out. */
    var pushing = false

    fun refresh(plan: TendrilPlan, tick: Long) {
        if (plan === this.plan && tick == this.tick) return
        val anim = YGANN_TENDRIL
        if (plan !== this.plan) {
            shapes = Array(plan.tendrils.size) { i ->
                val spec = plan.tendrils[i]
                Array(anim.rig.bones.size) { bone ->
                    BoxBodyShapeData(
                        Vector3d(
                            2.0 * anim.rig.halfExtent(spec, bone, 0),
                            2.0 * anim.rig.halfExtent(spec, bone, 1),
                            2.0 * anim.rig.halfExtent(spec, bone, 2),
                        ),
                    )
                }
            }
        }
        val nextTick = plan === this.plan && tick == this.tick + 1
        this.plan = plan
        this.tick = tick
        if (nextTick) {
            val old = prev
            prev = now
            now = old
        }
        for (i in plan.tendrils.indices) {
            anim.pose(plan.tendrils[i], plan.elapsed(tick), plan.seaY, now[i])
            if (!nextTick) anim.pose(plan.tendrils[i], plan.elapsed(tick - 1), plan.seaY, prev[i])
        }
    }
}

// Entity.move and the push step run on the server and client threads.
private val scratch: ThreadLocal<TendrilScratch> = ThreadLocal.withInitial { TendrilScratch() }

private fun TendrilSpec.mayReach(plan: TendrilPlan, box: AABB, margin: Double): Boolean {
    val r = reach + margin
    return box.maxX > x - r && box.minX < x + r && box.maxZ > z - r && box.minZ < z + r &&
        box.minY < plan.seaY + r && box.maxY > plan.seaY - height * 1.3
}

/** Blocks entity moves into the bone boxes. The push step below moves entities that a bone moves into. */
@OptIn(VsBeta::class)
object TendrilEntityCollision {

    fun mayMeet(box: AABB, movement: Vec3, level: Level): Boolean {
        val plan = TendrilPlans.of(level) ?: return false
        if (scratch.get().pushing) return false
        val margin = movement.length() + 1.0
        for (spec in plan.tendrils) if (spec.mayReach(plan, box, margin)) return true
        return false
    }

    fun adjustMovement(entity: Entity, movement: Vec3, box: AABB, level: Level): Vec3 {
        val plan = TendrilPlans.of(level) ?: return movement
        val s = scratch.get()
        s.refresh(plan, level.gameTime)
        val anim = YGANN_TENDRIL
        val reachR = movement.length() + 1.0
        var adjusted = movement
        for (i in plan.tendrils.indices) {
            val spec = plan.tendrils[i]
            if (!spec.mayReach(plan, box, reachR)) continue
            val pose = s.now[i]
            for (b in anim.rig.bones.indices) {
                val c = pose.centre[b]
                val r = halfDiagonal(anim.rig, spec, b) + reachR +
                    (box.maxX - box.minX + box.maxY - box.minY + box.maxZ - box.minZ) * 0.5
                val dx = c.x - (box.minX + box.maxX) * 0.5
                val dy = c.y - (box.minY + box.maxY) * 0.5
                val dz = c.z - (box.minZ + box.maxZ) * 0.5
                if (dx * dx + dy * dy + dz * dz > r * r) continue
                s.toWorld.translation(c).rotate(pose.rotation[b])
                adjusted = EntityShipCollisionUtils.adjustEntityMovementForPrimitiveShapeCollision(
                    entity, adjusted, box, s.shapes[i][b], s.toWorld,
                )
            }
        }
        return adjusted
    }
}

private fun halfDiagonal(rig: TendrilRig, spec: TendrilSpec, b: Int): Double {
    val x = rig.halfExtent(spec, b, 0)
    val y = rig.halfExtent(spec, b, 1)
    val z = rig.halfExtent(spec, b, 2)
    return Math.sqrt(x * x + y * y + z * z)
}

private const val MAX_PUSHED_ENTITIES = 128
private const val FOOT_PROBE = 0.25
private const val PUSH_SKIN = 0.01

/**
 * Shove and carry, from the pose: a bone that moves into an entity pushes it out along the least overlap and gives it
 * the bone surface velocity; an entity that stands on a bone moves with it. The server runs it for all entities but
 * players; each client runs it for its own player, because player motion is client-side.
 */
fun pushTendrilEntities(level: Level, localPlayer: Player?) {
    val plan = TendrilPlans.of(level) ?: return
    val s = scratch.get()
    s.refresh(plan, level.gameTime)
    s.entities.clear()
    if (level.isClientSide) {
        if (localPlayer != null && !localPlayer.isSpectator) s.entities.add(localPlayer)
    } else {
        // One query over the union, so an entity in two tendril bounds is pushed one time; the predicate keeps each bound.
        var minX = Double.MAX_VALUE
        var minY = Double.MAX_VALUE
        var minZ = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE
        var maxY = -Double.MAX_VALUE
        var maxZ = -Double.MAX_VALUE
        for (spec in plan.tendrils) {
            minX = minOf(minX, spec.x - spec.reach)
            minY = minOf(minY, plan.seaY - spec.height * 1.3)
            minZ = minOf(minZ, spec.z - spec.reach)
            maxX = maxOf(maxX, spec.x + spec.reach)
            maxY = maxOf(maxY, plan.seaY + spec.reach)
            maxZ = maxOf(maxZ, spec.z + spec.reach)
        }
        if (plan.tendrils.isNotEmpty()) {
            val bound = AABB(minX, minY, minZ, maxX, maxY, maxZ)
            level.getEntities(ENTITY_TEST, bound, s.pushable, s.entities, MAX_PUSHED_ENTITIES)
        }
    }
    for (k in s.entities.indices) pushOne(s.entities[k], plan, s)
    s.entities.clear()
}

private val ENTITY_TEST: EntityTypeTest<Entity, Entity> = EntityTypeTest.forClass(Entity::class.java)

private fun isPushable(e: Entity): Boolean =
    e.isAlive && e !is Player && !e.isSpectator && !e.noPhysics && e.type != EntityType.MARKER && !e.isPassenger

private fun pushOne(entity: Entity, plan: TendrilPlan, s: TendrilScratch) {
    val anim = YGANN_TENDRIL
    val box = entity.boundingBox
    var bestDepth = 0.0
    var bestTendril = -1
    var bestBone = -1
    var standTendril = -1
    var standBone = -1
    for (i in plan.tendrils.indices) {
        val spec = plan.tendrils[i]
        if (!spec.mayReach(plan, box, FOOT_PROBE + 1.0)) continue
        for (b in anim.rig.bones.indices) {
            val depth = overlap(anim.rig, spec, s.now[i], b, box, 0.0, s)
            if (depth > bestDepth) {
                bestDepth = depth
                bestTendril = i
                bestBone = b
                s.push.set(s.axis)
            } else if (depth <= 0.0 && standTendril < 0 && overlap(anim.rig, spec, s.now[i], b, box, FOOT_PROBE, s) > 0.0) {
                standTendril = i
                standBone = b
            }
        }
    }
    if (bestTendril >= 0) {
        val v = surfaceMotion(s.prev[bestTendril], s.now[bestTendril], bestBone, entity.x, (box.minY + box.maxY) * 0.5, entity.z, s)
        val vx = v.x
        val vy = v.y
        val vz = v.z
        val n = s.push
        val d = bestDepth + PUSH_SKIN
        pushMove(entity, n.x * d, n.y * d, n.z * d, s)
        entity.deltaMovement = Vec3(vx, vy, vz)
        entity.resetFallDistance()
        entity.hurtMarked = true
    } else if (standTendril >= 0) {
        val v = surfaceMotion(s.prev[standTendril], s.now[standTendril], standBone, entity.x, box.minY, entity.z, s)
        pushMove(entity, v.x, v.y, v.z, s)
        entity.resetFallDistance()
        entity.setOnGround(true)
    }
}

/** Through Entity.move, so blocks and VS2 ships still stop the entity. */
private fun pushMove(entity: Entity, x: Double, y: Double, z: Double, s: TendrilScratch) {
    s.pushing = true
    try {
        entity.move(MoverType.SHULKER, Vec3(x, y, z))
    } finally {
        s.pushing = false
    }
}

/**
 * Least overlap of the entity box, moved down by [footProbe], with bone [b] on the 3 bone axes and the 3 world axes.
 * Positive is overlap; [TendrilScratch.axis] then holds the unit direction that pushes the entity out.
 */
private fun overlap(rig: TendrilRig, spec: TendrilSpec, pose: TendrilPose, b: Int, box: AABB, footProbe: Double, s: TendrilScratch): Double {
    val hx = (box.maxX - box.minX) * 0.5
    val hy = (box.maxY - box.minY) * 0.5
    val hz = (box.maxZ - box.minZ) * 0.5
    val c = pose.centre[b]
    val dx = c.x - (box.minX + hx)
    val dy = c.y - (box.minY + hy - footProbe)
    val dz = c.z - (box.minZ + hz)
    val e0 = rig.halfExtent(spec, b, 0)
    val e1 = rig.halfExtent(spec, b, 1)
    val e2 = rig.halfExtent(spec, b, 2)
    val q = pose.rotation[b]
    var best = Double.MAX_VALUE
    for (k in 0 until 6) {
        val l = s.a
        when (k) {
            0 -> q.transform(l.set(1.0, 0.0, 0.0))
            1 -> q.transform(l.set(0.0, 1.0, 0.0))
            2 -> q.transform(l.set(0.0, 0.0, 1.0))
            3 -> l.set(1.0, 0.0, 0.0)
            4 -> l.set(0.0, 1.0, 0.0)
            else -> l.set(0.0, 0.0, 1.0)
        }
        q.transform(s.b.set(e0, 0.0, 0.0))
        var rBone = abs(s.b.dot(l))
        q.transform(s.b.set(0.0, e1, 0.0))
        rBone += abs(s.b.dot(l))
        q.transform(s.b.set(0.0, 0.0, e2))
        rBone += abs(s.b.dot(l))
        val rEnt = hx * abs(l.x) + hy * abs(l.y) + hz * abs(l.z)
        val dl = dx * l.x + dy * l.y + dz * l.z
        val depth = rBone + rEnt - abs(dl)
        if (depth <= 0.0) return depth
        if (depth < best) {
            best = depth
            val sign = if (dl > 0.0) -1.0 else 1.0
            s.axis.set(l).mul(sign)
        }
    }
    return best
}

/** Distance (blocks) the bone surface point at (x, y, z) moved in the last tick: the surface velocity per tick. */
private fun surfaceMotion(prev: TendrilPose, now: TendrilPose, b: Int, x: Double, y: Double, z: Double, s: TendrilScratch): Vector3d {
    val local = s.b.set(x, y, z).sub(prev.centre[b])
    prev.rotation[b].conjugate(s.qInv).transform(local)
    now.rotation[b].transform(local).add(now.centre[b])
    return local.sub(x, y, z)
}
