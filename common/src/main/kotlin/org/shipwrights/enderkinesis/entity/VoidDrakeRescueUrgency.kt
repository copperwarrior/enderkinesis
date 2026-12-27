package org.shipwrights.enderkinesis.entity

import net.minecraft.tags.FluidTags
import net.minecraft.world.effect.MobEffects
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.ClipContext
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.dimension.killPlaneY
import org.shipwrights.enderkinesis.util.TICKS_PER_SECOND
import org.shipwrights.enderkinesis.util.pointVelocity
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.ships.ShipPhysicalPiece
import org.valkyrienskies.mod.common.allShips
import org.valkyrienskies.mod.common.getShipManagingPos

/** Ticks until a body that falls at [vy] (blocks a tick, down is negative) drops [drop] blocks, by vanilla gravity; [cap] at most. */
internal fun ticksToDrop(drop: Double, vy: Double, cap: Int): Int {
    require(cap >= 0) { "cap $cap" }
    if (drop <= 0.0) return 0
    var v = vy
    var fallen = 0.0
    for (t in 1..cap) {
        fallen -= v
        v = (v - FALL_GRAVITY) * FALL_DRAG
        if (fallen >= drop) return t
    }
    return cap
}

/** The fall speed (blocks a tick, down is negative) of a body that falls at [vy] when it has dropped [drop] blocks; [cap] ticks at most. */
internal fun impactVelocity(drop: Double, vy: Double, cap: Int): Double {
    require(cap >= 0) { "cap $cap" }
    var v = vy
    var fallen = 0.0
    repeat(cap) {
        if (fallen - v >= drop) return v
        fallen -= v
        v = (v - FALL_GRAVITY) * FALL_DRAG
    }
    return v
}

/**
 * The height a body falls from rest to land at [speed] blocks a tick, as VS2's ShipCollisionDamage.fallFor converts
 * a closing speed against a deck into the fall distance that hurts.
 */
internal fun fallForSpeed(speed: Double): Double {
    var fallen = 0.0
    var velocity = 0.0
    var steps = 0
    while (velocity < speed && steps++ < MAX_PREDICT) {
        val next = (velocity + FALL_GRAVITY) * FALL_DRAG
        if (next - velocity < TERMINAL_STEP) break
        if (next >= speed) return fallen + velocity * (speed - velocity) / (next - velocity)
        fallen += velocity
        velocity = next
    }
    // Past vanilla's terminal speed, as a fall without drag.
    return if (velocity >= speed) fallen else fallen + (speed * speed - velocity * velocity) / (2.0 * FALL_GRAVITY)
}

/** Vanilla fall damage for a fall of [blocks], with no jump boost, enchantment or soft block. */
internal fun fallDamage(blocks: Double): Double = Math.max(0.0, Math.ceil(blocks - SAFE_FALL))

/**
 * Urgency from the owner's drop left to the floor alone: 0 at [FLOOR_FAR] blocks or more, 1 at [FLOOR_NEAR] or less, a
 * smoothstep between, so the accel grows without steps as the floor comes near.
 */
internal fun floorUrgency(drop: Double): Double {
    val t = ((FLOOR_FAR - drop) / (FLOOR_FAR - FLOOR_NEAR)).coerceIn(0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)
}

/**
 * Sets [out] to the velocity a pursuer steers for to reach a target [rel] away that moves at [ownerVelocity]: the target's
 * velocity at the predicted meeting (gravity counted, so it leads the fall), plus the closing speed from which it can
 * still brake to the target's speed over the gap at [accel]. A linear gain would close an exponential tail instead.
 */
internal fun pursuitVelocity(rel: Vector3dc, ownerVelocity: Vector3dc, accel: Double, maxSpeed: Double, out: Vector3d): Vector3d {
    require(accel > 0.0 && maxSpeed > 0.0) { "accel $accel, max $maxSpeed" }
    val dist = rel.length()
    val close = Math.min(maxSpeed, Math.sqrt(2.0 * accel * dist))
    val lead = if (close > MIN_CLOSE) Math.min(MAX_LEAD, Math.ceil(dist / close).toInt()) else 0
    var vy = ownerVelocity.y()
    repeat(lead) { vy = (vy - FALL_GRAVITY) * FALL_DRAG }
    val drag = Math.pow(AIR_DRAG, lead.toDouble())
    out.set(ownerVelocity.x() * drag, vy, ownerVelocity.z() * drag)
    if (dist > MIN_CLOSE) out.add(rel.x() / dist * close, rel.y() / dist * close, rel.z() / dist * close)
    return out
}

/**
 * Turning freedom near the target: 0 at [PROXIMITY_FAR] blocks or more, 1 at [PROXIMITY_NEAR] or less, a smoothstep
 * between. At 1 the turn limit is [PROXIMITY_TURN] (none) and the accel [PROXIMITY_ACCEL_SCALE] times.
 */
