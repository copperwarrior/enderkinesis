package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import net.minecraft.client.model.HumanoidModel
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.util.Mth
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.HumanoidArm
import net.minecraft.world.entity.LivingEntity
import org.joml.Quaternionf
import org.joml.Vector3d
import org.joml.Vector3f
import org.shipwrights.enderkinesis.broomstick.BroomstickSeat
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.core.api.util.GameTickOnly
import kotlin.math.acos
import kotlin.math.asin

/**
 * Rider poses on a broomstick, from the preview (artifact H1fq1QzzzDraHPJQ2Ty5vP): the pilot sits upright when the broom
 * holds still (B) and astride, leaning in, when it moves (A); a second passenger sits side-saddle (D).
 * HumanoidModelBroomstickPoseMixin calls [apply] at the end of setupAnim. Render thread only.
 *
 * The preview faces +z with y up and right at -x; model space faces -z with y down. So pitch keeps its sign, and yaw and
 * roll change sign. The preview pivots the body at the hips; the model pivots it at the neck, so the neck, the arms and
 * the head move with the body.
 */
object BroomstickPose {

    // Angles in degrees, preview signs: body pitch/yaw, arms and legs pitch/yaw/roll (right then left). A gripping arm
    // takes its pitch and roll from the handle (place), not from these rows.
    private val STILL = floatArrayOf(5f, 0f, -40f, 0f, 10f, -5f, 0f, 8f, -15f, 0f, -10f, -15f, 0f, 10f)
    private val MOVING = floatArrayOf(30f, 0f, -40f, 0f, 18f, -40f, 0f, -18f, 50f, 0f, -15f, 50f, 0f, 15f)
    // Side-saddle body yaw is -50, not the preview's -70: with less twist the torso stays over the legs.
    private val SIDE_SADDLE = floatArrayOf(5f, -50f, -40f, 0f, 15f, 0f, 0f, 6f, -30f, 0f, 0f, -30f, 0f, 0f)

    private const val HIP_Y = 12f
    private const val NECK = 12f
    private const val SHOULDER_DROP = 2f
    private const val SHOULDER_X = 5f
    private const val LEG_X = 1.9f
    /** The handle top is about one model pixel under the hips, and a hand closes about 11 pixels from the shoulder. */
    private const val HANDLE_BELOW_HIPS = 1f
    private const val ARM_REACH = 11f
    // The preview's slow body roll: 1.5 degrees at a quarter hertz (ticks: 20 per second).
    private const val ROLL_DEGREES = 1.5f
    private const val ROLL_RADIANS_PER_TICK = Mth.PI * 0.5f / 20f

    // Render thread only: one pose, blended, and the scratch of applyRiderTurn.
    private val pose = FloatArray(STILL.size)
    private val shift = Vector3d()
    private val tilt = Quaternionf()
    private val eye = Vector3f()
    private val probe = Vector3d()
    private val cursor = BlockPos.MutableBlockPos()
    private val head = RiderHead()
    // The rider that [head] is for, from its setupAnim to the end of its render.
    private var headOf: LivingEntity? = null

    /** The eye over the hips in the body frame: the player's 1.62 eye height less the 0.703 hip height. */
    private const val EYE_ABOVE_HIPS = 1.62f - 12f * 0.9375f / 16f
    private const val CLIP_STEPS = 8
    private const val EYE_CLEARANCE = 0.05
    private const val MIN_EYE = 1.0e-3

    /** The player's hips over its feet, in blocks (12 model pixels at the 0.9375 player scale). */
    private const val HIP_ABOVE_FEET = 12.0 * 0.9375 / 16.0

    /**
     * CameraBroomstickMixin: moves the camera point ([out] holds it on entry) with the rider. It takes the broom's
     * render shift this frame and, in first person, the pose's forward lean and the broom's pitch and roll about the
     * hips, as [applyRiderTurn] and [apply] place the head. Only the place changes; the view does not roll.
     */
    @JvmStatic
    fun moveCamera(entity: Entity, partialTick: Float, firstPerson: Boolean, out: Vector3d): Boolean {
        val seat = entity.vehicle as? BroomstickSeat ?: return false
        if (!seat.renderPose(partialTick, shift, tilt)) return false
        if (!firstPerson || entity !is LivingEntity) {
            out.add(shift)
            return true
        }
        val hipX = Mth.lerp(partialTick.toDouble(), entity.xo, entity.x) + shift.x
        val hipY = Mth.lerp(partialTick.toDouble(), entity.yo, entity.y) + shift.y + HIP_ABOVE_FEET
        val hipZ = Mth.lerp(partialTick.toDouble(), entity.zo, entity.z) + shift.z
        // The drawn head's eye, from the hips in the body's frame: so the look direction never moves it.
        val yaw = Mth.rotLerp(partialTick, entity.yBodyRotO, entity.yBodyRot) * Mth.DEG_TO_RAD
        val lean = bodyPitch(seat, entity, partialTick)
        val forward = EYE_ABOVE_HIPS * Mth.sin(lean)
        eye.set(-Mth.sin(yaw) * forward, EYE_ABOVE_HIPS * Mth.cos(lean), Mth.cos(yaw) * forward)
        tilt.transform(eye)
        val keep = clearPart(entity, seat, hipX, hipY, hipZ)
        out.set(hipX + eye.x * keep, hipY + eye.y * keep, hipZ + eye.z * keep)
        return true
    }

