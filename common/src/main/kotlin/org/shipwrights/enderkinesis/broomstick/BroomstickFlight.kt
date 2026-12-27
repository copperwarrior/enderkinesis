package org.shipwrights.enderkinesis.broomstick

import org.joml.Vector3d
import org.shipwrights.enderkinesis.physics.physicsStepSeconds
import org.shipwrights.enderkinesis.util.ServerTicks
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.DragController
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.ships.PhysShip
import org.valkyrienskies.core.api.ships.ShipPhysicsListener
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.util.PhysTickOnly
import org.valkyrienskies.core.api.world.PhysLevel
import org.valkyrienskies.core.internal.ships.VsiPhysShip
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The broomstick flight, on the physics thread. [BroomstickShips] cancels gravity and writes the rider input each game
 * tick. With no rider, or with no input, the broomstick holds still and level. The lamp end is the front.
 */
@OptIn(PhysTickOnly::class, VsBeta::class)
class BroomstickFlight(alongX: Boolean, lampAtMin: Boolean) : ShipPhysicsListener {

    // The front in ship axes: from the hay bale to the lamp.
    private val steering = BroomstickSteering(
        frontX = if (alongX) (if (lampAtMin) -1.0 else 1.0) else 0.0,
        frontZ = if (alongX) 0.0 else (if (lampAtMin) -1.0 else 1.0),
    )

    @Volatile private var touchTick = NEVER
    @Volatile private var ridden = false
    @Volatile private var forward = 0.0
    @Volatile private var left = 0.0
    @Volatile private var climb = false
    @Volatile private var headingX = 0.0
    @Volatile private var lookY = 0.0
    @Volatile private var headingZ = 1.0
    @Volatile private var hoverY = Double.NaN
    @Volatile private var maxSpeed = SPEEDS[0]
    @Volatile private var turnStiffness = TURN_STIFFNESS[0]
    @Volatile private var turnDamping = TURN_DAMPING[0]

    // Physics thread only.
    private val front = Vector3d()
    private val wanted = Vector3d()
    private val acceleration = Vector3d()
    private var bobTime = 0.0
    private var bank = 0.0
    private var bobWeight = 0.0
    // The last heading the broom had, for when it points straight up or down with no rider.
    private var keptX = 0.0
    private var keptZ = 1.0
    // vs-core itself uses the controller in its physics tick; the drag force is a volatile field there.
    @OptIn(GameTickOnly::class)
    private var dragController: DragController? = null

    /** Game thread: the input of the rider: its horizontal unit heading and the height of its unit view vector. No rider: hold still. */
    @Suppress("LongParameterList") // One rider input, as plain values so nothing is shared with the physics thread.
    fun touch(ridden: Boolean, forward: Double, left: Double, climb: Boolean, headingX: Double, lookY: Double, headingZ: Double) {
        this.ridden = ridden
        this.forward = forward
        this.left = left
        this.climb = climb
        this.headingX = headingX
        this.lookY = lookY
        this.headingZ = headingZ
        hoverY = Double.NaN
        touchTick = ServerTicks.now
    }

    /** Game thread: no more forces from the next physics step, until the next [touch]. */
    fun letGo() {
        touchTick = NEVER
    }

    /** Game thread, after [touch]: an unridden broom settles to this centre-of-mass height. NaN holds its height. */
    fun settleTo(centreY: Double) {
        hoverY = centreY
    }

    /** Game thread: the broomstick enchantment levels from its mark. */
    fun tune(goodspeed: Int, agility: Int) {
        maxSpeed = SPEEDS[goodspeed.coerceIn(0, SPEEDS.size - 1)]
        val turn = agility.coerceIn(0, TURN_STIFFNESS.size - 1)
        turnStiffness = TURN_STIFFNESS[turn]
        turnDamping = TURN_DAMPING[turn]
    }

    override fun physTick(physShip: PhysShip, physLevel: PhysLevel) {
        physTick(physShip, physLevel, 0.0)
    }