internal fun proximityFreedom(gap: Double): Double {
    val t = ((PROXIMITY_FAR - gap) / (PROXIMITY_FAR - PROXIMITY_NEAR)).coerceIn(0.0, 1.0)
    return t * t * (3.0 - 2.0 * t)
}

/** The least distance from the origin of a point that starts at r and moves by w over one tick. */
@Suppress("LongParameterList") // Two vectors as plain numbers, so the hot path allocates nothing.
internal fun closestApproach(rx: Double, ry: Double, rz: Double, wx: Double, wy: Double, wz: Double): Double {
    val ww = wx * wx + wy * wy + wz * wz
    val s = if (ww < MIN_CLOSE) 0.0 else (-(rx * wx + ry * wy + rz * wz) / ww).coerceIn(0.0, 1.0)
    val x = rx + s * wx
    val y = ry + s * wy
    val z = rz + s * wz
    return Math.sqrt(x * x + y * y + z * z)
}

/** Where a falling player lands: the first collider or fluid below (ship decks too), else the kill plane. */
internal class FallImpact {
    var y = 0.0
        private set
    /** Landing in water does no fall damage. */
    var water = false
        private set
    private var killY = 0.0
    private var onDeck = false
    /** The deck's world vertical speed at the impact point, blocks a tick. */
    private var deckVy = 0.0
    private val point = Vector3d()
    private val scratch = Vector3d()
    private val pieceWorldToShipWorld = Matrix4d()

    fun probe(o: Player): FallImpact {
        val level = o.level()
        killY = killPlaneY(level.minBuildHeight)
        val from = o.position().add(0.0, IMPACT_CLIP_LIFT, 0.0)
        val hit = level.clip(ClipContext(from, Vec3(from.x, killY, from.z), ClipContext.Block.COLLIDER, ClipContext.Fluid.ANY, o))
        onDeck = false
        if (hit.type == HitResult.Type.MISS) {
            y = killY
            water = false
        } else {
            y = hit.location.y
            water = level.getFluidState(hit.blockPos).`is`(FluidTags.WATER)
            // VS2 clip: blockPos is in the shipyard, location in the world.
            level.getShipManagingPos(hit.blockPos)?.let { ship ->
                point.set(hit.location.x, hit.location.y, hit.location.z)
                val piece = nearestPiece(level.allShips.getSplitPieces(ship.id), hit.blockPos.x + 0.5, hit.blockPos.y + 1.0, hit.blockPos.z + 0.5, o)
                deckVy = hullVelocity(ship, piece).y / TICKS_PER_SECOND
                onDeck = true
            }
        }
        return this
    }

    // As VS2 ShipCollisionDamage.land: the split piece whose copy of the block top is nearest the entity.
    @Suppress("LongParameterList") // A block point as plain numbers, so the probe allocates nothing.
    private fun nearestPiece(pieces: List<ShipPhysicalPiece>, x: Double, y: Double, z: Double, o: Player): ShipPhysicalPiece? {
        var best: ShipPhysicalPiece? = null
        var bestSq = Double.MAX_VALUE
        for (piece in pieces) {
            val d = piece.shipToWorld.transformPosition(scratch.set(x, y, z)).distanceSquared(o.x, o.y, o.z)
            if (d < bestSq) {
                bestSq = d
                best = piece
            }
        }
        return best
    }

    // As VS2 EntityDragger.hullVelocity (internal there): a piece moves as the ship does, turned as the piece is from it.
    private fun hullVelocity(ship: Ship, piece: ShipPhysicalPiece?): Vector3d {
        if (piece == null) return ship.pointVelocity(point, scratch)
        pieceWorldToShipWorld.set(ship.shipToWorld).mul(piece.worldToShip)
        pieceWorldToShipWorld.transformPosition(point)
        ship.pointVelocity(point, scratch)
        return pieceWorldToShipWorld.invert().transformDirection(scratch)
    }

    val intoVoid: Boolean get() = y <= killY

    /**
     * Whether [o], falling at [vy] blocks a tick, dies on landing; errs towards a rescue, as soft blocks and Feather
     * Falling are not counted, and a deck landing takes the harder of the still-ground fall and VS2's closing-speed fall.
     */
    fun deadly(o: Player, vy: Double): Boolean {
        if (water) return false
        // The void kills creative players too; only a ground landing goes by fall damage.
        if (intoVoid) return true
        if (o.abilities.invulnerable || o.hasEffect(MobEffects.SLOW_FALLING)) return false
        val drop = o.y - y
        var fall = o.fallDistance + drop
        if (onDeck) fall = Math.max(fall, fallForSpeed(deckVy - impactVelocity(drop, vy, MAX_PREDICT)))
        return fallDamage(fall) >= o.health + o.absorptionAmount
    }
}