    /**
     * The part of [eye] from the hips that is clear of world and broomstick blocks, as vanilla keeps the third-person
     * camera out of blocks. It stops [EYE_CLEARANCE] before the first solid sample.
     */
    @Suppress("LongParameterList") // The hips as plain doubles, to avoid allocation.
    @OptIn(GameTickOnly::class) // Render thread, which is the client's game thread.
    private fun clearPart(entity: Entity, seat: BroomstickSeat, hipX: Double, hipY: Double, hipZ: Double): Double {
        val length = eye.length().toDouble()
        if (length < MIN_EYE) return 1.0
        val ship = seat.clientShip()
        for (i in 1..CLIP_STEPS) {
            val t = i.toDouble() / CLIP_STEPS
            val px = hipX + eye.x * t
            val py = hipY + eye.y * t
            val pz = hipZ + eye.z * t
            if (solidAt(entity, px, py, pz) || (ship != null && solidInShip(entity, ship, px, py, pz))) {
                return ((i - 1).toDouble() / CLIP_STEPS - EYE_CLEARANCE / length).coerceAtLeast(0.0)
            }
        }
        return 1.0
    }

    @OptIn(GameTickOnly::class) // Render thread, which is the client's game thread.
    private fun solidInShip(entity: Entity, ship: ClientShip, x: Double, y: Double, z: Double): Boolean {
        probe.set(x, y, z)
        ship.renderTransform.worldToShip.transformPosition(probe)
        return solidAt(entity, probe.x, probe.y, probe.z)
    }

    /** True when (x, y, z), in the world or in the shipyard, is inside the collision box of the block there. */
    private fun solidAt(entity: Entity, x: Double, y: Double, z: Double): Boolean {
        val level = entity.level()
        cursor.set(x, y, z)
        if (!level.isLoaded(cursor)) return false
        val shape = level.getBlockState(cursor).getCollisionShape(level, cursor)
        if (shape.isEmpty) return false
        val lx = x - cursor.x
        val ly = y - cursor.y
        val lz = z - cursor.z
        return lx >= shape.min(Direction.Axis.X) && lx <= shape.max(Direction.Axis.X) &&
            ly >= shape.min(Direction.Axis.Y) && ly <= shape.max(Direction.Axis.Y) &&
            lz >= shape.min(Direction.Axis.Z) && lz <= shape.max(Direction.Axis.Z)
    }

    /** The pose's body pitch for [entity] this frame, in radians (forward is positive). */
    private fun bodyPitch(seat: BroomstickSeat, entity: Entity, partialTick: Float): Float {
        if (!seat.isPilot(entity)) return rad(SIDE_SADDLE[0])
        val k = seat.moveBlend(partialTick)
        return rad(STILL[0] + (MOVING[0] - STILL[0]) * k)
    }

    /**
     * LivingEntityRendererBroomstickMixin, before the body turn: the rider follows the broom's render transform this
     * frame, so it does not lag the broom, and it pitches and rolls with the broom about its hips.
     */
    @JvmStatic
    fun applyRiderTurn(entity: LivingEntity, poseStack: PoseStack, partialTick: Float) {
        val seat = entity.vehicle as? BroomstickSeat ?: return
        if (!seat.renderPose(partialTick, shift, tilt)) return
        poseStack.translate(shift.x, shift.y + HIP_ABOVE_FEET, shift.z)
        poseStack.mulPose(tilt)
        poseStack.translate(0.0, -HIP_ABOVE_FEET, 0.0)
    }

    /**
     * LivingEntityRendererBroomstickMixin, before the model is posed: null when [entity] is not on a broomstick, else the
     * head turn that takes out the tilt of [applyRiderTurn], so the drawn head points where the rider looks.
     */
    @JvmStatic
    fun untiltHead(entity: LivingEntity, partialTick: Float, netHeadYaw: Float, headPitch: Float): RiderHead? {
        val seat = entity.vehicle as? BroomstickSeat ?: return null
        if (!seat.renderPose(partialTick, shift, tilt)) return null
        val yaw = if (seat.isPilot(entity)) pilotHeadYaw(netHeadYaw) else netHeadYaw
        head.set(tilt, Mth.rotLerp(partialTick, entity.yBodyRotO, entity.yBodyRot), yaw, headPitch)
        headOf = entity
        return head
    }

    /** The head turn of [entity], for the layers of its render, or null. */
    @JvmStatic
    fun headOf(entity: Entity): RiderHead? = if (headOf === entity) head else null

    @JvmStatic
    fun endRender() {
        headOf = null
    }

