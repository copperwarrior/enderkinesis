package org.shipwrights.enderkinesis.entity

import org.joml.Matrix3f
import org.joml.Quaternionf
import org.joml.Vector3d
import org.joml.Vector3f
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Neck and head aim of the breath pose, in radians on top of [VoidDrakePoseData]. Positive yaw turns right, positive pitch looks down. */
class VoidDrakeAimAngles {
    var neckYaw = 0.0
    var neckPitch = 0.0
    var headYaw = 0.0
    var headPitch = 0.0

    fun set(other: VoidDrakeAimAngles): VoidDrakeAimAngles {
        neckYaw = other.neckYaw; neckPitch = other.neckPitch; headYaw = other.headYaw; headPitch = other.headPitch
        return this
    }

    fun clear() {
        neckYaw = 0.0; neckPitch = 0.0; headYaw = 0.0; headPitch = 0.0
    }

    fun scale(f: Double): VoidDrakeAimAngles {
        neckYaw *= f; neckPitch *= f; headYaw *= f; headPitch *= f
        return this
    }

    /** Adds [v] to angle [index]: 0 neck yaw, 1 neck pitch, 2 head yaw, 3 head pitch. */
    fun add(index: Int, v: Double) {
        when (index) {
            0 -> neckYaw += v
            1 -> neckPitch += v
            2 -> headYaw += v
            else -> headPitch += v
        }
    }

    fun clamp() {
        neckYaw = neckYaw.coerceIn(-VoidDrakeAim.MAX_NECK_YAW, VoidDrakeAim.MAX_NECK_YAW)
        neckPitch = neckPitch.coerceIn(-VoidDrakeAim.MAX_NECK_PITCH, VoidDrakeAim.MAX_NECK_PITCH)
        headYaw = headYaw.coerceIn(-VoidDrakeAim.MAX_HEAD_YAW, VoidDrakeAim.MAX_HEAD_YAW)
        headPitch = headPitch.coerceIn(-VoidDrakeAim.MAX_HEAD_PITCH, VoidDrakeAim.MAX_HEAD_PITCH)
    }

    /** Moves each angle [share] of the way to [goal]. */
    fun easeTo(goal: VoidDrakeAimAngles, share: Double) {
        neckYaw += (goal.neckYaw - neckYaw) * share
        neckPitch += (goal.neckPitch - neckPitch) * share
        headYaw += (goal.headYaw - headYaw) * share
        headPitch += (goal.headPitch - headPitch) * share
    }
}

/**
 * Forward kinematics of the sitting breath pose, shared by the server (gas origin) and the model (the drawn head), so the
 * stream leaves where the mouth is drawn. One instance per drake: it holds scratch vectors, one thread only.
 */
class VoidDrakeAim {
    private val p = Vector3d()
    private val pivot = Vector3d()
    private val snout = Vector3d()
    private val want = Vector3d()
    private val err = Vector3d()
    private val trial = VoidDrakeAimAngles()
    private val jac = DoubleArray(ANGLES * 3)
    private val zero = VoidDrakeAimAngles()

    /**
     * The world position of the mouth_eye bone (the inner eye the breath leaves from) at breath tick [tick] and [angles],
     * for a drake at ([x], [y], [z]) with body yaw [bodyYawDeg], into [out]. The leak of other clips reads it too, which
     * is close enough for a one-block gas grid.
     */
    @Suppress("LongParameterList") // A tick, a position, a yaw and the aim.
    fun mouthWorld(
        tick: Int, x: Double, y: Double, z: Double, bodyYawDeg: Float, angles: VoidDrakeAimAngles, out: Vector3d,
    ): Vector3d {
        modelPoint(BREATH, tick.toDouble(), HEAD, angles, VoidDrakePoseData.mouthEye(tick, 0).toDouble(),
            VoidDrakePoseData.mouthEye(tick, 1).toDouble(), VoidDrakePoseData.mouthEye(tick, 2).toDouble(), out)
        return modelToWorld(out, x, y, z, bodyYawDeg, out)
    }

    /** The world snout (front of the mouth gap, where a bite snaps) of pose [clip] at clip time [time] (ticks) and [angles], into [out]. */
    @Suppress("LongParameterList") // A pose, a position, a yaw and the aim.
    fun snoutWorld(
        clip: Int, time: Double, x: Double, y: Double, z: Double, bodyYawDeg: Float, angles: VoidDrakeAimAngles, out: Vector3d,
    ): Vector3d {
        modelPoint(clip, time, HEAD, angles, SNOUT_X, SNOUT_Y, SNOUT_Z, out)
        return modelToWorld(out, x, y, z, bodyYawDeg, out)
    }