/**
 * Picks how urgent a rescue is: the least urgency in [0, 1] at which a straight kinematic estimate (react, then speed up
 * at the accel to the top speed, then match the owner's speed) catches the owner [IMPACT_MARGIN] ticks before impact.
 * Urgency 0 is the base profile; 1 cuts the react to 0 and scales accel, top speed, turn and gains by their maxima.
 */
internal class RescueUrgency(private val baseReact: Int, private val baseAccel: Double, private val baseMaxSpeed: Double) {
    init {
        require(baseReact >= 0 && baseAccel > 0.0 && baseMaxSpeed > 0.0) { "react $baseReact, accel $baseAccel, max $baseMaxSpeed" }
    }

    /** The owner's chase point less the drake's position. */
    val gap = Vector3d()
    val ownerVelocity = Vector3d()
    /** The drake's speed towards the chase point now; 0 or more. */
    var closing = 0.0
    /** Goal ticks done. */
    var elapsed = 0
    var impactTicks = Int.MAX_VALUE

    fun reactTicks(u: Double): Int = Math.round(baseReact * (1.0 - u)).toInt()
    fun accel(u: Double): Double = baseAccel * lerp(u, ACCEL_SCALE)
    fun maxSpeed(u: Double): Double = baseMaxSpeed * lerp(u, SPEED_SCALE)
    fun turnScale(u: Double): Double = lerp(u, TURN_SCALE)
    fun gainScale(u: Double): Double = lerp(u, GAIN_SCALE)

    /** The least urgency that catches in time, or 1 when none does (then it catches as early as it can). */
    fun choose(): Double {
        if (impactTicks == Int.MAX_VALUE) return 0.0
        for (i in 0..URGENCY_STEPS) {
            val u = i.toDouble() / URGENCY_STEPS
            if (catchTicks(u) <= impactTicks - IMPACT_MARGIN) return u
        }
        return 1.0
    }

    /** Estimated goal ticks from now to the catch at urgency [u]; [Int.MAX_VALUE] when it is not before the impact. */
    fun catchTicks(u: Double): Int {
        val reactLeft = Math.max(0, reactTicks(u) - elapsed)
        val a = accel(u)
        val top = maxSpeed(u)
        var vx = ownerVelocity.x
        var vy = ownerVelocity.y
        var vz = ownerVelocity.z
        var px = gap.x
        var py = gap.y
        var pz = gap.z
        var speed = if (reactLeft > 0) 0.0 else closing
        var reach = 0.0
        for (t in 1..impactTicks.coerceAtMost(MAX_PREDICT)) {
            px += vx
            py += vy
            pz += vz
            vx *= AIR_DRAG
            vz *= AIR_DRAG
            vy = (vy - FALL_GRAVITY) * FALL_DRAG
            if (t > reactLeft) {
                speed = Math.min(top, speed + a)
                reach += speed
            }
            if (reach * reach >= px * px + py * py + pz * pz) {
                val ownerSpeed = Math.sqrt(vx * vx + vy * vy + vz * vz)
                return t + Math.ceil(Math.abs(speed - ownerSpeed) / a).toInt() + SEAT_TICKS
            }
        }
        return Int.MAX_VALUE
    }

    private fun lerp(u: Double, scale: Double): Double = 1.0 + u * (scale - 1.0)
}

private const val FALL_GRAVITY = 0.08
private const val FALL_DRAG = 0.98
private const val AIR_DRAG = 0.91
private const val SAFE_FALL = 3.0
private const val IMPACT_CLIP_LIFT = 0.5
internal const val ACCEL_SCALE = 3.0
internal const val SPEED_SCALE = 2.0
internal const val TURN_SCALE = 6.0
internal const val GAIN_SCALE = 2.0
internal const val URGENCY_STEPS = 10
/** Ticks the catch must come before the impact. */
internal const val IMPACT_MARGIN = 2
/** Ticks from matched speed to the seat. */
internal const val SEAT_TICKS = 3
private const val MAX_PREDICT = 400
internal const val FLOOR_FAR = 112.0
/** A deadly drop of 22 blocks or more is common; any drop this short gets full urgency, so no react hover. */
internal const val FLOOR_NEAR = 48.0
private const val MAX_LEAD = 40
internal const val PROXIMITY_FAR = 8.0
internal const val PROXIMITY_NEAR = 2.5
internal const val PROXIMITY_TURN = Math.PI
internal const val PROXIMITY_ACCEL_SCALE = 3.0
private const val MIN_CLOSE = 1.0e-3
private const val TERMINAL_STEP = 1.0e-4
