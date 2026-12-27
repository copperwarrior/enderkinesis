package org.shipwrights.enderkinesis.body

import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Vector3d
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sqrt
import kotlin.math.tanh

private const val PX = 1.0 / 16.0

/** A rigid pose: centre, and turn with the link body axes as columns. */
internal class LinkPose(val centre: Vector3d = Vector3d(), val turn: Matrix3d = Matrix3d()) {
    fun set(other: LinkPose): LinkPose {
        centre.set(other.centre)
        turn.set(other.turn)
        return this
    }

    /** This pose becomes [first], then [then] in the frame of [first]. [then] must not be this pose. */
    fun setThen(first: LinkPose, then: LinkPose, scratch: Vector3d): LinkPose {
        first.turn.transform(then.centre, scratch)
        centre.set(first.centre).add(scratch)
        turn.set(first.turn).mul(then.turn)
        return this
    }
}

/**
 * One interlock as four numbers: a bend about the thin axis and one about the bar axis of the link before, a roll off
 * the quarter turn, and the gap between the two crossed bars. Bend and roll share one budget: bend / [MAX_BEND] plus
 * roll / [MAX_ROLL] stays under 1. Inside it two neighbours are always threaded and clear, and links two apart are
 * clear; GreatChainPlanTest samples the limits.
 */
internal object GreatChainInterlock {
    const val PARAMS = 4
    val MAX_BEND = Math.toRadians(25.0)
    val MAX_ROLL = Math.toRadians(32.0)
    const val MIN_GAP = 4.5 * PX
    const val MAX_GAP = 6.0 * PX

    /** The interlock numbers for any free numbers [u] at [at]: the solver works free, and the limits always hold. */
    fun limited(u: DoubleArray, at: Int, out: DoubleArray) {
        val a = u[at]
        val b = u[at + 1]
        val r = u[at + 2]
        val total = hypot(a, b) + abs(r)
        val s = if (total > 1.0e-12) tanh(total) / total else 1.0
        out[0] = a * s * MAX_BEND
        out[1] = b * s * MAX_BEND
        out[2] = r * s * MAX_ROLL
        out[3] = (MIN_GAP + MAX_GAP) / 2.0 + (MAX_GAP - MIN_GAP) / 2.0 * tanh(u[at + 3])
    }

    /** The next link's pose in the frame of the link before. Its near bar sits [gap] back from the far bar there. */
    fun local(bendThin: Double, bendBar: Double, roll: Double, gap: Double, out: LinkPose, dir: Vector3d) {
        val b2c = GreatChainLinkMeasure.barToCentre
        out.turn.rotationX(bendThin).rotateZ(bendBar).rotateY(PI / 2.0 + roll)
        out.turn.getColumn(1, dir)
        // The bisector of the two long axes: the crossed bars stay square to it at any bend.
        val bx = dir.x
        val by = dir.y + 1.0
        val bz = dir.z
        val bl = sqrt(bx * bx + by * by + bz * bz)
        out.centre.set(-gap * bx / bl, b2c - gap * by / bl, -gap * bz / bl).fma(b2c, dir)
    }
}

/**
 * Solves the poses of [links] interlocked links from [start] to [goal] by damped least squares on the interlock
 * numbers. The staples count as links: [start] has its far bar on staple A's top bar, and [goal] has its near bar on
 * staple B's top bar, so every link, end links too, sits inside the interlock limits.
 */
internal class ChainLaySolver(private val start: LinkPose, goal: LinkPose, private val links: Int) {
    private val joints = links + 1
    private val size = joints * GreatChainInterlock.PARAMS
    private val u = DoubleArray(size)
    private val trial = DoubleArray(size)
    private val numbers = DoubleArray(GreatChainInterlock.PARAMS)
    private val locals = Array(joints) { LinkPose() }
    private val prefix = Array(joints + 1) { LinkPose() }
    private val suffix = Array(joints + 1) { LinkPose() }
    private val goal = LinkPose().set(goal)
    // A link turned 180° about its long axis has the same boxes.
    private val goalFlipped = LinkPose().set(goal).also { it.turn.rotateY(PI) }
    private val target = LinkPose()
    private val targetFlipped = LinkPose()
    private val bent = LinkPose()
    private val tail = LinkPose()
    private val end = LinkPose()
    private val v = Vector3d()
    private val w = Vector3d()
    private val rel = Matrix3d()
    private val q = Quaterniond()
    private val error = DoubleArray(ERRORS)
    private val trialError = DoubleArray(ERRORS)
    private val stepError = DoubleArray(ERRORS)
    private val jacobian = Array(size) { DoubleArray(ERRORS) }
    private val gram = Array(ERRORS) { DoubleArray(ERRORS) }
    private val normal = Array(ERRORS) { DoubleArray(ERRORS + 1) }
    private val y = DoubleArray(ERRORS)

