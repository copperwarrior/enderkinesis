package org.shipwrights.enderkinesis.body

import org.joml.Matrix3dc
import org.joml.Quaterniond
import org.joml.Vector3d
import org.joml.Vector3dc
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** A host block this far from the lump still holds it. */
const val CONCRETION_TOUCH_MARGIN = 0.05

/** Game ticks of mining that one hit can give; the first hit gets the full amount. */
const val CONCRETION_MAX_HIT_TICKS = 5

/** What a dimension jump does to one concretion record. */
enum class ConcretionJumpFate { STAYS, CARRIED, CARRIED_FREE, LEFT_BEHIND }

/** [hosted] is true for a lump in ship stone; [hostGoes] then tells if that ship jumps too. */
fun concretionJumpFate(bodyGoes: Boolean, hosted: Boolean, hostGoes: Boolean): ConcretionJumpFate = when {
    bodyGoes && (!hosted || hostGoes) -> ConcretionJumpFate.CARRIED
    bodyGoes -> ConcretionJumpFate.CARRIED_FREE
    hosted && hostGoes -> ConcretionJumpFate.LEFT_BEHIND
    else -> ConcretionJumpFate.STAYS
}

fun interface CellProbe {
    fun test(x: Int, y: Int, z: Int): Boolean
}

/** Host cells that touch the lump. Zero means the lump is free. [rotation] is the lump's turn in the frame of the centre. */
fun countTouchingHosts(cx: Double, cy: Double, cz: Double, rotation: Matrix3dc, host: CellProbe): Int =
    countCellsTouching(cx, cy, cz, rotation, CONCRETION_TOUCH_MARGIN, host)

/** [countTouchingHosts] > 0, but stops at the first host cell. */
fun touchesHost(cx: Double, cy: Double, cz: Double, rotation: Matrix3dc, host: CellProbe): Boolean =
    anyCellTouching(cx, cy, cz, rotation, CONCRETION_TOUCH_MARGIN, host)

/** True when every cell that the lump overlaps is a host, so worldgen hides it fully. */
fun isEnclosed(cx: Double, cy: Double, cz: Double, rotation: Matrix3dc, host: CellProbe): Boolean =
    !anyCellTouching(cx, cy, cz, rotation, 0.0) { x, y, z -> !host.test(x, y, z) }

/** The lump goes with the moved host cells when they hold it at least as much as the cells that stay. */
fun followsMovedHost(movedTouching: Int, stayingHosts: Int): Boolean =
    movedTouching > 0 && movedTouching >= stayingHosts

/** Block-break progress that one hit gives: the per-tick progress for the ticks since the last hit, capped. */
fun miningCredit(perTickProgress: Float, ticksSinceLastHit: Long): Float =
    perTickProgress * ticksSinceLastHit.coerceIn(1L, CONCRETION_MAX_HIT_TICKS.toLong()).toFloat()

/** Fastest speed (m/s) that an entity can push a free lump to: about a sprint. */
const val CONCRETION_MAX_PUSH_SPEED = 5.6

/** Downward speed (m/s) up to which a blocked fall counts as the gravity settle of a standing entity: 0.08 b/t^2 is 1.6 m/s. */
const val CONCRETION_SETTLE_SPEED = 2.0

/**
 * Impulse (N s) of an entity of [entityMass] that walks into the lump of [bodyMass] along the blocked direction:
 * the momentum of a plastic hit at the entity's approach speed (capped), so a light entity barely moves a heavy lump.
 * [blocked] is the part of the move that the lump stopped; the velocities are in m/s. A slow downward move is the
 * gravity settle of an entity that stands on the lump, so it does not push.
 */
fun entityPushImpulse(
    blocked: Vector3dc, entityVelocity: Vector3dc, bodyVelocity: Vector3dc, entityMass: Double, bodyMass: Double, dest: Vector3d,
): Vector3d {
    val settling = blocked.y() < 0.0 && entityVelocity.y() > -CONCRETION_SETTLE_SPEED
    val by = if (settling) 0.0 else blocked.y()
    val vy = if (settling) 0.0 else entityVelocity.y()
    val length = sqrt(blocked.x() * blocked.x() + by * by + blocked.z() * blocked.z())
    if (length < PUSH_EPSILON || entityMass <= 0.0 || bodyMass <= 0.0) return dest.zero()
    dest.set(blocked.x() / length, by / length, blocked.z() / length)
    val approach = dest.x * entityVelocity.x() + dest.y * vy + dest.z * entityVelocity.z()
    val target = min(approach, CONCRETION_MAX_PUSH_SPEED)
    val change = target - dest.dot(bodyVelocity)
    if (change <= 0.0) return dest.zero()
    return dest.mul(reducedMass(entityMass, bodyMass) * change)
}

/** The mass that a plastic hit between the two moves; the entity's own mass when the body is infinitely heavy. */
fun reducedMass(a: Double, b: Double): Double = a / (1.0 + a / b)

private const val PUSH_EPSILON = 1.0e-9

/** Uniform random rotation from three uniform samples in [0, 1) (Shoemake). */
fun uniformRotation(u1: Double, u2: Double, u3: Double, dest: Quaterniond): Quaterniond {
    val a = sqrt(1.0 - u1)
    val b = sqrt(u1)
    return dest.set(a * sin(2.0 * PI * u2), a * cos(2.0 * PI * u2), b * sin(2.0 * PI * u3), b * cos(2.0 * PI * u3))
}

/** A fragment concretion rests in any solid block: not air, not fluid, and with a collision shape. */
fun isSolidHost(isAir: Boolean, holdsFluid: Boolean, hasCollision: Boolean): Boolean = !isAir && !holdsFluid && hasCollision

/** Share of a free lump's momentum that its resistance takes away in one physics step. Under 1, so it never overshoots. */
const val CONCRETION_RESIST_PER_STEP = 0.025

/**
 * The resistance of a free lump against [momentum] (N s, or N m s for a turn): it takes [CONCRETION_RESIST_PER_STEP]
 * of it away in one step of [step] seconds, but never more than [cap] (N, or N m).
 */
fun concretionResistance(momentum: Vector3dc, step: Double, cap: Double, dest: Vector3d): Vector3d {
    require(step > 0.0 && cap >= 0.0) { "step $step, cap $cap" }
    dest.set(momentum).mul(-CONCRETION_RESIST_PER_STEP / step)
    val length = dest.length()
    if (length > cap) dest.mul(cap / length)
    return dest
}
