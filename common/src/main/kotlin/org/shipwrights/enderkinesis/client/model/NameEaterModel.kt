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
import net.minecraft.util.Mth
import org.joml.Vector3f
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.entity.NameEaterEntity
import org.shipwrights.enderkinesis.entity.NameEaterEntity.Action
import org.shipwrights.enderkinesis.util.MILLIS_PER_TICK

/**
 * Generated from `NameEater.bbmodel`. The tongue and spyglass cubes use their own textures: the main pass skips them,
 * and [renderTongue] and [renderSpyglass] draw them through their posed parents.
 */
class NameEaterModel(private val bakedRoot: ModelPart) : CachedHierarchicalModel<NameEaterEntity>() {

    private val head: ModelPart = bakedRoot.getChild("Root").getChild("Torso").getChild("Head")
    private val spyglassChain: Array<ModelPart>
    private val spyglass: ModelPart
    private val tongueChain: Array<ModelPart>
    private val tongue: ModelPart
    private val tongueFrames = FrameStripConsumer()
    private var tongueFrame = 0

    init {
        val root = bakedRoot.getChild("Root")
        val torso = root.getChild("Torso")
        // Fractional box-UV sizes: vanilla box UV does not floor them as Blockbench does, so take the file's face UVs.
        FaceUvCube.attach(head.getChild("EyeCover"), FaceUvCube(-3.21f, 0.177f, 0.177f, 6.42f, 4.0f, 4.0f, 0.177f, floatArrayOf(86.0f, 4.0f, 92.0f, 8.0f, 82.0f, 4.0f, 86.0f, 8.0f, 96.0f, 4.0f, 102.0f, 8.0f, 92.0f, 4.0f, 96.0f, 8.0f, 92.0f, 4.0f, 86.0f, 0.0f, 98.0f, 0.0f, 92.0f, 4.0f), TEXTURE_SIZE, TEXTURE_SIZE))
        FaceUvCube.attach(torso.getChild("ArmROpen"), FaceUvCube(-5.0f, -1.0f, -3.3f, 9.75f, 18.0f, 8.0f, 0.5f, floatArrayOf(77.0f, 92.0f, 86.0f, 110.0f, 69.0f, 92.0f, 77.0f, 110.0f, 94.0f, 92.0f, 103.0f, 110.0f, 86.0f, 92.0f, 94.0f, 110.0f, 86.0f, 92.0f, 77.0f, 84.0f, 95.0f, 84.0f, 86.0f, 92.0f), TEXTURE_SIZE, TEXTURE_SIZE))
        FaceUvCube.attach(torso.getChild("ArmRTucked"), FaceUvCube(-7.0f, -1.0f, -3.3f, 11.75f, 18.0f, 8.0f, 0.5f, floatArrayOf(8.0f, 8.0f, 19.0f, 26.0f, 0.0f, 8.0f, 8.0f, 26.0f, 27.0f, 8.0f, 38.0f, 26.0f, 19.0f, 8.0f, 27.0f, 26.0f, 19.0f, 8.0f, 8.0f, 0.0f, 30.0f, 0.0f, 19.0f, 8.0f), TEXTURE_SIZE, TEXTURE_SIZE))
        val armLOpen = torso.getChild("ArmLOpen")
        val armL = armLOpen.getChild("ArmL")
        val spygreen = armL.getChild("Spygreen")
        spyglass = spygreen.getChild("SpyglassCubes")
        FaceUvCube.attach(spyglass, FaceUvCube(-1.0f, -6.0f, -2.0f, 2.0f, 11.0f, 2.0f, 0.0f, floatArrayOf(0.0f, 2.0f, 2.0f, 13.0f, 0.0f, 2.0f, 2.0f, 13.0f, 0.0f, 2.0f, 2.0f, 13.0f, 0.0f, 2.0f, 2.0f, 13.0f, 2.0f, 15.0f, 0.0f, 13.0f, 2.0f, 0.0f, 0.0f, 2.0f), SPYGLASS_TEXTURE_SIZE, SPYGLASS_TEXTURE_SIZE))
        FaceUvCube.attach(spyglass, FaceUvCube(-1.0f, -1.0f, -2.0f, 2.0f, 6.0f, 2.0f, 0.3f, floatArrayOf(0.0f, 7.0f, 2.0f, 13.0f, 0.0f, 7.0f, 2.0f, 13.0f, 0.0f, 7.0f, 2.0f, 13.0f, 0.0f, 7.0f, 2.0f, 13.0f, 4.0f, 13.0f, 2.0f, 11.0f, 2.0f, 13.0f, 0.0f, 15.0f), SPYGLASS_TEXTURE_SIZE, SPYGLASS_TEXTURE_SIZE))
        spyglass.visible = false
        spyglassChain = arrayOf(bakedRoot, root, torso, armLOpen, armL, spygreen)
        val tongueGroup = head.getChild("Tongue")
        tongue = tongueGroup.getChild("Tongue_r1")
        FaceUvCube.attach(tongue, FaceUvCube(-4.0f, 0.0f, 0.0f, 8.0f, 6.0f, 0.0f, 0.0f, floatArrayOf(0.0f, 0.0f, 128.0f, 96.0f, 112.0f, 0.0f, 112.0f, 6.0f, 112.0f, 0.0f, 112.0f, 6.0f, 120.0f, 0.0f, 120.0f, 6.0f, 120.0f, 0.0f, 112.0f, 0.0f, 128.0f, 0.0f, 120.0f, 0.0f), TONGUE_TEXTURE_WIDTH, TONGUE_TEXTURE_HEIGHT))
        tongue.visible = false
        tongueChain = arrayOf(bakedRoot, root, torso, head, tongueGroup)
    }

