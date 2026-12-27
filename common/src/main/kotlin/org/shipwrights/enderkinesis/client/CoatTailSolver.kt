package org.shipwrights.enderkinesis.client

import org.joml.Matrix4f
import org.joml.Quaternionf
import org.joml.Vector3d
import org.joml.Vector3f
import org.shipwrights.enderkinesis.client.model.TightRobeArmorModel.TAIL_HINGE_Y
import org.shipwrights.enderkinesis.client.model.TightRobeArmorModel.TAIL_HINGE_Z
import org.shipwrights.enderkinesis.client.model.TightRobeArmorModel.TAIL_LENGTH
import org.shipwrights.enderkinesis.client.model.TightRobeArmorModel.TAIL_TILT
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * What the coat tail needs of its wearer in one render frame. The axes and [origin] are those of the
 * frame that the air is at rest in: the world, or the ship that carries the wearer. The matrices go from
 * model pixels to blocks, relative to [origin].
 */
internal class CoatTailInput {
    /** Changes when the frame changes: a ship id, or [WORLD]. */
    var frameId = WORLD
    val origin = Vector3d()
    val frameToWorld = Quaternionf()
    val body = CoatTailBody()

    /** Blocks per second. */
    val air = Vector3f()

    /** Unit vector. It leans back by the baked tilt, so the tail is at rest where the artist put it. */
    val gravity = Vector3f()

    /** The tail does not go below this model Y, in pixels. */
    var floorY = NO_FLOOR
    var seconds = 0.0

    companion object {
        const val WORLD = -1L
        const val NO_FLOOR = Float.MAX_VALUE
    }
}

internal class CoatTailBody {
    val model = Matrix4f()
    val body = Matrix4f()
    val leftLeg = Matrix4f()
    val rightLeg = Matrix4f()

    fun set(o: CoatTailBody) {
        model.set(o.model)
        body.set(o.body)
        leftLeg.set(o.leftLeg)
        rightLeg.set(o.rightLeg)
    }

    fun lerp(from: CoatTailBody, to: CoatTailBody, t: Float) {
        from.model.lerp(to.model, t, model)
        from.body.lerp(to.body, t, body)
        from.leftLeg.lerp(to.leftLeg, t, leftLeg)
        from.rightLeg.lerp(to.rightLeg, t, rightLeg)
    }

    /** Puts these matrices in new axes, or relative to a new origin. */
    fun rotate(q: Quaternionf, scratch: Matrix4f) = edit { it.set(scratch.rotation(q).mulAffine(it)) }
    fun shift(d: Vector3f) = edit { it.setTranslation(it.m30() + d.x, it.m31() + d.y, it.m32() + d.z) }

    private inline fun edit(change: (Matrix4f) -> Unit) {
        change(model)
        change(body)
        change(leftLeg)
        change(rightLeg)
    }
}

/**
 * The coat tail of one wearer: one rigid board on the hinge of the `robe` part. The end of the board is a
 * point that keeps its own motion, so the hinge, the turn of the body and the air all move the tail.
 */
internal class CoatTailState {
    private var started = false
    private var frameId = CoatTailInput.WORLD
    private var seconds = 0.0
    private var untilStep = 0f
    private val origin = Vector3d()
    private val frameToWorld = Quaternionf()
    private val last = CoatTailBody()
    private val tip = Vector3f()
    private val before = Vector3f()
    private val aim = Vector3f(REST)
    private val aimBefore = Vector3f(REST)

    fun reset() {
        started = false
        aim.set(REST)
        aimBefore.set(REST)
    }

    /** The way that the tail points, in the space of the body part. */
    fun direction(out: Vector3f): Vector3f = aimBefore.lerp(aim, untilStep / STEP, out).normalize()

    /** A second call at the same [CoatTailInput.seconds] changes nothing. */
    fun advance(input: CoatTailInput, work: CoatTailScratch) {
        val dt = input.seconds - seconds
        if (started && dt == 0.0) return
        if (!started || dt < 0.0 || dt > MAX_GAP_SECONDS || !follow(input, dt, work)) {
            start(input)
            return
        }
        val left = untilStep
        val steps = min(((left + dt) / STEP).toInt(), MAX_STEPS)
        val smooth = turnsSmoothly(last, input.body)
        for (i in 1..steps) {
            val t = if (smooth) ((i * STEP - left) / dt).toFloat().coerceIn(0f, 1f) else 1f
            work.now.lerp(last, input.body, t)
            aimBefore.set(aim)
            work.step(input, tip, before, aim, seconds + (i * STEP - left))
        }
        untilStep = (left + dt - steps * STEP).toFloat().coerceIn(0f, STEP)
        remember(input)
        if (!tip.isFinite || !aim.isFinite) start(input)
    }

