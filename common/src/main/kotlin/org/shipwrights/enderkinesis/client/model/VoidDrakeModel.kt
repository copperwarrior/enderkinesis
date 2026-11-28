package org.shipwrights.enderkinesis.client.model

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.client.animation.AnimationDefinition
import net.minecraft.client.animation.KeyframeAnimations
import net.minecraft.client.model.geom.ModelLayerLocation
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.PartPose
import net.minecraft.client.model.geom.builders.CubeDeformation
import net.minecraft.client.model.geom.builders.CubeListBuilder
import net.minecraft.client.model.geom.builders.LayerDefinition
import net.minecraft.client.model.geom.builders.MeshDefinition
import net.minecraft.client.renderer.RenderType
import net.minecraft.util.Mth
import org.joml.Matrix3f
import org.joml.Quaternionf
import org.joml.Vector3f
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.client.VoidDrakePartLight
import org.shipwrights.enderkinesis.entity.VoidDrakeAction
import org.shipwrights.enderkinesis.entity.VoidDrakeAim
import org.shipwrights.enderkinesis.entity.VoidDrakeAimAngles
import org.shipwrights.enderkinesis.entity.VoidDrakeEntity
import org.shipwrights.enderkinesis.util.MILLIS_PER_TICK

/**
 * Generated from `void_drake.bbmodel`. The clips add scaled offsets onto the rest pose, so weights that sum to 1 are a
 * linear pose blend: fly, sit, walk and stand cross-fade, and a one-shot takes a ramped share of every weight.
 */