    /**
     * Sets [out] to the neck and head angles that put the snout of bite [clip] at clip time [time] ON the world point
     * ([tx], [ty], [tz]), within the clamps; returns the snout's remaining distance (blocks). Damped least squares on the
     * real chain: the posed neck and head are rolled and pitched, so a world yaw and pitch split does not reach. [out]
     * is also the warm start.
     */
    @Suppress("LongParameterList") // A pose, a position, a yaw, a target and the result.
    fun reach(
        clip: Int, time: Double, x: Double, y: Double, z: Double, bodyYawDeg: Float, tx: Double, ty: Double, tz: Double,
        out: VoidDrakeAimAngles,
    ): Double {
        var damping = REACH_DAMPING
        snoutWorld(clip, time, x, y, z, bodyYawDeg, out, snout)
        var best = snout.distance(tx, ty, tz)
        for (iteration in 0 until REACH_ITERATIONS) {
            if (best < REACH_DONE) break
            err.set(tx - snout.x, ty - snout.y, tz - snout.z)
            for (j in 0 until ANGLES) {
                trial.set(out)
                trial.add(j, REACH_STEP)
                snoutWorld(clip, time, x, y, z, bodyYawDeg, trial, pivot)
                jac[j * 3] = (pivot.x - snout.x) / REACH_STEP
                jac[j * 3 + 1] = (pivot.y - snout.y) / REACH_STEP
                jac[j * 3 + 2] = (pivot.z - snout.z) / REACH_STEP
            }
            if (!dampedStep(damping)) break
            trial.set(out)
            for (j in 0 until ANGLES) trial.add(j, jac[j * 3] * want.x + jac[j * 3 + 1] * want.y + jac[j * 3 + 2] * want.z)
            trial.clamp()
            snoutWorld(clip, time, x, y, z, bodyYawDeg, trial, pivot)
            val d = pivot.distance(tx, ty, tz)
            if (d < best) {
                out.set(trial)
                snout.set(pivot)
                best = d
                damping = Math.max(REACH_DAMPING_MIN, damping * 0.5)
            } else {
                damping *= 2.0
            }
        }
        return best
    }

    /** Solves (J Jᵀ + λ² I) w = err into [want], with J in [jac] (4 rows of 3); false when singular. */
    private fun dampedStep(damping: Double): Boolean {
        val l2 = damping * damping
        var a00 = l2; var a01 = 0.0; var a02 = 0.0; var a11 = l2; var a12 = 0.0; var a22 = l2
        for (j in 0 until ANGLES) {
            val jx = jac[j * 3]; val jy = jac[j * 3 + 1]; val jz = jac[j * 3 + 2]
            a00 += jx * jx; a01 += jx * jy; a02 += jx * jz; a11 += jy * jy; a12 += jy * jz; a22 += jz * jz
        }
        val c00 = a11 * a22 - a12 * a12
        val c01 = a02 * a12 - a01 * a22
        val c02 = a01 * a12 - a02 * a11
        val det = a00 * c00 + a01 * c01 + a02 * c02
        if (Math.abs(det) < 1.0e-12) return false
        val c11 = a00 * a22 - a02 * a02
        val c12 = a01 * a02 - a00 * a12
        val c22 = a00 * a11 - a01 * a01
        want.set(
            (c00 * err.x + c01 * err.y + c02 * err.z) / det,
            (c01 * err.x + c11 * err.y + c12 * err.z) / det,
            (c02 * err.x + c12 * err.y + c22 * err.z) / det,
        )
        return true
    }

    /** [solve] for the breath pose. */
    @Suppress("LongParameterList") // A tick, a position, a yaw, a target and the result.
    fun solve(
        tick: Int, x: Double, y: Double, z: Double, bodyYawDeg: Float, tx: Double, ty: Double, tz: Double, out: VoidDrakeAimAngles,
    ): Double = solve(BREATH, tick, x, y, z, bodyYawDeg, tx, ty, tz, out)