    /** [ageInTicks] is 0 for the first-person hand, which keeps its vanilla arm. True when it rolled the model's head. */
    @JvmStatic
    fun apply(model: HumanoidModel<*>, entity: LivingEntity, ageInTicks: Float): Boolean {
        val seat = entity.vehicle as? BroomstickSeat ?: return false
        if (ageInTicks == 0f) return false
        val rolls = headOf === entity
        if (rolls) {
            model.head.xRot = head.xRot
            model.head.yRot = head.yRot
            model.head.zRot = head.zRot
        }
        val partial = ageInTicks - entity.tickCount
        if (seat.isPilot(entity)) {
            val k = seat.moveBlend(partial)
            for (i in pose.indices) pose[i] = STILL[i] + (MOVING[i] - STILL[i]) * k
        } else {
            System.arraycopy(SIDE_SADDLE, 0, pose, 0, pose.size)
        }
        val roll = Mth.sin(ageInTicks * ROLL_RADIANS_PER_TICK) * ROLL_DEGREES * Mth.DEG_TO_RAD
        place(model, entity, roll, seat.isPilot(entity))
        return rolls
    }

    private fun place(model: HumanoidModel<*>, entity: LivingEntity, roll: Float, pilot: Boolean) {
        val pitch = rad(pose[0])
        val yaw = -rad(pose[1])
        val cosP = Mth.cos(pitch)
        val sinP = Mth.sin(pitch)
        val cosY = Mth.cos(yaw)
        val sinY = Mth.sin(yaw)
        // An offset (x, y, 0) from the hips turns by the body pitch about x, then by its yaw about y.
        val neckY = -NECK
        model.body.place(turnedX(0f, neckY, sinP, cosY, sinY), HIP_Y + neckY * cosP, turnedZ(0f, neckY, sinP, cosY, sinY), pitch, yaw, -roll)
        model.head.x = model.body.x
        model.head.y = model.body.y
        model.head.z = model.body.z
        model.hat.copyFrom(model.head)
        val shoulderY = -NECK + SHOULDER_DROP
        // An open hand grips the handle; a hand that holds an item keeps vanilla's arm (item hold, bow, swing) and only
        // moves to the turned shoulder. The grip pitch reaches the hand down to the handle from where the shoulder is.
        val grip = -acos((((NECK - SHOULDER_DROP) * cosP + HANDLE_BELOW_HIPS) / ARM_REACH).coerceIn(0f, 1f))
        // A pilot's handle runs forward under its middle, so the hands swing in to it; side-saddle, it runs under the hands.
        val gripRoll = if (pilot) asin(SHOULDER_X / ARM_REACH) else 0f
        val rightItem = if (entity.mainArm == HumanoidArm.RIGHT) entity.mainHandItem else entity.offhandItem
        val leftItem = if (entity.mainArm == HumanoidArm.RIGHT) entity.offhandItem else entity.mainHandItem
        val rightX = turnedX(-SHOULDER_X, shoulderY, sinP, cosY, sinY)
        val rightZ = turnedZ(-SHOULDER_X, shoulderY, sinP, cosY, sinY)
        val leftX = turnedX(SHOULDER_X, shoulderY, sinP, cosY, sinY)
        val leftZ = turnedZ(SHOULDER_X, shoulderY, sinP, cosY, sinY)
        val shoulderHeight = HIP_Y + shoulderY * cosP
        if (rightItem.isEmpty) {
            model.rightArm.place(rightX, shoulderHeight, rightZ, grip, yaw - rad(pose[3]), -gripRoll)
        } else {
            model.rightArm.x = rightX
            model.rightArm.y = shoulderHeight
            model.rightArm.z = rightZ
        }
        // The left grip mirrors the right one, so both hands meet on the handle.
        if (leftItem.isEmpty) {
            model.leftArm.place(leftX, shoulderHeight, leftZ, grip, yaw + rad(pose[3]), gripRoll)
        } else {
            model.leftArm.x = leftX
            model.leftArm.y = shoulderHeight
            model.leftArm.z = leftZ
        }
        // The hips turn with the body, so the legs stay under it; the legs keep their own heading (a twist at the hips).
        model.rightLeg.place(-LEG_X * cosY, HIP_Y, LEG_X * sinY, rad(pose[8]), -rad(pose[9]), -rad(pose[10]))
        model.leftLeg.place(LEG_X * cosY, HIP_Y, -LEG_X * sinY, rad(pose[11]), -rad(pose[12]), -rad(pose[13]))
    }

    private fun rad(degrees: Float): Float = degrees * Mth.DEG_TO_RAD

    private fun turnedX(x: Float, y: Float, sinP: Float, cosY: Float, sinY: Float): Float = x * cosY + y * sinP * sinY

    private fun turnedZ(x: Float, y: Float, sinP: Float, cosY: Float, sinY: Float): Float = -x * sinY + y * sinP * cosY

    /** Pivot in model pixels, angles in radians. */
    @Suppress("LongParameterList") // One model part's pivot and turn, as plain floats.
    private fun ModelPart.place(px: Float, py: Float, pz: Float, xr: Float, yr: Float, zr: Float) {
        x = px
        y = py
        z = pz
        xRot = xr
        yRot = yr
        zRot = zr
    }
}