class VoidDrakeModel(private val bakedRoot: ModelPart) :
    // Culled, unlike the default no-cull cutout: the zero-thick membranes, horns, fins and eyes would draw both
    // coplanar faces with different box UVs and z-fight. Model.renderType is final, so it goes through the constructor.
    CachedHierarchicalModel<VoidDrakeEntity>({ RenderType.entityCutout(it) }) {

    override fun root(): ModelPart = bakedRoot

    private val body = bakedRoot.getChild("body")
    private val upper2 = body.getChild("upper2")
    private val upper = upper2.getChild("upper")
    private val neck = upper.getChild("neck")
    private val head = neck.getChild("head")
    private val jaw = head.getChild("jaw")
    private val eyes = arrayOf(jaw.getChild("eye_left"), jaw.getChild("eye_right"), jaw.getChild("eye_front"))
    private val jawChain = arrayOf(body, upper2, upper, neck, head, jaw)
    private val aim = VoidDrakeAimAngles()
    private val jawTurn = Matrix3f()
    private val look = Vector3f()
    private val rollTurn = Matrix3f()
    private val flightTurn = Quaternionf()
    private val rollAngles = Vector3f()
    private val main = upper.getChild("main")
    private val tail = upper.getChild("tail")

    /** Set by the renderer; while active, the main pass lights the body and each of [litParts] at its own place. */
    var partLight: VoidDrakePartLight? = null

    // Parents first: a part still hidden while its parent draws is drawn on its own after it.
    private val litParts = arrayOf(neck, head, tail, main.getChild("right_wing"), main.getChild("left_wing"))
    private val litChains = arrayOf(
        arrayOf(bakedRoot, body, upper2, upper),
        arrayOf(bakedRoot, body, upper2, upper, neck),
        arrayOf(bakedRoot, body, upper2, upper),
        arrayOf(bakedRoot, body, upper2, upper, main),
        arrayOf(bakedRoot, body, upper2, upper, main),
    )
    /** Where each lit part samples its light: x, y, z in pixels in its own frame, near the middle of its boxes. */
    private val litPoints = floatArrayOf(0f, 0f, -2f, 0f, -2f, -6f, 0f, 0f, 6f, -6f, 0f, 5f, 6f, 0f, 5f)
    private val litShown = BooleanArray(litParts.size)
    /** Down to the torso box, whose frame origin is the body's middle. */
    private val bodyChain = arrayOf(bakedRoot, body, upper2, upper, main)

    override fun renderToBuffer(
        poseStack: PoseStack, buffer: VertexConsumer, packedLight: Int, packedOverlay: Int,
        red: Float, green: Float, blue: Float, alpha: Float,
    ) {
        val lights = partLight
        // Other passes, such as the emissive layer at full bright, keep their one light.
        if (lights == null || !lights.active || packedLight != lights.baseLight) {
            super.renderToBuffer(poseStack, buffer, packedLight, packedOverlay, red, green, blue, alpha)
            return
        }
        for (i in litParts.indices) {
            litShown[i] = litParts[i].visible
            litParts[i].visible = false
        }
        // The body too: vanilla lights it at the eye probe, which a breath glow at the mouth reaches.
        val bodyLight = litParts.size
        if (!lights.sampled) {
            poseStack.pushPose()
            for (part in bodyChain) part.translateAndRotate(poseStack)
            lights.parts[bodyLight] = lights.lightAt(poseStack.last().pose(), 0f, 0f, 0f)
            poseStack.popPose()
        }
        bakedRoot.render(poseStack, buffer, lights.parts[bodyLight], packedOverlay, red, green, blue, alpha)
        for (i in litParts.indices) {
            val part = litParts[i]
            part.visible = litShown[i]
            if (!part.visible) continue
            poseStack.pushPose()
            for (parent in litChains[i]) parent.translateAndRotate(poseStack)
            poseStack.pushPose()
            part.translateAndRotate(poseStack)
            if (!lights.sampled) {
                lights.parts[i] = lights.lightAt(poseStack.last().pose(), litPoints[i * 3], litPoints[i * 3 + 1], litPoints[i * 3 + 2])
            }
            poseStack.popPose()
            part.render(poseStack, buffer, lights.parts[i], packedOverlay, red, green, blue, alpha)
            poseStack.popPose()
        }
        lights.sampled = true
    }

    override fun setupAnim(
        entity: VoidDrakeEntity, limbSwing: Float, limbSwingAmount: Float,
        ageInTicks: Float, netHeadYaw: Float, headPitch: Float,
    ) {
        resetAllParts()
        val partial = ageInTicks - entity.tickCount
        // A dead drake keeps the pose it died in while vanilla rolls it over.
        val clock = if (entity.deathTime > 0) ageInTicks - (entity.deathTime + partial) else ageInTicks
        val millis = (clock * MILLIS_PER_TICK).toLong()
        val overlay = playOverlay(entity, ageInTicks)
        val rest = 1f - overlay
        forEachBaseLoop(entity, partial, millis, limbSwing, limbSwingAmount, overlay) { clip, time, weight ->
            animate(clip, time, weight)
        }
        entity.aimAngles(partial, aim)
        // A breath run owns the head; every other look fades out under it instead of stacking.
        val lookShare = rest * (1f - entity.aimWeight(partial))
        neck.yRot += aim.neckYaw.toFloat() + netHeadYaw * Mth.DEG_TO_RAD * NECK_LOOK * lookShare
        neck.xRot += aim.neckPitch.toFloat()
        head.yRot += aim.headYaw.toFloat() + netHeadYaw * Mth.DEG_TO_RAD * (1f - NECK_LOOK) * lookShare
        head.xRot += aim.headPitch.toFloat() + headPitch * Mth.DEG_TO_RAD * HEAD_PITCH_LOOK * lookShare
        // Jaw-on look: the snout lifts part of the way and the head rolls the jaw underside to the target; the eyes do the rest.
        val under = entity.underWeight(partial) * lookShare
        neck.xRot -= UNDER_PITCH * NECK_LOOK * under
        head.xRot -= UNDER_PITCH * (1f - NECK_LOOK) * under
        if (under > MIN_WEIGHT) rollUnder(entity, partial, entity.underRollAngle(partial) * under)
        flinch(entity, partial)
        lookEyes(entity, partial)
    }

    /** Plays the shown one-shot at its eased weight: it blends in on start and out after the server ends it. */
    private fun playOverlay(entity: VoidDrakeEntity, ageInTicks: Float): Float {
        val clip = clipOf(entity.overlayAction) ?: return 0f
        val state = entity.actionState
        if (!state.isStarted) return 0f
        state.updateTime(ageInTicks, 1f)
        val weight = entity.overlayWeight(ageInTicks - entity.tickCount)
        animate(clip, state.accumulatedTime, weight)
        return weight
    }

    private fun animate(clip: AnimationDefinition, millis: Long, weight: Float) {
        if (weight > MIN_WEIGHT) KeyframeAnimations.animate(this, clip, millis, weight, ANIMATION_VECTOR_CACHE)
    }

    /**
     * Sets the eyes' goal from the look target's direction in the jaw frame, projected into the underside plane (X, Z),
     * then places each eye at its own eased offset. Head-on looks leave the real eyes to their wander.
     */
    private fun lookEyes(entity: VoidDrakeEntity, partial: Float) {
        if (lookInFrame(entity, partial, jawChain.size)) {
            val flat = Mth.sqrt(look.x * look.x + look.z * look.z)
            if (flat > MIN_FLAT) entity.setEyeGoal(look.x / flat, look.z / flat) else entity.setEyeGoal(0f, 0f)
        } else {
            entity.setEyeGoal(0f, 0f)
        }
        for (i in eyes.indices) {
            eyes[i].x += entity.eyeOffsetX(i, partial)
            eyes[i].z += entity.eyeOffsetZ(i, partial)
        }
    }

    /**
     * Sets [look] to the look target's direction in the frame of the first [parts] parts of [jawChain] (5 is the head,
     * 6 the jaw). False when there is no jaw-on look.
     */
    private fun lookInFrame(entity: VoidDrakeEntity, partial: Float, parts: Int): Boolean {
        val target = entity.lookTarget ?: return false
        if (!entity.looksUnder) return false
        val dx = Mth.lerp(partial.toDouble(), target.xo, target.x) - Mth.lerp(partial.toDouble(), entity.xo, entity.x)
        val dy = Mth.lerp(partial.toDouble(), target.yo, target.y) + target.eyeHeight -
            (Mth.lerp(partial.toDouble(), entity.yo, entity.y) + entity.eyeHeight)
        val dz = Mth.lerp(partial.toDouble(), target.zo, target.z) - Mth.lerp(partial.toDouble(), entity.zo, entity.z)
        // World to model axes: undo the renderer's turn by 180 - body yaw, then its x and y flip.
        val a = (Mth.rotLerp(partial, entity.yBodyRotO, entity.yBodyRot) - HALF_TURN_DEG) * Mth.DEG_TO_RAD
        val c = Mth.cos(a)
        val s = Mth.sin(a)
        val lx = dx.toFloat() * c + dz.toFloat() * s
        val lz = -dx.toFloat() * s + dz.toFloat() * c
        // The renderer turns the body by the flight turn after the yaw and before the flip; undo it too.
        look.set(lx, dy.toFloat(), lz)
        entity.flightTurn(partial, flightTurn).transformInverse(look)
        look.set(-look.x, -look.y, look.z)
        jawTurn.identity()
        for (i in 0 until parts) jawTurn.rotateZYX(jawChain[i].zRot, jawChain[i].yRot, jawChain[i].xRot)
        jawTurn.transformTranspose(look)
        return true
    }

    /**
     * Rolls the head, and the neck once the head's share is large, by [roll] about their own long axes. The goal for the
     * next tick is the roll that turns the jaw underside (head +Y) to the target, read before this frame's roll.
     */
    private fun rollUnder(entity: VoidDrakeEntity, partial: Float, roll: Float) {
        if (lookInFrame(entity, partial, HEAD_PARTS) && look.x * look.x + look.y * look.y > MIN_FLAT * MIN_FLAT) {
            entity.setUnderRollGoal(Mth.atan2(-look.x.toDouble(), look.y.toDouble()).toFloat())
        }
        val size = Math.abs(roll)
        val excess = Math.max(0f, size - HEAD_ROLL)
        val sign = Math.signum(roll)
        rollAboutLongAxis(neck, sign * excess * NECK_EXCESS_SHARE)
        rollAboutLongAxis(head, sign * (Math.min(size, HEAD_ROLL) + excess * (1f - NECK_EXCESS_SHARE)))
    }

    private fun rollAboutLongAxis(part: ModelPart, roll: Float) {
        if (roll == 0f) return
        VoidDrakeAim.rollEuler(part.xRot, part.yRot, part.zRot, roll, rollTurn, rollAngles)
        part.xRot = rollAngles.x
        part.yRot = rollAngles.y
        part.zRot = rollAngles.z
    }

    /** Hurt has no clip: the head and front pull back and settle over the hurt flash. */
    private fun flinch(entity: VoidDrakeEntity, partial: Float) {
        if (entity.hurtTime <= 0) return
        val f = Mth.clamp((entity.hurtTime - partial) / entity.hurtDuration, 0f, 1f)
        upper2.xRot -= FLINCH_BODY * f
        neck.xRot -= FLINCH_NECK * f
        head.xRot -= FLINCH_HEAD * f
    }

    companion object {
        /** The clip of one-shot [action], or null for none. */
        fun clipOf(action: VoidDrakeAction): AnimationDefinition? = when (action) {
            VoidDrakeAction.NONE -> null
            VoidDrakeAction.FLYING_BITE_LEFT -> VoidDrakeAnimations.flyingBiteLeft
            VoidDrakeAction.FLYING_BITE_RIGHT -> VoidDrakeAnimations.flyingBiteRight
            VoidDrakeAction.SITTING_BITE_LEFT -> VoidDrakeAnimations.sittingBiteLeft
            VoidDrakeAction.SITTING_BITE_RIGHT -> VoidDrakeAnimations.sittingBiteRight
            VoidDrakeAction.STANDING_YAWN -> VoidDrakeAnimations.standingIdle1
            VoidDrakeAction.STANDING_SNIFF -> VoidDrakeAnimations.standingIdle2
            VoidDrakeAction.STANDING_SCRATCH -> VoidDrakeAnimations.standingIdle3
            VoidDrakeAction.SITTING_HORN_TWITCH -> VoidDrakeAnimations.sittingIdle1
            VoidDrakeAction.SITTING_WING_RUFFLE -> VoidDrakeAnimations.sittingIdle2
            VoidDrakeAction.SITTING_LOOK_AROUND -> VoidDrakeAnimations.sittingIdle3
            VoidDrakeAction.BREATH -> VoidDrakeAnimations.sittingBreath
        }

        /**
         * Calls [layer] with each base loop, its clip time and its weight under a one-shot of weight [overlay]. The model
         * and the wing sound probe share it, so the sound follows the drawn wing.
         */
        inline fun forEachBaseLoop(
            entity: VoidDrakeEntity, partial: Float, millis: Long, limbSwing: Float, limbSwingAmount: Float, overlay: Float,
            layer: (AnimationDefinition, Long, Float) -> Unit,
        ) {
            val rest = 1f - overlay
            val fly = entity.flyWeight(partial)
            val ground = (1f - fly) * rest
            val sit = entity.sitWeight(partial)
            // Vanilla animateWalk: the stride runs on the walk position and fades in with the walk speed.
            val walk = walkWeight(limbSwingAmount)
            val rush = entity.rushWeight(partial)
            layer(VoidDrakeAnimations.flying, millis, fly * rest * (1f - rush))
            layer(VoidDrakeAnimations.flyingFast, millis, fly * rest * rush)
            layer(VoidDrakeAnimations.sitting, millis, ground * sit)
            layer(VoidDrakeAnimations.walking, walkMillis(limbSwing), ground * (1f - sit) * walk)
            layer(VoidDrakeAnimations.standing, millis, ground * (1f - sit) * (1f - walk))
        }

        /** The walk clip's share of the standing pose at walk speed [limbSwingAmount], as vanilla animateWalk scales it. */
        fun walkWeight(limbSwingAmount: Float): Float = Math.min(limbSwingAmount * WALK_WEIGHT_SCALE, 1f)

        /** The walk clip time at walk position [limbSwing], as vanilla animateWalk runs it. */
        fun walkMillis(limbSwing: Float): Long = (limbSwing * MILLIS_PER_TICK * WALK_TIME_SCALE).toLong()

        private val ANIMATION_VECTOR_CACHE = Vector3f()
        // The authored 1.5 s cycle at the follow walk (about 0.1 block a tick, walk speed 0.4): 50 ms / (0.4 * 50 ms).
        // Full weight from walk speed 0.4.
        private const val WALK_TIME_SCALE = 2.5f
        private const val WALK_WEIGHT_SCALE = 2.5f
        private const val MIN_WEIGHT = 1.0e-3f
        private const val NECK_LOOK = 0.4f
        private const val HEAD_PITCH_LOOK = 0.5f
        private const val FLINCH_BODY = 0.12f
        private const val FLINCH_NECK = 0.2f
        private const val FLINCH_HEAD = 0.35f
        private val UNDER_PITCH = 45f * Mth.DEG_TO_RAD
        /** The head alone rolls up to this; past it the neck takes [NECK_EXCESS_SHARE] of the rest. */
        private val HEAD_ROLL = 90f * Mth.DEG_TO_RAD
        private const val NECK_EXCESS_SHARE = 0.5f
        /** body, upper2, upper, neck, head. */
        private const val HEAD_PARTS = 5
        private const val HALF_TURN_DEG = 180f
        private const val MIN_FLAT = 1.0e-3f

        val LAYER_LOCATION: ModelLayerLocation =
            ModelLayerLocation(EnderkinesisMod.id(VoidDrakeEntity.ID_PATH), "main")

        @Suppress("LongMethod") // A Blockbench export: one statement for each model part.
        fun createBodyLayer(): LayerDefinition {
            val mesh = MeshDefinition()
            val root = mesh.root
            val body = root.addOrReplaceChild("body", CubeListBuilder.create(), PartPose.offset(0.0f, 14.0f, 0.0f))
            body.addOrReplaceChild("right_back_leg", CubeListBuilder.create().texOffs(0, 73).mirror().addBox(-2.0f, 0.0f, -2.0f, 4.0f, 10.0f, 4.0f, CubeDeformation(0.02f)).mirror(false), PartPose.offset(-3.0f, 0.0f, 5.0f))
            body.addOrReplaceChild("left_back_leg", CubeListBuilder.create().texOffs(0, 73).addBox(-2.0f, 0.0f, -2.0f, 4.0f, 10.0f, 4.0f, CubeDeformation(0.02f)), PartPose.offset(3.0f, 0.0f, 5.0f))
            body.addOrReplaceChild("right_front_leg", CubeListBuilder.create().texOffs(0, 73).mirror().addBox(-2.0f, 0.0f, -2.0f, 4.0f, 10.0f, 4.0f, CubeDeformation(0.02f)).mirror(false), PartPose.offset(-3.0f, 0.0f, -5.0f))
            body.addOrReplaceChild("left_front_leg", CubeListBuilder.create().texOffs(0, 73).addBox(-2.0f, 0.0f, -2.0f, 4.0f, 10.0f, 4.0f, CubeDeformation(0.02f)), PartPose.offset(3.0f, 0.0f, -5.0f))
            val upper2 = body.addOrReplaceChild("upper2", CubeListBuilder.create(), PartPose.offset(0.0f, -6.0f, 0.0f))
            val upper = upper2.addOrReplaceChild("upper", CubeListBuilder.create(), PartPose.offset(0.0f, 0.0f, 0.0f))
            val main = upper.addOrReplaceChild("main", CubeListBuilder.create().texOffs(0, 73).addBox(0.0f, -10.0f, -7.0f, 0.0f, 4.0f, 14.0f, CubeDeformation(0.0f)).texOffs(0, 37).addBox(-5.0f, -6.0f, -7.0f, 10.0f, 12.0f, 14.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, 0.0f, 0.0f))
            val backRightWing = main.addOrReplaceChild("back_right_wing", CubeListBuilder.create().texOffs(40, 49).addBox(-10.0f, 0.0f, 0.0f, 10.0f, 0.0f, 8.0f, CubeDeformation(0.02f)), PartPose.offset(-5.0f, -5.0f, 3.0f))
            backRightWing.addOrReplaceChild("back_right_wing_tip", CubeListBuilder.create().texOffs(40, 57).addBox(-10.0f, 0.0f, 0.0f, 10.0f, 0.0f, 8.0f, CubeDeformation(0.0f)), PartPose.offsetAndRotation(-10.0f, 0.0f, 0.0f, 0.0f, 0.3927f, 0.0f))
            val backLeftWing = main.addOrReplaceChild("back_left_wing", CubeListBuilder.create().texOffs(40, 49).mirror().addBox(0.0f, 0.0f, 0.0f, 10.0f, 0.0f, 8.0f, CubeDeformation(0.02f)).mirror(false), PartPose.offset(5.0f, -5.0f, 3.0f))
            backLeftWing.addOrReplaceChild("back_left_wing_tip", CubeListBuilder.create().texOffs(40, 57).mirror().addBox(0.0f, 0.0f, 0.0f, 10.0f, 0.0f, 8.0f, CubeDeformation(0.0f)).mirror(false), PartPose.offsetAndRotation(10.0f, 0.0f, 0.0f, 0.0f, -0.3927f, 0.0f))
            val rightWing = main.addOrReplaceChild("right_wing", CubeListBuilder.create().texOffs(12, 73).addBox(-12.0f, -1.0f, 0.0f, 14.0f, 2.0f, 2.0f, CubeDeformation(-0.02f)).texOffs(44, 35).addBox(-12.0f, 0.0f, 2.0f, 14.0f, 0.0f, 8.0f, CubeDeformation(0.02f)), PartPose.offsetAndRotation(-5.0f, -5.0f, -5.0f, 0.0f, -0.3927f, 0.0f))
            val rightWingTip = rightWing.addOrReplaceChild("right_wing_tip", CubeListBuilder.create().texOffs(26, 63).addBox(-10.0f, -1.0f, 0.0f, 10.0f, 2.0f, 2.0f, CubeDeformation(0.0f)), PartPose.offsetAndRotation(-12.0f, 0.0f, 0.0f, 0.0f, 0.3927f, 0.0f))
            rightWingTip.addOrReplaceChild("right_wing_flap", CubeListBuilder.create().texOffs(38, 27).addBox(-10.0f, 0.0f, 0.0f, 10.0f, 0.0f, 8.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, 0.0f, 2.0f))
            val leftWing = main.addOrReplaceChild("left_wing", CubeListBuilder.create().texOffs(44, 35).mirror().addBox(-2.0f, 0.0f, 2.0f, 14.0f, 0.0f, 8.0f, CubeDeformation(0.02f)).mirror(false).texOffs(12, 73).mirror().addBox(-2.0f, -1.0f, 0.0f, 14.0f, 2.0f, 2.0f, CubeDeformation(-0.02f)).mirror(false), PartPose.offsetAndRotation(5.0f, -5.0f, -5.0f, 0.0f, 0.3927f, 0.0f))
            val leftWingTip = leftWing.addOrReplaceChild("left_wing_tip", CubeListBuilder.create().texOffs(26, 63).mirror().addBox(0.0f, -1.0f, 0.0f, 10.0f, 2.0f, 2.0f, CubeDeformation(0.0f)).mirror(false), PartPose.offsetAndRotation(12.0f, 0.0f, 0.0f, 0.0f, -0.3927f, 0.0f))
            leftWingTip.addOrReplaceChild("left_wing_flap", CubeListBuilder.create().texOffs(38, 27).mirror().addBox(0.0f, 0.0f, 0.0f, 10.0f, 0.0f, 8.0f, CubeDeformation(0.0f)).mirror(false), PartPose.offset(0.0f, 0.0f, 2.0f))
            val neck = upper.addOrReplaceChild("neck", CubeListBuilder.create().texOffs(43, 0).addBox(-3.0f, -3.0f, -4.0f, 6.0f, 6.0f, 4.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, -1.0f, -7.0f))
            val head = neck.addOrReplaceChild("head", CubeListBuilder.create(), PartPose.offset(0.0f, 1.0f, -4.0f))
            val headTop = head.addOrReplaceChild("head_top", CubeListBuilder.create().texOffs(12, 23).addBox(-4.5f, -6.0f, -8.0f, 9.0f, 6.0f, 8.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, 0.0f, 0.0f))
            headTop.addOrReplaceChild("head_horn_top", CubeListBuilder.create().texOffs(0, -1).addBox(0.0f, -4.0f, -4.0f, 0.0f, 4.0f, 8.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, -6.0f, -4.0f))
            headTop.addOrReplaceChild("head_horn_left", CubeListBuilder.create().texOffs(12, 0).mirror().addBox(0.0f, 0.0f, -4.0f, 4.0f, 0.0f, 8.0f, CubeDeformation(0.0f)).mirror(false), PartPose.offset(4.5f, -2.0f, -4.0f))
            headTop.addOrReplaceChild("head_horn_right", CubeListBuilder.create().texOffs(12, 0).addBox(-4.0f, 0.0f, -4.0f, 4.0f, 0.0f, 8.0f, CubeDeformation(0.0f)), PartPose.offset(-4.5f, -2.0f, -4.0f))
            headTop.addOrReplaceChild("teeth_front", CubeListBuilder.create().texOffs(23, 3).addBox(-2.5f, -0.02f, 0.0f, 5.0f, 2.0f, 5.0f, CubeDeformation(-0.02f)), PartPose.offset(0.0f, 0.0f, -13.0f))
            headTop.addOrReplaceChild("teeth_back", CubeListBuilder.create().texOffs(0, 63).addBox(-4.5f, 0.0f, 0.0f, 9.0f, 2.0f, 8.0f, CubeDeformation(-0.02f)), PartPose.offset(0.0f, -0.02f, -8.0f))
            headTop.addOrReplaceChild("nose", CubeListBuilder.create().texOffs(0, 0).addBox(-2.5f, -2.0f, -2.5f, 5.0f, 2.0f, 5.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, 0.0f, -10.5f))
            val jaw = head.addOrReplaceChild("jaw", CubeListBuilder.create().texOffs(15, 13).addBox(-4.5f, 0.0f, -8.0f, 9.0f, 2.0f, 8.0f, CubeDeformation(0.0f)).texOffs(0, 11).addBox(-3.5f, -6.0f, -4.0f, 7.0f, 6.0f, 4.0f, CubeDeformation(-0.02f)).texOffs(0, 21).addBox(-2.5f, 0.0f, -13.0f, 5.0f, 2.0f, 5.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, 0.0f, 0.0f))
            jaw.addOrReplaceChild("eye_left", CubeListBuilder.create().texOffs(0, 24).addBox(-0.5f, 0.0f, -0.5f, 1.0f, 0.0f, 1.0f, CubeDeformation(0.0f)), PartPose.offset(2.5f, 2.04f, -3.5f))
            jaw.addOrReplaceChild("eye_right", CubeListBuilder.create().texOffs(0, 24).addBox(-0.5f, 0.0f, -0.5f, 1.0f, 0.0f, 1.0f, CubeDeformation(0.0f)), PartPose.offset(-2.5f, 2.04f, -3.5f))
            jaw.addOrReplaceChild("eye_front", CubeListBuilder.create().texOffs(0, 24).addBox(-0.5f, 0.0f, -0.5f, 1.0f, 0.0f, 1.0f, CubeDeformation(0.0f)), PartPose.offset(-0.5f, 2.04f, -7.0f))
            head.addOrReplaceChild("mouth_eye", CubeListBuilder.create().texOffs(0, 63).addBox(-1.5f, -2.0f, 0.0f, 3.0f, 4.0f, 0.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, -0.75f, -3.0f))
            val tail = upper.addOrReplaceChild("tail", CubeListBuilder.create().texOffs(34, 37).addBox(-3.0f, -3.0f, 0.0f, 6.0f, 6.0f, 6.0f, CubeDeformation(0.0f)).texOffs(0, 85).addBox(0.0f, -6.0f, 1.0f, 0.0f, 3.0f, 6.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, 0.0f, 7.0f))
            tail.addOrReplaceChild("tail_end", CubeListBuilder.create().texOffs(0, 85).addBox(0.0f, -3.0f, 2.0f, 0.0f, 3.0f, 6.0f, CubeDeformation(0.0f)).texOffs(41, 15).addBox(-2.0f, 0.0f, 0.0f, 4.0f, 4.0f, 8.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, -3.0f, 6.0f))
            return LayerDefinition.create(mesh, 96, 96)
        }
    }
}