    /** Brings the stored points to the axes and the origin of [input]. False when the wearer jumped. */
    private fun follow(input: CoatTailInput, dt: Double, work: CoatTailScratch): Boolean {
        if (input.frameId != frameId) {
            val turn = work.turn.set(input.frameToWorld).conjugate().mul(frameToWorld)
            tip.rotate(turn)
            before.rotate(turn)
            last.rotate(turn, work.matrix)
            return true
        }
        if (origin.distance(input.origin) > MAX_JUMP + MAX_SPEED * dt) return false
        val shift = work.shift.set(
            (origin.x - input.origin.x).toFloat(), (origin.y - input.origin.y).toFloat(), (origin.z - input.origin.z).toFloat(),
        )
        tip.add(shift)
        before.add(shift)
        last.shift(shift)
        return true
    }

    private fun start(input: CoatTailInput) {
        reset()
        started = true
        untilStep = 0f
        input.body.body.transformPosition(tip.set(REST).mul(TAIL_LENGTH).add(HINGE))
        before.set(tip)
        remember(input)
    }

    private fun remember(input: CoatTailInput) {
        frameId = input.frameId
        seconds = input.seconds
        origin.set(input.origin)
        frameToWorld.set(input.frameToWorld)
        last.set(input.body)
    }

    /** A matrix between two poses that are far apart goes flat, and a flat matrix has no inverse. */
    private fun turnsSmoothly(a: CoatTailBody, b: CoatTailBody): Boolean =
        turnsSmoothly(a.body, b.body) && turnsSmoothly(a.leftLeg, b.leftLeg) && turnsSmoothly(a.rightLeg, b.rightLeg)

    private fun turnsSmoothly(a: Matrix4f, b: Matrix4f): Boolean {
        val limit = MIN_TURN_COS * (a.m00() * a.m00() + a.m01() * a.m01() + a.m02() * a.m02())
        return a.m00() * b.m00() + a.m01() * b.m01() + a.m02() * b.m02() > limit &&
            a.m10() * b.m10() + a.m11() * b.m11() + a.m12() * b.m12() > limit &&
            a.m20() * b.m20() + a.m21() * b.m21() + a.m22() * b.m22() > limit
    }

    companion object {
        const val STEP = 1f / 120f
        const val MAX_GAP_SECONDS = 0.25
        private const val MAX_STEPS = 31
        private const val MAX_JUMP = 2.0
        private const val MAX_SPEED = 60.0
        private const val MIN_TURN_COS = 0.2f

        val HINGE = Vector3f(0f, TAIL_HINGE_Y, TAIL_HINGE_Z)

        /** The way that the tail points in the body part when it is at rest. */
        val REST = Vector3f(0f, cos(TAIL_TILT), sin(TAIL_TILT))
    }
}

/** One step of the solver. The render thread owns the one instance, so a step makes no objects. */
internal class CoatTailScratch {
    val now = CoatTailBody()
    val matrix = Matrix4f()
    val turn = Quaternionf()
    val shift = Vector3f()

    private val bodyInverse = Matrix4f()
    private val modelInverse = Matrix4f()
    private val leftInverse = Matrix4f()
    private val rightInverse = Matrix4f()
    private val hinge = Vector3f()
    private val rest = Vector3f()
    private val back = Vector3f()
    private val along = Vector3f()
    private val velocity = Vector3f()
    private val wind = Vector3f()
    private val push = Vector3f()
    private val local = Vector3f()
    private val old = Vector3f()
    private var length = 0f

    /** Moves [tip] and its last place [before] by one step, with the wearer in the pose [now]. */
    fun step(input: CoatTailInput, tip: Vector3f, before: Vector3f, aim: Vector3f, seconds: Double) {
        prepare()
        integrate(input, tip, before, seconds)
        repeat(SOLVE_PASSES) {
            hold(tip)
            limitAngle(tip)
            collide(input, tip, before)
        }
        repeat(LAST_PASSES) {
            collide(input, tip, before)
            hold(tip)
        }
        bodyInverse.transformPosition(aim.set(tip)).sub(CoatTailState.HINGE).normalize()
    }

    /** The x, y and z rotation of the `robe` part that brings the tail to [direction] by the shortest way. */
    fun angles(direction: Vector3f, out: Vector3f) {
        turn.rotationTo(CoatTailState.REST, direction).mul(BASE)
        turn.transform(out.set(1f, 0f, 0f))
        val y = asin((-out.z).coerceIn(-1f, 1f))
        val z = atan2(out.y, out.x)
        val sinX = turn.transform(out.set(0f, 1f, 0f)).z
        val cosX = turn.transform(out.set(0f, 0f, 1f)).z
        out.set(atan2(sinX, cosX), y, z)
    }