    override fun root(): ModelPart = bakedRoot

    override fun setupAnim(
        entity: NameEaterEntity, limbSwing: Float, limbSwingAmount: Float,
        ageInTicks: Float, netHeadYaw: Float, headPitch: Float,
    ) {
        resetAllParts()
        // Blockbench plays a strip texture all the time, one frame each frame_time, in a loop.
        tongueFrame = Math.floorMod(Mth.floor(ageInTicks / TONGUE_FRAME_TICKS), TONGUE_FRAMES)
        val actionWeight = entity.actionWeight(ageInTicks)
        val clip = entity.actionClip()
        val clipMillis = entity.actionMillis(ageInTicks)
        // NuhUh and IdleTweaking key only Head and EyeCover, which walk never keys: they add on top of walk and the look.
        val baseWeight = if (clip == Action.NUH_UH || clip == Action.IDLE_TWEAK) 1f else 1f - actionWeight
        // One scale owner only: vanilla sums scale keys, and two scale-0 keys flip a part inside out.
        if (actionWeight >= SCALE_HANDOVER) {
            KeyframeAnimations.animate(this, scaleClip(clip), clipMillis, 1f, ANIMATION_VECTOR_CACHE)
        } else {
            KeyframeAnimations.animate(this, NameEaterAnimations.restScale, 0L, 1f, ANIMATION_VECTOR_CACHE)
        }
        val swingSpeed = entity.walkAnimation.speed((ageInTicks - entity.tickCount).coerceIn(0f, 1f))
        val walkWeight = smootherstep((swingSpeed / WALK_SWING_SPEED).coerceIn(0f, 1f)) * baseWeight
        if (walkWeight > 0f) {
            val millis = (limbSwing * MILLIS_PER_SWING).toLong()
            KeyframeAnimations.animate(this, NameEaterAnimations.walk, millis, walkWeight, ANIMATION_VECTOR_CACHE)
        }
        if (actionWeight > 0f) {
            KeyframeAnimations.animate(this, poseClip(clip), clipMillis, actionWeight, ANIMATION_VECTOR_CACHE)
        }
        head.yRot += netHeadYaw * Mth.DEG_TO_RAD * baseWeight
        head.xRot += headPitch * Mth.DEG_TO_RAD * baseWeight
    }

