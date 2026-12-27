package org.shipwrights.enderkinesis.broomstick

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket
import net.minecraft.network.syncher.EntityDataAccessor
import net.minecraft.network.syncher.EntityDataSerializers
import net.minecraft.network.syncher.SynchedEntityData
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.Mth
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.animal.Animal
import net.minecraft.world.level.Level
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.joml.Quaternionf
import org.joml.Vector3f
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.getShipManagingPos
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * The rider's seat on a broomstick. It stays in the world and follows a shipyard point of the ship. A seat in the
 * shipyard makes VS2 turn the rider's camera with the ship, and the broomstick turns to the camera.
 */
class BroomstickSeat(type: EntityType<BroomstickSeat>, level: Level) : Entity(type, level) {

    private val anchor = Vector3d()
    // The broomstick's tail direction in the world, refreshed each tick for the sidecar passenger.
    private val tail = Vector3d()
    // The broomstick's right side in the world, refreshed with [tail].
    private val right = Vector3d()

    // Render thread only: scratch for renderPose.
    private val renderRight = Vector3d()
    private val yawOnly = Quaternionf()

    // Server only: the ship is on its way to another level, and the riders wait here for it.
    private var heldForJump = false

    /** Server only: the view that the pilot's free look steers by, or NaN. */
    var heldYaw = Float.NaN
        private set
    var heldPitch = 0f
        private set
    val holdsView: Boolean get() = !heldYaw.isNaN()

    // Client only: whether this seat is in CLIENT_SEATS.
    private var followed = false

    // Client only: the moving/still state of the rider pose, with hysteresis.
    private var moving = false
    private var moveBlend = 0f
    private var moveBlendO = 0f

    init {
        noPhysics = true
        blocksBuilding = false
    }

    /** The seat point in the shipyard. */
    fun setAnchor(shipyard: Vector3d) {
        val block = BlockPos.containing(shipyard.x, shipyard.y, shipyard.z)
        entityData.set(DATA_BLOCK, block)
        entityData.set(DATA_FRACTION, Vector3f((shipyard.x - block.x).toFloat(), (shipyard.y - block.y).toFloat(), (shipyard.z - block.z).toFloat()))
    }

    val anchorBlock: BlockPos get() = entityData.get(DATA_BLOCK)

    /** Riders the seat takes: 1, or 2 with Sidecar. [tail] is the hay-bale end in ship axes. */
    fun setLayout(capacity: Int, tail: Direction) {
        entityData.set(DATA_CAPACITY, capacity.coerceIn(1, MAX_CAPACITY).toByte())
        entityData.set(DATA_TAIL, tail)
    }

    override fun canAddPassenger(passenger: Entity): Boolean = passengers.size < entityData.get(DATA_CAPACITY)

    /** True when [entity] is the first passenger, who steers (as in a vanilla boat). */
    fun isPilot(entity: Entity): Boolean = passengers.firstOrNull() === entity

    /**
     * Client, render thread: puts in [shift] the seat point by the ship's render transform this frame minus the seat's
     * interpolated position, and in [tilt] the ship's turn without its heading (its pitch and roll). False with no ship.
     */
    @OptIn(GameTickOnly::class) // The client's game thread is the render thread, where this runs.
    fun renderPose(partialTick: Float, shift: Vector3d, tilt: Quaternionf): Boolean {
        val ship = level().getShipManagingPos(anchorBlock) as? ClientShip ?: return false
        val render = ship.renderTransform
        val block = anchorBlock
        val fraction = entityData.get(DATA_FRACTION)
        shift.set(block.x + fraction.x().toDouble(), block.y + fraction.y().toDouble(), block.z + fraction.z().toDouble())
        render.shipToWorld.transformPosition(shift)
        shift.sub(Mth.lerp(partialTick.toDouble(), xo, x), Mth.lerp(partialTick.toDouble(), yo, y), Mth.lerp(partialTick.toDouble(), zo, z))
        val rotation = render.shipToWorldRotation
        val step = entityData.get(DATA_TAIL)
        // The tilt is the turn with the heading taken out.
        rotation.transform(shipRight(step, renderRight))
        val heading = atan2(renderRight.z, -renderRight.x) - atan2(-step.stepX.toDouble(), -step.stepZ.toDouble())
        tilt.set(rotation.x().toFloat(), rotation.y().toFloat(), rotation.z().toFloat(), rotation.w().toFloat())
            .mul(yawOnly.rotationY(-heading.toFloat()))
        return true
    }

    /** Client: the ship this seat sits on, or null. */
    @OptIn(GameTickOnly::class) // Called on the client's game (render) thread.
    fun clientShip(): ClientShip? = level().getShipManagingPos(anchorBlock) as? ClientShip