    override fun physTick(physShip: PhysShip, physLevel: PhysLevel, delta: Double) {
        // A stale input means the game thread has let the ship go, as after an unload: gravity is back too.
        if (ServerTicks.now - touchTick > STALE_TICKS) return
        if (physShip.isStatic || physShip.mass <= 0.0) return
        val step = physicsStepSeconds(delta)
        updateBob(physShip, step)
        updateBank(physShip, step)
        steer(physShip)
        thrust(physShip)
    }

    // The broom leans into a turn or a strafe, as a bike does; it eases back to level when it flies straight.
    private fun updateBank(physShip: PhysShip, step: Double) {
        // A positive turn and a positive strafe input are both to the left: both lean left.
        val turn = sideTurn(steering.frontOf(physShip.transform.shipToWorldRotation, front), physShip.angularVelocity)
        val target = if (ridden) (turn * BANK_PER_TURN + left * BANK_STRAFE).coerceIn(-BANK_MAX, BANK_MAX) else 0.0
        bank += (target - bank) * (step / BANK_EASE_SECONDS).coerceAtMost(1.0)
    }

    // The idle bob of the pose preview: it fades in while the broom holds still and out as it moves.
    private fun updateBob(physShip: PhysShip, step: Double) {
        bobTime = (bobTime + step) % BOB_PERIOD
        val v = physShip.velocity
        val speed = sqrt(v.x() * v.x() + v.y() * v.y() + v.z() * v.z())
        val still = !ridden || (forward == 0.0 && left == 0.0 && !climb)
        val target = if (still) (1.0 - speed / BOB_FADE_SPEED).coerceIn(0.0, 1.0) else 0.0
        bobWeight += (target - bobWeight) * (step / BOB_FADE_SECONDS).coerceAtMost(1.0)
    }

    private fun thrust(physShip: PhysShip) {
        wanted.set(0.0, 0.0, 0.0)
        if (ridden) {
            // The rider's left is (headingZ, 0, -headingX); strafe input is positive to the left.
            val ahead = (forward / FULL_KEY).coerceIn(-1.0, 1.0)
            val level = levelPart(lookY) * ahead
            wanted.set(headingX * level, lookY * ahead, headingZ * level).add(headingZ * left, 0.0, -headingX * left)
            val input = wanted.length()
            if (input > 1.0) wanted.div(input)
            wanted.mul(maxSpeed)
            if (climb) wanted.y += CLIMB_SPEED
        } else if (!hoverY.isNaN()) {
            // Proportional, so it eases in at the end; capped so it goes down and up slowly.
            val gap = hoverY - physShip.transform.positionInWorld.y()
            wanted.y = (gap * SETTLE_GAIN).coerceIn(-SETTLE_SPEED, SETTLE_SPEED)
        }
        // The bob is a velocity, the slope of BOB_HEIGHT·sin(ωt), so the hover height follows the sine.
        wanted.y += bobWeight * BOB_HEIGHT * BOB_OMEGA * cos(BOB_OMEGA * bobTime)
        val velocity = physShip.velocity
        acceleration.set(wanted).sub(velocity).div(RESPONSE_SECONDS)
        if (ridden && forward != 0.0) cancelDrag(physShip)
        val size = acceleration.length()
        if (size > MAX_ACCELERATION) acceleration.mul(MAX_ACCELERATION / size)
        physShip.applyWorldForceToBodyPos(Vector3d(acceleration).mul(physShip.mass))
    }

    /** Adds the push against VS2's drag, along the look only, so a strafe keeps its drag. MAX_ACCELERATION still limits the sum. */
    @OptIn(GameTickOnly::class)
    private fun cancelDrag(physShip: PhysShip) {
        // Kept, as each read of it searches the ship's listeners. A reload makes a new flight too.
        val controller = dragController ?: (physShip as? VsiPhysShip)?.dragController?.also { dragController = it } ?: return
        val side = if (forward > 0.0) 1.0 else -1.0
        val level = levelPart(lookY) * side
        val x = headingX * level
        val y = lookY * side
        val z = headingZ * level
        val push = dragPush(controller.getDragForce(), physShip.mass, x, y, z, MAX_ACCELERATION)
        acceleration.add(x * push, y * push, z * push)
    }

