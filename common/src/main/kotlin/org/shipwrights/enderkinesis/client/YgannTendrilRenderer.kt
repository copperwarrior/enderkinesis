package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.LightTexture
import net.minecraft.client.renderer.MultiBufferSource
import net.minecraft.client.renderer.RenderType
import net.minecraft.client.renderer.texture.OverlayTexture
import net.minecraft.resources.ResourceLocation
import org.joml.FrustumIntersection
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.joml.Vector3d
import org.shipwrights.enderkinesis.dimension.tendril.TendrilPlan
import org.shipwrights.enderkinesis.dimension.tendril.TendrilPlans
import org.shipwrights.enderkinesis.dimension.tendril.TendrilPose
import org.shipwrights.enderkinesis.dimension.tendril.TENDRIL_COUNT
import org.shipwrights.enderkinesis.dimension.tendril.TendrilSpec
import org.shipwrights.enderkinesis.dimension.tendril.YGANN_TENDRIL
import org.shipwrights.enderkinesis.dimension.tendril.halfExtent
import org.shipwrights.enderkinesis.dimension.tendril.pose
import org.shipwrights.enderkinesis.util.smoothstep
import kotlin.math.ceil

/**
 * The Tendril Rise bodies in world space, with depth. The sea is a sky dome with no height, so the part under the
 * sea line fades out instead of being hidden by water.
 */
object YgannTendrilRenderer {

    /** Blocks under the sea line over which the body fades out. */
    private const val FADE_DEPTH = 7.0
    /** Strip height near the sea line, so the vertex alpha fade stays short on a long box. */
    private const val STRIP = 4.0
    private const val MAX_STRIPS = 32
    private const val CULL_PAD = 1f