    /** Client: 0 when the broomstick holds still, 1 when it moves, eased over [BLEND_TICKS]. */
    fun moveBlend(partialTick: Float): Float {
        val t = moveBlendO + (moveBlend - moveBlendO) * partialTick
        return t * t * (3f - 2f * t)
    }

    // As vanilla Boat.positionRider: alone at the centre; with two, the first 0.2 forward and the second 0.6 back.
    // The pilot sits astride and faces the lamp; a second passenger sits side-saddle, turned 90 degrees to the left.
    override fun positionRider(passenger: Entity, callback: Entity.MoveFunction) {
        val index = passengers.indexOf(passenger)
        if (index < 0) return
        val sideSaddle = index > 0
        var forward = (if (sideSaddle) SIDE_HIP_Z else PILOT_HIP_Z) * MODEL_PIXEL
        if (passengers.size > 1) {
            forward += if (index == 0) FRONT_SEAT else BACK_SEAT
            if (passenger is Animal) forward += ANIMAL_SHIFT
        }
        val up = (if (sideSaddle) SIDE_HIP_HEIGHT else PILOT_HIP_HEIGHT) * MODEL_PIXEL - HIP_ABOVE_FEET
        // The tail points back, so a forward offset goes against it.
        callback.accept(passenger, x - tail.x * forward, y - tail.y * forward + up, z - tail.z * forward)
        if (passenger is LivingEntity && right.lengthSquared() > 0.0) {
            // Minecraft yaw of the heading (right.z, -right.x): atan2(-x, z) of that vector.
            val broomYaw = Math.toDegrees(atan2(-right.z, -right.x)).toFloat()
            passenger.yBodyRot = if (sideSaddle) broomYaw - SIDE_SADDLE_TURN else broomYaw
        }
    }

    override fun defineSynchedData() {
        entityData.define(DATA_BLOCK, BlockPos.ZERO)
        entityData.define(DATA_FRACTION, Vector3f())
        entityData.define(DATA_CAPACITY, 1.toByte())
        entityData.define(DATA_TAIL, Direction.WEST)
    }

    override fun tick() {
        super.tick()
        if (level().isClientSide) {
            // VS2 moves the client's ships after the entities tick, so the seat follows then (afterClientTick).
            if (!followed) {
                CLIENT_SEATS.add(this)
                followed = true
            }
            return
        }
        if (passengers.isEmpty() || !(heldForJump || follow())) discard()
    }

    /** Server: keeps the riders on this seat, in place and with no dismount sound, while the ship is in no level. */
    fun holdForJump() {
        heldForJump = true
    }

    /** Server: a seat that still has riders is a plain seat again, and lets them go if its ship has left. */
    fun endJumpHold() {
        heldForJump = false
        if (passengers.isEmpty()) discard()
    }

    /** Puts the seat on its ship's current transform. False when the ship is not here. */
    private fun follow(): Boolean {
        val ship = level().getShipManagingPos(anchorBlock) ?: return false
        val block = anchorBlock
        val fraction = entityData.get(DATA_FRACTION)
        anchor.set(block.x + fraction.x().toDouble(), block.y + fraction.y().toDouble(), block.z + fraction.z().toDouble())
        ship.transform.shipToWorld.transformPosition(anchor)
        setPos(anchor.x, anchor.y, anchor.z)
        val step = entityData.get(DATA_TAIL)
        ship.transform.shipToWorldRotation.transform(tail.set(step.stepX.toDouble(), step.stepY.toDouble(), step.stepZ.toDouble()))
        ship.transform.shipToWorldRotation.transform(shipRight(step, right))
        return true
    }

    // The heading comes from the right side, which stays near level at each pitch; the tail has no heading at vertical.
    private fun shipRight(tail: Direction, out: Vector3d): Vector3d = out.set(tail.stepZ.toDouble(), 0.0, -tail.stepX.toDouble())

    private fun updateMoveBlend() {
        val dx = x - xo
        val dy = y - yo
        val dz = z - zo
        val speed = sqrt(dx * dx + dy * dy + dz * dz) * TICKS_PER_SECOND
        moving = if (moving) speed > STILL_SPEED else speed > MOVING_SPEED
        moveBlendO = moveBlend
        moveBlend = (moveBlend + if (moving) 1f / BLEND_TICKS else -1f / BLEND_TICKS).coerceIn(0f, 1f)
    }

    // The client places the seat from the ship each tick; server moves would drag it a tick behind.
    override fun lerpTo(x: Double, y: Double, z: Double, yRot: Float, xRot: Float, steps: Int, teleport: Boolean) {}