    /**
     * Sets [out] to the neck and head angles that point the snout at the world point ([tx], [ty], [tz]) in pose [clip]
     * ([BREATH], or a bite clip index) at [tick], split [NECK_SHARE] to the neck, each clamped. Returns the yaw (degrees,
     * positive is right) still missing after the clamp, which the body must turn.
     */
    @Suppress("LongParameterList") // A pose, a position, a yaw, a target and the result.
    fun solve(
        clip: Int, tick: Int, x: Double, y: Double, z: Double, bodyYawDeg: Float, tx: Double, ty: Double, tz: Double,
        out: VoidDrakeAimAngles,
    ): Double {
        out.clear()
        modelPoint(clip, tick.toDouble(), HEAD, zero, 0.0, 0.0, 0.0, pivot)
        modelToWorld(pivot, x, y, z, bodyYawDeg, pivot)
        modelPoint(clip, tick.toDouble(), HEAD, zero, SNOUT_X, SNOUT_Y, SNOUT_Z, snout)
        modelToWorld(snout, x, y, z, bodyYawDeg, snout)
        val restYaw = heading(snout.x - pivot.x, snout.z - pivot.z)
        val restPitch = elevation(snout.x - pivot.x, snout.y - pivot.y, snout.z - pivot.z)
        want.set(tx - pivot.x, ty - pivot.y, tz - pivot.z)
        val yaw = wrapRadians(heading(want.x, want.z) - restYaw)
        val pitch = restPitch - elevation(want.x, want.y, want.z)
        out.neckYaw = (yaw * NECK_SHARE).coerceIn(-MAX_NECK_YAW, MAX_NECK_YAW)
        out.headYaw = (yaw - out.neckYaw).coerceIn(-MAX_HEAD_YAW, MAX_HEAD_YAW)
        out.neckPitch = (pitch * NECK_SHARE).coerceIn(-MAX_NECK_PITCH, MAX_NECK_PITCH)
        out.headPitch = (pitch - out.neckPitch).coerceIn(-MAX_HEAD_PITCH, MAX_HEAD_PITCH)
        return Math.toDegrees(yaw - out.neckYaw - out.headYaw)
    }

    /** The point ([px], [py], [pz]) in the frame of chain part [part] in pose [clip] at [time] (ticks), in model pixels, into [out]. */
    @Suppress("LongParameterList") // A pose, a part, the aim, a point and the result.
    private fun modelPoint(
        clip: Int, time: Double, part: Int, angles: VoidDrakeAimAngles, px: Double, py: Double, pz: Double, out: Vector3d,
    ) {
        p.set(px, py, pz)
        for (i in part downTo 0) {
            var rx = pose(clip, time, i, ROT_X)
            var ry = pose(clip, time, i, ROT_Y)
            if (i == NECK) { rx += angles.neckPitch; ry += angles.neckYaw }
            if (i == HEAD) { rx += angles.headPitch; ry += angles.headYaw }
            rotateZyx(p, rx, ry, pose(clip, time, i, ROT_Z))
            p.add(pose(clip, time, i, 0), pose(clip, time, i, 1), pose(clip, time, i, 2))
        }
        out.set(p)
    }

    // The model lerps the keyframe channels between ticks, so a linear blend of the tick rows matches the drawn pose.
    private fun pose(clip: Int, time: Double, part: Int, component: Int): Double {
        if (clip == BREATH) return VoidDrakePoseData.breathChain(time.toInt(), part, component).toDouble()
        val t0 = Math.floor(time)
        val f = time - t0
        val a = VoidDrakePoseData.biteChain(clip, t0.toInt(), part, component).toDouble()
        if (f <= 0.0) return a
        return a + (VoidDrakePoseData.biteChain(clip, t0.toInt() + 1, part, component) - a) * f
    }