    /**
     * Link poses when a solve closes on the goal, else null. Allocates the result only. The first seed is a straight
     * chain; the others curl it evenly about one axis by the turn from staple A's way out to staple B's way in.
     */
    fun solve(): List<LinkPose>? {
        val startDir = start.turn.getColumn(1, Vector3d())
        val goalDir = goal.turn.getColumn(1, Vector3d())
        val turn = acos(startDir.dot(goalDir).coerceIn(-1.0, 1.0))
        val span = Vector3d(goal.centre).sub(start.centre)
        val axes = arrayOf(
            Vector3d(startDir).cross(goalDir), Vector3d(startDir).cross(span),
            start.turn.getColumn(0, Vector3d()), start.turn.getColumn(0, Vector3d()).negate(),
            start.turn.getColumn(2, Vector3d()), start.turn.getColumn(2, Vector3d()).negate(),
        )
        if (close()) return poses()
        if (turn < MIN_CURL) return null
        for (axis in axes) {
            if (axis.lengthSquared() < 1.0e-12) continue
            seedCurl(axis.normalize(), turn)
            if (close()) return poses()
        }
        return null
    }

    private fun poses(): List<LinkPose> {
        locate(u)
        return List(links) { LinkPose().set(prefix[it + 1]) }
    }

    /** Sets the free numbers so that each joint bends the same part of [turn] about world [axis]. */
    private fun seedCurl(axis: Vector3d, turn: Double) {
        val part = min(turn / joints / GreatChainInterlock.MAX_BEND, SEED_BEND_PART)
        val free = 0.5 * ln((1.0 + part) / (1.0 - part))
        prefix[0].set(start)
        for (j in 0 until joints) {
            val at = j * GreatChainInterlock.PARAMS
            prefix[j].turn.transformTranspose(axis, v)
            val across = hypot(v.x, v.z)
            u[at] = if (across > 1.0e-9) free * v.x / across else 0.0
            u[at + 1] = if (across > 1.0e-9) free * v.z / across else 0.0
            u[at + 2] = 0.0
            u[at + 3] = 0.0
            localOf(u, j, locals[j])
            prefix[j + 1].setThen(prefix[j], locals[j], w)
        }
    }

    /** Moves the goal in from where the seeded chain ends, so the solve never has to jump to a far pose. */
    private fun close(): Boolean {
        locate(u)
        val first = LinkPose().set(prefix[joints])
        val near = if (rotationGap(first.turn, goal.turn) <= rotationGap(first.turn, goalFlipped.turn)) goal else goalFlipped
        val whole = Vector3d()
        rotationVector(near.turn, first.turn, whole)
        val angle = whole.length()
        for (step in 1..CONTINUATION_STEPS) {
            val f = step.toDouble() / CONTINUATION_STEPS
            target.centre.set(near.centre).sub(first.centre).mul(f).add(first.centre)
            if (angle > 1.0e-12) target.turn.rotation(angle * f, w.set(whole).div(angle)).mul(first.turn) else target.turn.set(first.turn)
            targetFlipped.set(target).turn.rotateY(PI)
            val last = step == CONTINUATION_STEPS
            val closed = levenbergMarquardt(if (last) FINAL_ITERATIONS else STEP_ITERATIONS, if (last) CLOSE else STEP_CLOSE)
            // A chain that falls behind the moving goal is caught on a fold; a later step does not free it.
            if (last || norm(error) > STEP_GIVE_UP) return closed
        }
        return false
    }