    // For vanilla callers; positionRider places each rider by its pose.
    override fun getPassengersRidingOffset(): Double = PILOT_HIP_HEIGHT * MODEL_PIXEL - HIP_ABOVE_FEET + PLAYER_RIDING_OFFSET

    /** Where the pilot's feet are, but for the small shift along the broomstick. */
    fun pilotFeet(): Vec3 = Vec3(x, y + PILOT_HIP_HEIGHT * MODEL_PIXEL - HIP_ABOVE_FEET, z)

    fun holdView(yaw: Float, pitch: Float) {
        heldYaw = yaw
        heldPitch = pitch
    }

    fun releaseView() {
        heldYaw = Float.NaN
    }

    override fun removePassenger(passenger: Entity) {
        if (isPilot(passenger)) releaseView()
        val pilot = isPilot(passenger)
        super.removePassenger(passenger)
        if (heldForJump) return
        val server = level() as? ServerLevel ?: return
        // It plays the dismount sound at the end of the tick, if the rider has not left for another dimension.
        BroomstickTravel.onLeave(this, server, passenger, pilot)
    }

    // A seat lives only while ridden; the next right click makes a new one.
    override fun shouldBeSaved(): Boolean = false

    override fun readAdditionalSaveData(tag: CompoundTag) {}

    override fun addAdditionalSaveData(tag: CompoundTag) {}

    override fun getAddEntityPacket(): Packet<ClientGamePacketListener> = ClientboundAddEntityPacket(this)

    companion object {
        const val ID_PATH = "broomstick_seat"

        // Client thread only: the client's seats, so they can follow their ships after VS2 moves them.
        private val CLIENT_SEATS = ArrayList<BroomstickSeat>()

        /**
         * Called by MinecraftBroomstickSeatMixin at the end of the client tick, after VS2 has moved the ships. The seats
         * and their riders take the new ship transform, so their tick positions (and hit boxes) agree with the
         * interpolation VS2 draws the ship by: from the last tick's transform to this one.
         */
        @JvmStatic
        fun afterClientTick(level: Level?) {
            for (i in CLIENT_SEATS.size - 1 downTo 0) {
                val seat = CLIENT_SEATS[i]
                // The client never removes the entities of a level it has left.
                if (seat.isRemoved || seat.level() !== level) {
                    seat.followed = false
                    CLIENT_SEATS.removeAt(i)
                    continue
                }
                if (!seat.follow()) continue
                seat.updateMoveBlend()
                for (passenger in seat.passengers) seat.positionRider(passenger)
            }
        }

        /** The client left its world. */
        fun clearClient() = CLIENT_SEATS.clear()

        private val DATA_BLOCK: EntityDataAccessor<BlockPos> =
            SynchedEntityData.defineId(BroomstickSeat::class.java, EntityDataSerializers.BLOCK_POS)
        private val DATA_FRACTION: EntityDataAccessor<Vector3f> =
            SynchedEntityData.defineId(BroomstickSeat::class.java, EntityDataSerializers.VECTOR3)
        private val DATA_CAPACITY: EntityDataAccessor<Byte> =
            SynchedEntityData.defineId(BroomstickSeat::class.java, EntityDataSerializers.BYTE)
        private val DATA_TAIL: EntityDataAccessor<Direction> =
            SynchedEntityData.defineId(BroomstickSeat::class.java, EntityDataSerializers.DIRECTION)
        private const val MAX_CAPACITY = 2
        /** One pixel of the player model in blocks: the player renderer draws the model at 0.9375. */
        private const val MODEL_PIXEL = 0.9375 / 16.0
        /** The player's hips are 12 model pixels over its feet. */
        private const val HIP_ABOVE_FEET = 12.0 * MODEL_PIXEL
        private const val PLAYER_RIDING_OFFSET = 0.35
        // Seat rows of the pose preview (artifact H1fq1QzzzDraHPJQ2Ty5vP): hip height over the broom top and hip place along
        // the broom, in model pixels.
        private const val PILOT_HIP_HEIGHT = 1.0
        private const val PILOT_HIP_Z = -3.0
        private const val SIDE_HIP_HEIGHT = 1.0
        private const val SIDE_HIP_Z = -1.0
        private const val SIDE_SADDLE_TURN = 90f
        private const val TICKS_PER_SECOND = 20.0
        /** Blocks a second: the pose goes to "moving" over the first and back to "still" under the second. */
        private const val MOVING_SPEED = 2.0
        private const val STILL_SPEED = 1.0
        /** 0.4 s, as in the preview. */
        private const val BLEND_TICKS = 8f
        private const val FRONT_SEAT = 0.2
        private const val BACK_SEAT = -0.6
        private const val ANIMAL_SHIFT = 0.2
    }
}