    // Quaternion PD toward the wanted turn with no roll; R·I·R⁻¹ makes the response the same about every axis (VMod Physgun).
    private fun steer(physShip: PhysShip) {
        val rotation = physShip.transform.shipToWorldRotation
        val sway = bobWeight * BOB_SWAY * sin(BOB_OMEGA * bobTime + BOB_SWAY_PHASE)
        if (ridden) {
            keptX = headingX
            keptZ = headingZ
            steering.aim(keptX, keptZ, lookY, sway, bank)
        } else {
            // Near vertical the front swings past the pole, and its horizontal part can point backward.
            steering.frontOf(rotation, front)
            val horizontal = sqrt(front.x * front.x + front.z * front.z)
            if (horizontal > MIN_HORIZONTAL) {
                keptX = front.x / horizontal
                keptZ = front.z / horizontal
            }
            steering.aim(keptX, keptZ, 0.0, sway, bank)
        }
        steering.turn(rotation, physShip.angularVelocity, turnStiffness, turnDamping, acceleration)
        val torque = Vector3d()
        rotation.transformInverse(acceleration, torque)
        physShip.momentOfInertia.transform(torque)
        rotation.transform(torque)
        physShip.applyWorldTorque(torque)
    }

    companion object {
        /**
         * Blocks a second by Goodspeed level. A sprinting player makes 5.6; a firework elytra tops out near 33.5. Only
         * Goodspeed III passes it, as the user asked.
         */
        private val SPEEDS = doubleArrayOf(14.0, 18.0, 24.0, 36.0)
        /** The forward input of a key held down: vanilla sends it after it multiplies it by this. */
        private const val FULL_KEY = 0.98
        private const val CLIMB_SPEED = 6.0
        private const val RESPONSE_SECONDS = 0.4
        private const val MAX_ACCELERATION = 25.0
        /** By Agility level. Damping is 2·√stiffness, critical, so a stiffer turn does not overshoot. */
        private val TURN_STIFFNESS = doubleArrayOf(30.0, 50.0, 75.0)
        private val TURN_DAMPING = doubleArrayOf(11.0, 14.1, 17.3)
        private const val STALE_TICKS = 2
        /** Bank in radians per rad/s of turn, for a strafe at full input, the most it leans (about 18 degrees), and its ease. */
        private const val BANK_PER_TURN = 0.35
        private const val BANK_STRAFE = 0.17
        private const val BANK_MAX = 0.31
        private const val BANK_EASE_SECONDS = 0.3
        /** Unridden settle over the ground: per second of height error, and at most this many blocks a second. */
        private const val SETTLE_GAIN = 1.0
        private const val SETTLE_SPEED = 0.75
        // Idle bob, as the pose preview: 0.5 Hz, the broom up and down by BOB_HEIGHT blocks, its nose by about 1 degree.
        private const val BOB_PERIOD = 2.0
        private const val BOB_OMEGA = 2.0 * PI / BOB_PERIOD
        private const val BOB_HEIGHT = 0.1
        private const val BOB_SWAY = 0.0175
        private const val BOB_SWAY_PHASE = 0.8
        /** Blocks a second where the bob has faded out, and how fast it fades. */
        private const val BOB_FADE_SPEED = 1.5
        private const val BOB_FADE_SECONDS = 0.4
        /** An unridden broom within about 12 degrees of vertical keeps its last heading. */
        private const val MIN_HORIZONTAL = 0.2
        private const val NEVER = Int.MIN_VALUE / 2
    }
}

/**
 * Game thread, each tick: VS2 makes a new drag controller at each load. Lift pushes a tilted light broom off the rider's
 * look faster than it can steer. Drag stays.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
internal fun LoadedServerShip.turnOffLift() {
    dragController?.disableLift()
}