    // ModelPart.Cube faces (1.20.1): corner indexes, UV rect as indexes into the U and V edges, model-space normal.
    private val FACE_CORNERS = arrayOf(
        intArrayOf(5, 4, 0, 1), intArrayOf(2, 3, 7, 6), intArrayOf(0, 4, 7, 3),
        intArrayOf(1, 0, 3, 2), intArrayOf(5, 1, 2, 6), intArrayOf(4, 5, 6, 7),
    )
    private val FACE_UV = arrayOf(
        intArrayOf(1, 0, 2, 1), intArrayOf(2, 1, 3, 0), intArrayOf(0, 1, 1, 2),
        intArrayOf(1, 1, 2, 2), intArrayOf(2, 1, 4, 2), intArrayOf(4, 1, 5, 2),
    )
    private val FACE_NORMAL = arrayOf(
        doubleArrayOf(0.0, -1.0, 0.0), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(-1.0, 0.0, 0.0),
        doubleArrayOf(0.0, 0.0, -1.0), doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, 0.0, 1.0),
    )

    // Render thread only.
    // One pose for each tendril, posed once for a frame; the base and glow passes both read them.
    private val poses by lazy { Array(TENDRIL_COUNT) { TendrilPose(YGANN_TENDRIL.rig.bones.size) } }
    private lateinit var pose: TendrilPose
    private const val NO_FOG_START = 1.0e7f
    private const val NO_FOG_END = 2.0e7f
    private val baseType by lazy { RenderType.entityTranslucentCull(ResourceLocation(YGANN_TENDRIL.rig.texture)) }
    // Colour write only, so the glow never writes depth that would cut out water behind it.
    private val glowType by lazy { YGANN_TENDRIL.rig.emissiveTexture?.let { RenderType.entityTranslucentEmissive(ResourceLocation(it)) } }
    private val corner = Array(8) { Vector3d() }
    private val normal = Vector3d()
    private val uEdge = DoubleArray(6)
    private val vEdge = DoubleArray(3)
    private val p0 = Vector3d()
    private val p1 = Vector3d()
    private val p2 = Vector3d()
    private val p3 = Vector3d()
    private var camX = 0.0
    private var camY = 0.0
    private var camZ = 0.0
    private var seaY = 0.0
    private var boneMinY = 0.0
    private val viewProj = Matrix4f()
    private val frustum = FrustumIntersection()

    fun renderAll(poseStack: PoseStack, buffers: MultiBufferSource, camX: Double, camY: Double, camZ: Double, partialTick: Float) {
        val level = Minecraft.getInstance().level ?: return
        val plan = TendrilPlans.of(level) ?: return
        val t = plan.elapsed(level.gameTime, partialTick.toDouble())
        this.camX = camX
        this.camY = camY
        this.camZ = camZ
        seaY = plan.seaY
        val matrix = poseStack.last().pose()
        // The same projection and camera rotation that vanilla's cull frustum is built from.
        frustum.set(viewProj.set(RenderSystem.getProjectionMatrix()).mul(matrix))
        val specs = plan.tendrils
        for (i in specs.indices) YGANN_TENDRIL.pose(specs[i], t, plan.seaY, poses[i])
        drawPass(buffers, baseType, poseStack, plan)
        glowType?.let { drawPass(buffers, it, poseStack, plan) }
    }

    // BufferSource ends a batch when another type asks for the buffer, so each pass draws and flushes on its own.
    private fun drawPass(buffers: MultiBufferSource, type: RenderType, poseStack: PoseStack, plan: TendrilPlan) {
        val anim = YGANN_TENDRIL
        val consumer = buffers.getBuffer(type)
        val matrix = poseStack.last().pose()
        val normals = poseStack.last().normal()
        for (i in plan.tendrils.indices) {
            val spec = plan.tendrils[i]
            pose = poses[i]
            for (b in anim.rig.bones.indices) drawBone(consumer, matrix, normals, spec, b)
        }
        drawWithoutFog(buffers, type)
    }

    // The Abyss haze fog washes the tendrils out; flush now so only this draw loses its fog, then restore it.
    private fun drawWithoutFog(buffers: MultiBufferSource, type: RenderType) {
        val source = buffers as? MultiBufferSource.BufferSource ?: return
        val start = RenderSystem.getShaderFogStart()
        val end = RenderSystem.getShaderFogEnd()
        RenderSystem.setShaderFogStart(NO_FOG_START)
        RenderSystem.setShaderFogEnd(NO_FOG_END)
        try {
            source.endBatch(type)
        } finally {
            RenderSystem.setShaderFogStart(start)
            RenderSystem.setShaderFogEnd(end)
        }
    }

    private fun drawBone(consumer: VertexConsumer, matrix: Matrix4f, normals: Matrix3f, spec: TendrilSpec, b: Int) {
        val rig = YGANN_TENDRIL.rig
        val bone = rig.bones[b]
        if (!placeCorners(spec, b)) return
        val nearSea = boneMinY < seaY + 1.0
        val dx = bone.size[0]
        val dy = bone.size[1]
        val dz = bone.size[2]
        uEdge[0] = bone.u.toDouble()
        uEdge[1] = uEdge[0] + dz
        uEdge[2] = uEdge[1] + dx
        uEdge[3] = uEdge[2] + dx
        uEdge[4] = uEdge[2] + dz
        uEdge[5] = uEdge[4] + dx
        vEdge[0] = bone.v.toDouble()
        vEdge[1] = vEdge[0] + dz
        vEdge[2] = vEdge[1] + dy
        val strips = if (nearSea) ceil((2.0 * rig.halfExtent(spec, b, 1)) / STRIP).toInt().coerceIn(1, MAX_STRIPS) else 1
        for (f in FACE_CORNERS.indices) {
            val n = FACE_NORMAL[f]
            pose.rotation[b].transform(normal.set(n[0], n[1], n[2]))
            val fc = FACE_CORNERS[f]
            val fu = FACE_UV[f]
            val u1 = uEdge[fu[0]] / rig.textureWidth
            val v1 = vEdge[fu[1]] / rig.textureHeight
            val u2 = uEdge[fu[2]] / rig.textureWidth
            val v2 = vEdge[fu[3]] / rig.textureHeight
            // Only side faces run along the bone; the end caps stay one quad.
            val n2 = if (f >= 2) strips else 1
            for (s in 0 until n2) {
                val a = s.toDouble() / n2
                val c = (s + 1).toDouble() / n2
                stripQuad(fc, a, c, f >= 2)
                emit(consumer, matrix, normals, p0, u2, lerp(v1, v2, a, c, f >= 2, 0))
                emit(consumer, matrix, normals, p1, u1, lerp(v1, v2, a, c, f >= 2, 1))
                emit(consumer, matrix, normals, p2, u1, lerp(v1, v2, a, c, f >= 2, 2))
                emit(consumer, matrix, normals, p3, u2, lerp(v1, v2, a, c, f >= 2, 3))
            }
        }
    }

    /** Puts the 8 world corners of bone [b] in [corner]; false when the bone is all under the fade or out of view. */
    private fun placeCorners(spec: TendrilSpec, b: Int): Boolean {
        val rig = YGANN_TENDRIL.rig
        val ex = rig.halfExtent(spec, b, 0)
        val ey = rig.halfExtent(spec, b, 1)
        val ez = rig.halfExtent(spec, b, 2)
        var minX = Double.MAX_VALUE
        var minY = Double.MAX_VALUE
        var minZ = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE
        var maxY = -Double.MAX_VALUE
        var maxZ = -Double.MAX_VALUE
        for (k in 0 until 8) {
            val c = corner[k].set(
                if (k == 1 || k == 2 || k == 5 || k == 6) ex else -ex,
                if (k == 2 || k == 3 || k == 6 || k == 7) ey else -ey,
                if (k >= 4) ez else -ez,
            )
            pose.rotation[b].transform(c).add(pose.centre[b])
            minX = minOf(minX, c.x)
            minY = minOf(minY, c.y)
            minZ = minOf(minZ, c.z)
            maxX = maxOf(maxX, c.x)
            maxY = maxOf(maxY, c.y)
            maxZ = maxOf(maxZ, c.z)
        }
        boneMinY = minY
        if (maxY < seaY - FADE_DEPTH) return false
        return frustum.testAab(
            (minX - camX).toFloat() - CULL_PAD, (minY - camY).toFloat() - CULL_PAD, (minZ - camZ).toFloat() - CULL_PAD,
            (maxX - camX).toFloat() + CULL_PAD, (maxY - camY).toFloat() + CULL_PAD, (maxZ - camZ).toFloat() + CULL_PAD,
        )
    }

    private fun stripQuad(fc: IntArray, a: Double, c: Double, side: Boolean) {
        val q0 = corner[fc[0]]
        val q1 = corner[fc[1]]
        val q2 = corner[fc[2]]
        val q3 = corner[fc[3]]
        if (!side) {
            p0.set(q0)
            p1.set(q1)
            p2.set(q2)
            p3.set(q3)
            return
        }
        // MC side polygons go top (v1) at vertices 0, 1 and bottom (v2) at vertices 2, 3.
        q0.lerp(q3, a, p0)
        q1.lerp(q2, a, p1)
        q1.lerp(q2, c, p2)
        q0.lerp(q3, c, p3)
    }

    private fun lerp(v1: Double, v2: Double, a: Double, c: Double, side: Boolean, vertex: Int): Double {
        if (!side) return if (vertex < 2) v1 else v2
        return if (vertex < 2) v1 + (v2 - v1) * a else v1 + (v2 - v1) * c
    }

    private fun emit(consumer: VertexConsumer, matrix: Matrix4f, normals: Matrix3f, p: Vector3d, u: Double, v: Double) {
        val alpha = 1.0 - 0.97 * smoothstep(0.0, -FADE_DEPTH, p.y - seaY)
        consumer.vertex(matrix, (p.x - camX).toFloat(), (p.y - camY).toFloat(), (p.z - camZ).toFloat())
            .color(1f, 1f, 1f, alpha.toFloat())
            .uv(u.toFloat(), v.toFloat())
            .overlayCoords(OverlayTexture.NO_OVERLAY)
            .uv2(LightTexture.FULL_BRIGHT)
            .normal(normals, normal.x.toFloat(), normal.y.toFloat(), normal.z.toFloat())
            .endVertex()
    }
}