    @Suppress("ReturnCount") // An accepted step, a stuck solve and a close are three different ends.
    private fun levenbergMarquardt(iterations: Int, close: Double): Boolean {
        endError(u, error)
        var lambda = START_LAMBDA
        repeat(iterations) {
            if (norm(error) < close) return true
            fillJacobian()
            fillGram()
            var accepted = false
            for (attempt in 0 until LAMBDA_TRIES) {
                dampedStep(lambda)
                endError(trial, trialError)
                if (norm(trialError) < norm(error)) {
                    trial.copyInto(u)
                    trialError.copyInto(error)
                    lambda = maxOf(MIN_LAMBDA, lambda * LAMBDA_DOWN)
                    accepted = true
                    break
                }
                lambda *= LAMBDA_UP
            }
            if (!accepted) return false
        }
        return norm(error) < close
    }

    /** Fills prefix and suffix poses for free numbers [free]; prefix[joints] is the end pose. */
    private fun locate(free: DoubleArray) {
        prefix[0].set(start)
        for (j in 0 until joints) {
            localOf(free, j, locals[j])
            prefix[j + 1].setThen(prefix[j], locals[j], v)
        }
        suffix[joints].centre.zero()
        suffix[joints].turn.identity()
        for (j in joints - 1 downTo 0) suffix[j].setThen(locals[j], suffix[j + 1], v)
    }

    private fun localOf(free: DoubleArray, joint: Int, out: LinkPose) {
        GreatChainInterlock.limited(free, joint * GreatChainInterlock.PARAMS, numbers)
        GreatChainInterlock.local(numbers[0], numbers[1], numbers[2], numbers[3], out, w)
    }

    private fun endError(free: DoubleArray, out: DoubleArray) {
        locate(free)
        poseError(prefix[joints], out)
    }

    /** Each free number moves only its own joint, so the end is prefix, the moved joint, then the fixed suffix. */
    private fun fillJacobian() {
        for (k in 0 until size) {
            val joint = k / GreatChainInterlock.PARAMS
            val keep = u[k]
            u[k] = keep + JACOBIAN_STEP
            localOf(u, joint, bent)
            u[k] = keep
            tail.setThen(bent, suffix[joint + 1], v)
            end.setThen(prefix[joint], tail, v)
            poseError(end, stepError)
            for (i in 0 until ERRORS) jacobian[k][i] = (error[i] - stepError[i]) / JACOBIAN_STEP
        }
    }

    private fun fillGram() {
        for (i in 0 until ERRORS) {
            for (j in i until ERRORS) {
                var s = 0.0
                for (k in 0 until size) s += jacobian[k][i] * jacobian[k][j]
                gram[i][j] = s
                gram[j][i] = s
            }
        }
    }

    /** trial = u + Jᵀ (J Jᵀ + λI)⁻¹ e, for the error model e(u + d) = e - J d. */
    private fun dampedStep(lambda: Double) {
        for (i in 0 until ERRORS) {
            for (j in 0 until ERRORS) normal[i][j] = gram[i][j] + if (i == j) lambda else 0.0
            normal[i][ERRORS] = error[i]
        }
        solveNormal()
        for (k in 0 until size) {
            var d = 0.0
            for (i in 0 until ERRORS) d += jacobian[k][i] * y[i]
            trial[k] = u[k] + d
        }
    }

    /** Gaussian elimination with partial pivots on the 6 × 7 system in [normal]; the result goes to [y]. */
    private fun solveNormal() {
        for (col in 0 until ERRORS) {
            var pivot = col
            for (r in col + 1 until ERRORS) if (abs(normal[r][col]) > abs(normal[pivot][col])) pivot = r
            val swap = normal[col]
            normal[col] = normal[pivot]
            normal[pivot] = swap
            for (r in col + 1 until ERRORS) {
                val f = normal[r][col] / normal[col][col]
                for (c in col..ERRORS) normal[r][c] -= f * normal[col][c]
            }
        }
        for (i in ERRORS - 1 downTo 0) {
            var s = normal[i][ERRORS]
            for (c in i + 1 until ERRORS) s -= normal[i][c] * y[c]
            y[i] = s / normal[i][i]
        }
    }