    private fun prepare() {
        now.body.invertAffine(bodyInverse)
        now.model.invertAffine(modelInverse)
        now.leftLeg.invertAffine(leftInverse)
        now.rightLeg.invertAffine(rightInverse)
        now.body.transformPosition(hinge.set(CoatTailState.HINGE))
        now.body.transformDirection(rest.set(CoatTailState.REST))
        length = rest.length() * TAIL_LENGTH
        rest.normalize()
        now.body.transformDirection(back.set(0f, -CoatTailState.REST.z, CoatTailState.REST.y)).normalize()
    }

    private fun integrate(input: CoatTailInput, tip: Vector3f, before: Vector3f, seconds: Double) {
        val dt = CoatTailState.STEP
        tip.sub(hinge, along).normalize()
        tip.sub(before, velocity).div(dt)
        input.air.sub(velocity, wind)
        push.set(rest).mul(length).add(hinge).sub(tip).mul(STIFFNESS)
        push.fma(WEIGHT, input.gravity)
        // Air that goes along the board has less grip than air that goes across it.
        push.fma(DRAG, wind).fma(-DRAG * SLIP * wind.dot(along), along)
        push.fma(FLUTTER * min(wind.length(), FLUTTER_FULL_SPEED) * sin(seconds * FLUTTER_RATE).toFloat(), back)
        before.set(tip)
        tip.fma((1f - DAMPING * dt) * dt, velocity).fma(dt * dt, push)
    }

    private fun hold(tip: Vector3f) {
        tip.sub(hinge)
        if (tip.lengthSquared() < MIN_LENGTH_SQR) tip.set(rest)
        tip.normalize(length).add(hinge)
    }

    private fun limitAngle(tip: Vector3f) {
        tip.sub(hinge, along).normalize()
        val c = along.dot(rest).coerceIn(-1f, 1f)
        if (acos(c) <= MAX_ANGLE) return
        along.fma(-c, rest)
        if (along.lengthSquared() < MIN_LENGTH_SQR) along.set(back)
        along.normalize().mul(sin(MAX_ANGLE)).fma(cos(MAX_ANGLE), rest)
        tip.set(along).mul(length).add(hinge)
    }

    private fun collide(input: CoatTailInput, tip: Vector3f, before: Vector3f) {
        bodyInverse.transformPosition(local.set(tip))
        if (abs(local.x) > MAX_SIDE) {
            local.x = local.x.coerceIn(-MAX_SIDE, MAX_SIDE)
            put(now.body, tip, before, CONTACT_GRIP)
        }
        leg(now.leftLeg, leftInverse, tip, before)
        leg(now.rightLeg, rightInverse, tip, before)
        modelInverse.transformPosition(local.set(tip))
        if (local.y > input.floorY) {
            local.y = input.floorY
            put(now.model, tip, before, 0f)
            before.lerp(tip, FLOOR_GRIP)
        }
    }

    private fun leg(leg: Matrix4f, inverse: Matrix4f, tip: Vector3f, before: Vector3f) {
        inverse.transformPosition(local.set(tip))
        if (local.y !in LEG_TOP..LEG_BOTTOM || local.z >= LEG_BACK) return
        local.z += min(LEG_BACK - local.z, MAX_LEG_PUSH)
        put(leg, tip, before, CONTACT_GRIP)
    }

    /** Moves [tip] to [local]. [grip] is the part of the move that does not become speed. */
    private fun put(part: Matrix4f, tip: Vector3f, before: Vector3f, grip: Float) {
        old.set(tip)
        part.transformPosition(tip.set(local))
        before.fma(grip, tip.sub(old, old))
    }

    private companion object {
        // The user tuned the first three on the study page.
        const val WEIGHT = 8f
        const val STIFFNESS = 50f
        const val DRAG = 10f
        const val SLIP = 0.85f
        const val DAMPING = 1.5f
        const val FLUTTER = 0.5f
        const val FLUTTER_RATE = 17.0
        const val FLUTTER_FULL_SPEED = 9f
        const val MAX_ANGLE = 82f * (Math.PI / 180.0).toFloat()

        /** The baked rotation of the `robe` part. */
        val BASE: Quaternionf = Quaternionf().rotationZYX(Math.PI.toFloat(), 0f, -TAIL_TILT)

        const val SOLVE_PASSES = 5
        const val LAST_PASSES = 3
        const val CONTACT_GRIP = 0.9f
        const val FLOOR_GRIP = 0.25f
        const val MIN_LENGTH_SQR = 1e-8f

        // Pixels, in the space of the body or of the leg.
        const val MAX_SIDE = 1.6f
        const val LEG_TOP = 0.3f
        const val LEG_BOTTOM = 16f
        const val LEG_BACK = 3f
        const val MAX_LEG_PUSH = 1.2f
    }
}
