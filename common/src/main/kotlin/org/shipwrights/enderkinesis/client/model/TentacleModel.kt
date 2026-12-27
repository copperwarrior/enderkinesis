package org.shipwrights.enderkinesis.client.model

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.client.model.HierarchicalModel
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.PartPose
import net.minecraft.client.model.geom.builders.CubeDeformation
import net.minecraft.client.model.geom.builders.CubeListBuilder
import net.minecraft.client.model.geom.builders.LayerDefinition
import net.minecraft.client.model.geom.builders.MeshDefinition
import net.minecraft.world.entity.Entity

/**
 * The Ygann Abyss **tentacle** — a six-segment tapering column (`tent_base` → `tend_1` → `tent_2`
 * → … → `tent_5`) that writhes via [TentacleAnimation.IDLE_WAVE]. The part hierarchy and pivots are
 * the artist's Blockbench export verbatim (128×128 texture), because the animation keyframes were
 * authored against those exact pivots and look them up by name. `tent_5` is the glowing tip — its UV
 * region is the only place the emissive texture is opaque.
 *
 * It is a [HierarchicalModel] so [net.minecraft.client.animation.KeyframeAnimations.animate] can
 * pose it; there is no entity behind it, so [setupAnim] is unused — `YgannAbyssWrithingSea` resets
 * the pose and applies the animation directly each frame, once per tentacle, at a per-tentacle rate.
 */
class TentacleModel(private val root: ModelPart) : HierarchicalModel<Entity>() {

    override fun root(): ModelPart = root

    override fun setupAnim(
        entity: Entity,
        limbSwing: Float,
        limbSwingAmount: Float,
        ageInTicks: Float,
        netHeadYaw: Float,
        headPitch: Float,
    ) {
        // Unused: there is no entity. Posing is driven directly from the sea renderer.
    }

    /**
     * Render ONLY the glowing tip ([tent_5]) with the model's current pose — used for the additive
     * emissive overlay so no other segment can sample the emissive texture. Walks the parent chain
     * with [ModelPart.translateAndRotate] (exactly what [ModelPart.render] does recursively) so the
     * tip lands at its posed world transform, then renders just its cube. Call after the animation
     * has been applied, with the same placement [poseStack] used for the body.
     */
    // `ModelPart.getAllParts` builds a stream on each call, and the field draws hundreds of tentacles in a frame.
    private val allParts: List<ModelPart> = root.allParts.toList()

    /** The parts base to tip, for reading the animated joint turns. */
    val chain: Array<ModelPart> = run {
        var part = root
        Array(PART_NAMES.size) { i -> part.getChild(PART_NAMES[i]).also { part = it } }
    }

    fun resetPose() {
        for (part in allParts) part.resetPose()
    }

    fun renderTip(
        poseStack: PoseStack,
        consumer: VertexConsumer,
        packedLight: Int,
        packedOverlay: Int,
        alpha: Float,
    ) {
        poseStack.pushPose()
        root.translateAndRotate(poseStack)
        var part = root.getChild("tent_base")
        part.translateAndRotate(poseStack)
        for (name in TIP_CHAIN) {
            part = part.getChild(name)
            part.translateAndRotate(poseStack)
        }
        part.getChild("tent_5").render(poseStack, consumer, packedLight, packedOverlay, 1.0f, 1.0f, 1.0f, alpha)
        poseStack.popPose()
    }

    companion object {
        private val TIP_CHAIN = arrayOf("tend_1", "tent_2", "tent_3", "tent_4")

        /** Part names base to tip; each part is the child of the one before. */
        internal val PART_NAMES = arrayOf("tent_base", "tend_1", "tent_2", "tent_3", "tent_4", "tent_5")
        internal const val TEXTURE_SIZE = 128

        /** Per part: offset y, box from x/y/z, size x/y/z, tex offset u/v (Blockbench px). The sea emits these boxes itself. */
        internal val BOXES = arrayOf(
            floatArrayOf(24f, -7f, -14f, -7f, 14f, 14f, 14f, 0f, 0f),
            floatArrayOf(-14f, -6f, -15f, -6f, 12f, 16f, 12f, 0f, 28f),
            floatArrayOf(-15f, -5f, -18f, -5f, 10f, 20f, 10f, 48f, 28f),
            floatArrayOf(-18f, -4f, -15f, -4f, 8f, 16f, 8f, 0f, 56f),
            floatArrayOf(-15f, -3f, -14f, -3f, 6f, 15f, 6f, 56f, 0f),
            floatArrayOf(-14f, -2f, -14f, -2f, 4f, 15f, 4f, 32f, 56f),
        )

        fun createMesh(): LayerDefinition {
            val mesh = MeshDefinition()
            var parent = mesh.root
            for (i in BOXES.indices) {
                val b = BOXES[i]
                parent = parent.addOrReplaceChild(
                    PART_NAMES[i],
                    CubeListBuilder.create().texOffs(b[7].toInt(), b[8].toInt())
                        .addBox(b[1], b[2], b[3], b[4], b[5], b[6], CubeDeformation(0.0f)),
                    PartPose.offset(0.0f, b[0], 0.0f),
                )
            }
            return LayerDefinition.create(mesh, TEXTURE_SIZE, TEXTURE_SIZE)
        }
    }
}