    /** Position error, then turn error as a rotation vector times [TURN_WEIGHT], to the nearer of the two targets. */
    private fun poseError(pose: LinkPose, out: DoubleArray) {
        // trace(a·bᵀ) = 1 + 2 cos(angle), so the larger Frobenius dot is the smaller rotationGap, without two quaternions.
        val flipped = frobeniusDot(pose.turn, targetFlipped.turn) > frobeniusDot(pose.turn, target.turn)
        val goalPose = if (flipped) targetFlipped else target
        rotationVector(goalPose.turn, pose.turn, w)
        out[0] = goalPose.centre.x - pose.centre.x
        out[1] = goalPose.centre.y - pose.centre.y
        out[2] = goalPose.centre.z - pose.centre.z
        out[3] = w.x * TURN_WEIGHT
        out[4] = w.y * TURN_WEIGHT
        out[5] = w.z * TURN_WEIGHT
    }

    /** The rotation vector of [to] · [from]ᵀ: the world turn that takes [from] to [to]. */
    private fun rotationVector(to: Matrix3d, from: Matrix3d, out: Vector3d) {
        to.mul(rel.set(from).transpose(), rel)
        q.setFromNormalized(rel)
        if (q.w < 0.0) q.set(-q.x, -q.y, -q.z, -q.w)
        val s = sqrt(q.x * q.x + q.y * q.y + q.z * q.z)
        val scale = if (s > 1.0e-12) 2.0 * atan2(s, q.w) / s else 2.0
        out.set(q.x * scale, q.y * scale, q.z * scale)
    }

    /** 1 - cos of half the turn angle between [a] and [b]; only for ordering. */
    private fun rotationGap(a: Matrix3d, b: Matrix3d): Double {
        a.mul(rel.set(b).transpose(), rel)
        q.setFromNormalized(rel)
        return 1.0 - abs(q.w)
    }

    private fun frobeniusDot(a: Matrix3d, b: Matrix3d): Double =
        a.m00 * b.m00 + a.m01 * b.m01 + a.m02 * b.m02 +
            a.m10 * b.m10 + a.m11 * b.m11 + a.m12 * b.m12 +
            a.m20 * b.m20 + a.m21 * b.m21 + a.m22 * b.m22

    private fun norm(e: DoubleArray): Double {
        var s = 0.0
        for (x in e) s += x * x
        return sqrt(s)
    }

    private companion object {
        const val ERRORS = 6
        /** Blocks of error for each radian of turn error. */
        const val TURN_WEIGHT = 10.0 * PX
        const val CONTINUATION_STEPS = 24
        /** Below this turn a curled seed is the straight seed again. */
        const val MIN_CURL = 1.0e-3
        /** A seed bends at most this part of the bend budget, so the solve has room both ways. */
        const val SEED_BEND_PART = 0.9
        const val STEP_ITERATIONS = 8
        const val FINAL_ITERATIONS = 60
        const val STEP_CLOSE = 0.5 * PX
        const val STEP_GIVE_UP = 4.0 * PX
        const val CLOSE = 0.02 * PX
        const val JACOBIAN_STEP = 1.0e-5
        const val START_LAMBDA = 1.0e-2 * PX * PX
        const val MIN_LAMBDA = 1.0e-6 * PX * PX
        const val LAMBDA_DOWN = 0.3
        const val LAMBDA_UP = 4.0
        const val LAMBDA_TRIES = 12
    }
}

/**
 * Staple [s] as a link of the chain: its top bar is the far bar of a link along [s].out at the start, or the near bar
 * of a link along -[s].out at the goal. The bars of a link and of the staple loop have the same section.
 */
internal fun stapleAsLink(s: StapleFrame, goal: Boolean): LinkPose {
    val along = Vector3d(s.out).let { if (goal) it.negate() else it }
    val thin = Vector3d(along).cross(s.across)
    val pose = LinkPose()
    pose.turn.set(thin, along, Vector3d(s.across))
    // Both ways the centre is a bar-to-centre length from the top bar, toward the plate.
    pose.centre.set(s.hook).fma(GreatChainStapleMeasure.topBarOut - GreatChainLinkMeasure.barToCentre, s.out)
    return pose
}