    fun renderSpyglass(poseStack: PoseStack, consumer: VertexConsumer, light: Int, overlay: Int) =
        renderAlone(spyglassChain, spyglass, poseStack, consumer, light, overlay)

    fun renderTongue(poseStack: PoseStack, consumer: VertexConsumer, light: Int, overlay: Int) {
        tongueFrames.delegate = consumer
        tongueFrames.vOffset = tongueFrame.toFloat() / TONGUE_FRAMES
        renderAlone(tongueChain, tongue, poseStack, tongueFrames, light, overlay)
    }

    /** Draws [part], hidden in the main pass, with another texture through the posed [chain] that carries it. */
    @Suppress("LongParameterList") // A part, its parents and the render arguments.
    private fun renderAlone(
        chain: Array<ModelPart>, part: ModelPart, poseStack: PoseStack, consumer: VertexConsumer, light: Int, overlay: Int,
    ) {
        poseStack.pushPose()
        for (parent in chain) parent.translateAndRotate(poseStack)
        part.visible = true
        part.render(poseStack, consumer, light, overlay)
        part.visible = false
        poseStack.popPose()
    }

    companion object {
        private val ANIMATION_VECTOR_CACHE = Vector3f()
        private const val TEXTURE_SIZE = 128f
        private const val SPYGLASS_TEXTURE_SIZE = 16f

        // The tongue image is a strip of 8 frames of 8 x 6; the file maps one frame's UVs over 128 x 96.
        private const val TONGUE_FRAMES = 8
        private const val TONGUE_FRAME_TICKS = 1f
        private const val TONGUE_TEXTURE_WIDTH = 128f
        private const val TONGUE_TEXTURE_HEIGHT = 96f * TONGUE_FRAMES
        private const val SCALE_HANDOVER = 0.5f
        private val WALK_SWING_SPEED = NameEaterEntity.WALK_GROUND_SPEED * NameEaterEntity.LIMB_SWING_PER_BLOCK

        // The walk clip plays at NameEaterEntity.WALK_PLAYBACK_RATE when the Name Eater moves at its matched speed.
        private val MILLIS_PER_SWING = MILLIS_PER_TICK * NameEaterEntity.WALK_PLAYBACK_RATE / WALK_SWING_SPEED

        private fun smootherstep(t: Float): Float = t * t * t * (t * (t * 6f - 15f) + 10f)

        private fun poseClip(action: Action): AnimationDefinition = when (action) {
            Action.SPY_START -> NameEaterAnimations.spyStartPose
            Action.SPY_LOOK -> NameEaterAnimations.spyLookPose
            Action.SPY_END, Action.NONE -> NameEaterAnimations.spyEndPose
            Action.EAT -> NameEaterAnimations.eatPose
            Action.NUH_UH -> NameEaterAnimations.nuhUhPose
            // PrayStart does not loop, so it holds its end pose for the rest of the prayer.
            Action.PRAY -> NameEaterAnimations.prayStartPose
            Action.PRAY_END -> NameEaterAnimations.prayEndPose
            Action.IDLE_TWEAK -> NameEaterAnimations.idleTweakingPose
        }

        private fun scaleClip(action: Action): AnimationDefinition = when (action) {
            Action.SPY_START -> NameEaterAnimations.spyStartScale
            Action.SPY_LOOK -> NameEaterAnimations.spyLookScale
            Action.SPY_END, Action.NONE -> NameEaterAnimations.spyEndScale
            Action.EAT -> NameEaterAnimations.eatScale
            Action.NUH_UH -> NameEaterAnimations.nuhUhScale
            Action.PRAY -> NameEaterAnimations.prayStartScale
            Action.PRAY_END -> NameEaterAnimations.prayEndScale
            Action.IDLE_TWEAK -> NameEaterAnimations.restScale
        }

        val LAYER_LOCATION: ModelLayerLocation = ModelLayerLocation(EnderkinesisMod.id(NameEaterEntity.ID_PATH), "main")

        fun createBodyLayer(): LayerDefinition {
            val mesh = MeshDefinition()
            val root = mesh.root.addOrReplaceChild("Root", CubeListBuilder.create(), PartPose.offset(0.0f, 24.0f, 0.0f))
            val torso = root.addOrReplaceChild("Torso", CubeListBuilder.create().texOffs(30, 26).addBox(-4.0f, -14.0f, -3.5f, 8.0f, 14.0f, 7.0f, CubeDeformation(0.0f)).texOffs(53, 40).addBox(-4.0f, -3.0f, -3.5f, 8.0f, 3.0f, 7.0f, CubeDeformation(0.3f)), PartPose.offset(0.0f, -16.0f, 0.5f))
            val head = torso.addOrReplaceChild("Head", CubeListBuilder.create().texOffs(22, 47).addBox(-4.0f, -10.0f, -7.0f, 8.0f, 10.0f, 8.0f, CubeDeformation(0.0f)).texOffs(38, 0).addBox(-4.0f, -10.0f, -7.0f, 8.0f, 12.0f, 8.0f, CubeDeformation(0.5f)), PartPose.offset(0.0f, -12.0f, -1.5f))
            head.addOrReplaceChild("EyeCover", CubeListBuilder.create(), PartPose.offset(0.0f, -7.2585f, -7.5f))
            head.addOrReplaceChild("Nose", CubeListBuilder.create().texOffs(0, 0).addBox(-1.0f, 0.0f, -2.0f, 2.0f, 4.0f, 2.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, -3.0f, -7.0f))
            head.addOrReplaceChild("Eat", CubeListBuilder.create().texOffs(4, 62).addBox(-4.0f, -3.0f, -1.03f, 8.0f, 3.0f, 0.0f, CubeDeformation(0.0f)), PartPose.offset(0.0f, 0.0f, -6.0f))
            val tongue = head.addOrReplaceChild("Tongue", CubeListBuilder.create(), PartPose.offset(0.0f, -1.0f, -7.0f))
            tongue.addOrReplaceChild("Tongue_r1", CubeListBuilder.create(), PartPose.offsetAndRotation(0.0f, 0.0f, 0.0f, -0.7854f, 0.0f, 0.0f))
            val armROpen = torso.addOrReplaceChild("ArmROpen", CubeListBuilder.create(), PartPose.offset(0.0f, -13.0f, -0.2f))
            armROpen.addOrReplaceChild("CoatROpen2", CubeListBuilder.create().texOffs(41, 84).addBox(-4.2f, 0.5f, -8.5f, 6.0f, 18.0f, 8.0f, CubeDeformation(0.51f)), PartPose.offset(-2.8f, -1.5f, 5.2f))
            armROpen.addOrReplaceChild("ArmR", CubeListBuilder.create().texOffs(0, 77).addBox(-3.0f, 0.0f, -1.5f, 3.0f, 16.0f, 3.0f, CubeDeformation(0.0f)), PartPose.offset(-4.0f, 0.0f, 0.2f))
            val armRTucked = torso.addOrReplaceChild("ArmRTucked", CubeListBuilder.create(), PartPose.offset(0.0f, -13.0f, -0.2f))
            armRTucked.addOrReplaceChild("ArmRTucked_r1", CubeListBuilder.create().texOffs(38, 20).addBox(-7.0f, -3.06f, -1.0f, 4.0f, 3.0f, 3.0f, CubeDeformation(0.0f)), PartPose.offsetAndRotation(3.0f, 7.75f, -6.05f, -0.7854f, 0.0f, 0.0f))
            armRTucked.addOrReplaceChild("ArmRTucked_r2", CubeListBuilder.create().texOffs(70, 0).addBox(-2.0f, -9.0f, -1.0f, 3.0f, 10.0f, 3.0f, CubeDeformation(0.0f)), PartPose.offsetAndRotation(-5.0f, 7.0f, -5.3f, -0.7854f, 0.0f, 0.0f))
            val sleeveR = armRTucked.addOrReplaceChild("SleeveR", CubeListBuilder.create(), PartPose.offset(-5.0f, -0.35f, 2.65f))
            sleeveR.addOrReplaceChild("SleeveR_r1", CubeListBuilder.create().texOffs(60, 19).addBox(-5.0f, -0.97f, 0.33f, 7.0f, 10.0f, 5.0f, CubeDeformation(0.49f)), PartPose.offsetAndRotation(3.0f, 0.0f, -4.0f, -0.7854f, 0.0f, 0.0f))
            val armLOpen = torso.addOrReplaceChild("ArmLOpen", CubeListBuilder.create(), PartPose.offset(6.0f, -6.0f, -5.5f))
            armLOpen.addOrReplaceChild("CoatLOpen", CubeListBuilder.create().texOffs(12, 84).addBox(-1.8f, 0.5f, -8.5f, 6.0f, 18.0f, 8.0f, CubeDeformation(0.51f)), PartPose.offset(-3.2f, -8.5f, 10.5f))
            val armL = armLOpen.addOrReplaceChild("ArmL", CubeListBuilder.create().texOffs(20, 65).addBox(0.0f, 0.0f, -1.5f, 3.0f, 16.0f, 3.0f, CubeDeformation(0.0f)), PartPose.offset(-2.0f, -7.0f, 5.5f))
            val spygreen = armL.addOrReplaceChild("Spygreen", CubeListBuilder.create(), PartPose.offset(1.0f, 16.0f, -1.5f))
            spygreen.addOrReplaceChild("SpyglassCubes", CubeListBuilder.create(), PartPose.ZERO)
            val armLTucked = torso.addOrReplaceChild("ArmLTucked", CubeListBuilder.create(), PartPose.offset(-5.0f, -6.0f, -5.5f))
            armLTucked.addOrReplaceChild("ArmLTucked_r1", CubeListBuilder.create().texOffs(32, 65).addBox(-2.0f, -9.0f, -1.0f, 3.0f, 10.0f, 3.0f, CubeDeformation(0.0f)), PartPose.offsetAndRotation(11.0f, 0.0f, 0.0f, -0.7854f, 0.0f, 0.0f))
            armLTucked.addOrReplaceChild("ArmLTucked_r2", CubeListBuilder.create().texOffs(22, 26).addBox(-3.0f, -3.06f, -1.0f, 4.0f, 3.0f, 3.0f, CubeDeformation(0.0f)), PartPose.offsetAndRotation(8.0f, 0.75f, -0.75f, -0.7854f, 0.0f, 0.0f))
            armLTucked.addOrReplaceChild("Cloakbig", CubeListBuilder.create().texOffs(0, 26).addBox(-1.0f, 0.0f, -8.0f, 7.0f, 18.0f, 8.0f, CubeDeformation(0.5f)), PartPose.offset(6.0f, -8.0f, 10.0f))
            val sleeve = armLTucked.addOrReplaceChild("Sleeve", CubeListBuilder.create(), PartPose.offset(10.0f, -7.35f, 7.95f))
            sleeve.addOrReplaceChild("Sleeve_r1", CubeListBuilder.create().texOffs(54, 50).addBox(-1.0f, -0.97f, 0.33f, 6.0f, 10.0f, 5.0f, CubeDeformation(0.49f)), PartPose.offsetAndRotation(-3.0f, 0.0f, -4.0f, -0.7854f, 0.0f, 0.0f))
            root.addOrReplaceChild("LegR", CubeListBuilder.create().texOffs(51, 65).addBox(-1.5f, 0.0f, -1.5f, 3.0f, 16.0f, 3.0f, CubeDeformation(0.0f)), PartPose.offset(-2.5f, -16.0f, 0.5f))
            root.addOrReplaceChild("LegL", CubeListBuilder.create().texOffs(63, 65).addBox(-1.5f, 0.0f, -1.5f, 3.0f, 16.0f, 3.0f, CubeDeformation(0.0f)), PartPose.offset(2.5f, -16.0f, 0.5f))
            return LayerDefinition.create(mesh, 128, 128)
        }
    }
}
