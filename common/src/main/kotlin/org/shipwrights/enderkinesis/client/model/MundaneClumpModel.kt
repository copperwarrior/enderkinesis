package org.shipwrights.enderkinesis.client.model

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.client.model.geom.ModelLayerLocation
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.model.geom.PartPose
import net.minecraft.client.model.geom.builders.CubeListBuilder
import net.minecraft.client.model.geom.builders.LayerDefinition
import net.minecraft.client.model.geom.builders.MeshDefinition
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.body.CLUMP_ROOT_Y_PX
import org.shipwrights.enderkinesis.body.MUNDANE_CLUMP_CUBES

/** The Mundane Stone concretion: the cubes of [MUNDANE_CLUMP_CUBES], which the collision shape also reads. */
class MundaneClumpModel(root: ModelPart) {

    private val main: ModelPart = root.getChild(MAIN)

    fun render(poseStack: PoseStack, consumer: VertexConsumer, light: Int, overlay: Int) {
        main.render(poseStack, consumer, light, overlay, 1f, 1f, 1f, 1f)
    }

    companion object {
        private const val MAIN = "bb_main"
        private const val TEXTURE_SIZE = 64

        val LAYER_LOCATION: ModelLayerLocation =
            ModelLayerLocation(EnderkinesisMod.id("mundane_clump"), "main")

        fun createBodyLayer(): LayerDefinition {
            val mesh = MeshDefinition()
            val main = mesh.root.addOrReplaceChild(MAIN, CubeListBuilder.create(), PartPose.offset(0f, CLUMP_ROOT_Y_PX, 0f))
            MUNDANE_CLUMP_CUBES.forEachIndexed { i, c ->
                val half = c.sizePx / 2
                main.addOrReplaceChild(
                    "cube_r${i + 1}",
                    CubeListBuilder.create().texOffs(c.texU, c.texV)
                        .addBox(-half, c.centreYPx - half, -half, c.sizePx, c.sizePx, c.sizePx),
                    PartPose.offsetAndRotation(c.x, c.y, c.z, c.rx, c.ry, c.rz),
                )
            }
            return LayerDefinition.create(mesh, TEXTURE_SIZE, TEXTURE_SIZE)
        }
    }
}