    companion object {
        const val NECK_SHARE = 0.4
        private const val ANGLES = 4
        private const val REACH_ITERATIONS = 10
        private const val REACH_STEP = 1.0e-4
        private const val REACH_DAMPING = 0.1
        private const val REACH_DAMPING_MIN = 0.02
        /** Snout within this of the target (blocks) ends the reach. */
        private const val REACH_DONE = 1.0e-3
        private const val BITE_OUT_TICKS = 8f

        /** Share of the bite aim at clip time [time] (ticks): eases in from the start to the snap, holds it, eases out after. */
        fun biteEnvelope(time: Float, snapTick: Int): Float {
            val f = if (time <= snapTick) time / snapTick.coerceAtLeast(1) else 1f - (time - snapTick) / BITE_OUT_TICKS
            val c = f.coerceIn(0f, 1f)
            return c * c * (3f - 2f * c)
        }

        /** The breath pose; bites use their clip index (VoidDrakeAction.leakClip, 0..3). */
        const val BREATH = -1
        // Front of the mouth gap in the head frame (model px): the snout direction the aim turns.
        private const val SNOUT_X = 0.0
        private const val SNOUT_Y = 1.0
        private const val SNOUT_Z = -13.0
        val MAX_NECK_YAW = Math.toRadians(30.0)
        val MAX_HEAD_YAW = Math.toRadians(45.0)
        val MAX_NECK_PITCH = Math.toRadians(25.0)
        val MAX_HEAD_PITCH = Math.toRadians(35.0)
        private const val NECK = 3
        private const val HEAD = 4
        private const val ROT_X = 3
        private const val ROT_Y = 4
        private const val ROT_Z = 5
        private const val PIXELS_PER_BLOCK = 16.0
        // LivingEntityRenderer: scale(-1, -1, 1), then translate(0, -1.501, 0), turned by 180 - body yaw.
        private const val MODEL_FEET = 1.501

        /** Model pixels to world: the renderer's flip and lift, then its turn by 180 - [bodyYawDeg] about +Y. */
        @Suppress("LongParameterList") // A point, a position, a yaw and the result.
        fun modelToWorld(m: Vector3d, x: Double, y: Double, z: Double, bodyYawDeg: Float, out: Vector3d): Vector3d {
            val lx = -m.x / PIXELS_PER_BLOCK
            val ly = MODEL_FEET - m.y / PIXELS_PER_BLOCK
            val lz = m.z / PIXELS_PER_BLOCK
            val a = Math.toRadians(180.0 - bodyYawDeg)
            val c = cos(a)
            val s = sin(a)
            return out.set(x + lx * c + lz * s, y + ly, z - lx * s + lz * c)
        }

        /** A model-axis direction to world axes: the renderer's flip and turn, without the move. */
        fun modelDirToWorld(d: Vector3d, bodyYawDeg: Float, out: Vector3d): Vector3d {
            val lx = -d.x
            val ly = -d.y
            val lz = d.z
            val a = Math.toRadians(180.0 - bodyYawDeg)
            val c = cos(a)
            val s = sin(a)
            return out.set(lx * c + lz * s, ly, -lx * s + lz * c)
        }

        /**
         * [modelToWorld] or, when [direction], [modelDirToWorld], with the renderer's flight [turn] about the body's
         * middle at [pivot] blocks over the feet. [scratch] is float, as JOML 1.10.4's Quaternionf turns Vector3f only.
         */
        @Suppress("LongParameterList") // A point, its kind, a position, a yaw, the turn and its pivot, scratch and the result.
        fun turnedModelToWorld(
            m: Vector3d, direction: Boolean, x: Double, y: Double, z: Double, bodyYawDeg: Float, turn: Quaternionf,
            pivot: Double, scratch: Vector3f, out: Vector3d,
        ): Vector3d {
            val lift = if (direction) 0.0 else pivot
            val scale = if (direction) 1.0 else 1.0 / PIXELS_PER_BLOCK
            val feet = if (direction) 0.0 else MODEL_FEET
            scratch.set((-m.x * scale).toFloat(), (feet - m.y * scale - lift).toFloat(), (m.z * scale).toFloat())
            turn.transform(scratch)
            val lx = scratch.x.toDouble()
            val ly = scratch.y + lift
            val lz = scratch.z.toDouble()
            val a = Math.toRadians(180.0 - bodyYawDeg)
            val c = cos(a)
            val s = sin(a)
            val ox = if (direction) 0.0 else x
            val oy = if (direction) 0.0 else y
            val oz = if (direction) 0.0 else z
            return out.set(ox + lx * c + lz * s, oy + ly, oz - lx * s + lz * c)
        }

        /** Quaternionf.rotationZYX(z, y, x) on [v], as ModelPart turns its children. */
        fun rotateZyx(v: Vector3d, rx: Double, ry: Double, rz: Double) {
            var c = cos(rx)
            var s = sin(rx)
            val y1 = v.y * c - v.z * s
            val z1 = v.y * s + v.z * c
            c = cos(ry); s = sin(ry)
            val x2 = v.x * c + z1 * s
            val z2 = -v.x * s + z1 * c
            c = cos(rz); s = sin(rz)
            v.set(x2 * c - y1 * s, x2 * s + y1 * c, z2)
        }

        /**
         * ModelPart Euler angles (x, y, z as rotationZYX takes them) turned by [roll] about the part's own Z, the long axis
         * of the neck and head, into [out]. [turn] is scratch.
         */
        @Suppress("LongParameterList") // Three angles, a roll, scratch and the result.
        fun rollEuler(x: Float, y: Float, z: Float, roll: Float, turn: Matrix3f, out: Vector3f): Vector3f {
            turn.identity().rotateZYX(z, y, x).rotateZ(roll)
            // Own extraction for R = Rz Ry Rx: JOML 1.10.5 Quaternionf.getEulerAnglesZYX does not invert rotationZYX. JOML is mColRow.
            return out.set(
                atan2(turn.m12(), turn.m22()),
                asin((-turn.m02()).coerceIn(-1f, 1f)),
                atan2(turn.m01(), turn.m00()),
            )
        }

        /**
         * The body turn (yaw and pitch, no roll) that points the drake along world velocity ([vx], [vy], [vz]), in the
         * renderer's frame after its 180 - [bodyYawDeg] turn, where the snout points along -Z; into [out]. The yaw part is
         * clamped to [MAX_FLIGHT_YAW], so a drift backward does not spin the body round; the pitch to [maxPitch] radians.
         */
        @Suppress("LongParameterList") // A velocity, a yaw, the pitch limit and the result.
        fun flightTurn(
            vx: Double, vy: Double, vz: Double, bodyYawDeg: Float, weight: Double, out: Quaternionf, maxPitch: Double = Math.PI / 2,
        ): Quaternionf {
            val a = Math.toRadians(180.0 - bodyYawDeg)
            val c = cos(a)
            val s = sin(a)
            val lx = vx * c - vz * s
            val lz = vx * s + vz * c
            val len = sqrt(lx * lx + vy * vy + lz * lz)
            if (len < 1.0e-9 || weight <= 0.0) return out.identity()
            val pitch = asin((vy / len).coerceIn(-1.0, 1.0)).coerceIn(-maxPitch, maxPitch)
            val yaw = atan2(-lx, -lz).coerceIn(-MAX_FLIGHT_YAW, MAX_FLIGHT_YAW)
            return out.rotationYXZ((yaw * weight).toFloat(), (pitch * weight).toFloat(), 0f)
        }

        val MAX_FLIGHT_YAW = Math.toRadians(90.0)

        /** The most the body pitches with a rider aboard. */
        val CARRY_PITCH = Math.toRadians(15.0)

        /** Minecraft yaw of a horizontal direction in radians: 0 is +Z, positive turns toward -X (right of +Z). */
        fun heading(dx: Double, dz: Double): Double = atan2(-dx, dz)

        fun elevation(dx: Double, dy: Double, dz: Double): Double = atan2(dy, sqrt(dx * dx + dz * dz))

        fun wrapRadians(a: Double): Double {
            var r = a % (2 * Math.PI)
            if (r > Math.PI) r -= 2 * Math.PI
            if (r < -Math.PI) r += 2 * Math.PI
            return r
        }

        /**
         * The bite whose head turn faces the target: [targetSide] is the target's offset along the drake's left
         * (model +X), so positive picks the clip that turns left. Ties go left.
         */
        fun pickBite(targetSide: Double, flying: Boolean): VoidDrakeAction {
            val wantSide = if (targetSide >= 0.0) 1 else -1
            return if (flying) {
                if (VoidDrakePoseData.FLYING_BITE_LEFT_SIDE == wantSide) VoidDrakeAction.FLYING_BITE_LEFT else VoidDrakeAction.FLYING_BITE_RIGHT
            } else {
                if (VoidDrakePoseData.SITTING_BITE_LEFT_SIDE == wantSide) VoidDrakeAction.SITTING_BITE_LEFT else VoidDrakeAction.SITTING_BITE_RIGHT
            }
        }

        /** The target's offset along the drake's left for a body yaw of [bodyYawDeg] (Minecraft degrees). */
        fun leftOffset(bodyYawDeg: Float, dx: Double, dz: Double): Double {
            val a = Math.toRadians(bodyYawDeg.toDouble())
            // Forward is (-sin a, cos a); left is forward turned 90 degrees anticlockwise from above: (cos a, sin a).
            return dx * cos(a) + dz * sin(a)
        }
    }
}
