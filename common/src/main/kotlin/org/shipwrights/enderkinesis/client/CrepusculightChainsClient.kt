package org.shipwrights.enderkinesis.client

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.blaze3d.vertex.VertexConsumer
import dev.architectury.networking.NetworkManager
import net.minecraft.client.Camera
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.texture.OverlayTexture
import net.minecraft.client.renderer.texture.TextureAtlasSprite
import net.minecraft.resources.ResourceLocation
import net.minecraft.util.Mth
import net.minecraft.world.inventory.InventoryMenu
import org.joml.Matrix3f
import org.joml.Matrix4f
import org.joml.Vector3d
import org.shipwrights.enderkinesis.block.AncriteChainBlock
import org.shipwrights.enderkinesis.body.CrepusculightChains
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.chains.ChainId
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/** Draws the Crepusculight mini-chains on their VS nodes with the ancrite chain look. Client thread only. */
@OptIn(GameTickOnly::class, VsBeta::class)
object CrepusculightChainsClient {
    private val SPRITE = ResourceLocation("enderkinesis", "block/ancrite_chain_bright")
    private const val HALF_WIDTH = CrepusculightChains.RADIUS
    private const val MAX_DISTANCE_SQR = 128.0 * 128.0
    private const val PARALLEL = 0.99
    private const val TEXTURE_PX = 16.0

    private var ids: Array<ChainId> = emptyArray()
    private var nodes = DoubleArray(0)
    private val a = Vector3d()
    private val b = Vector3d()
    private val axis = Vector3d()
    private val side1 = Vector3d()
    private val side2 = Vector3d()

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, CrepusculightChains.LIST) { buf, _ ->
            val list = Array(buf.readVarInt()) { ChainId(buf.readLong()) }
            Minecraft.getInstance().execute { ids = list }
        }
    }

    /** [consumer] is a cutout block-atlas buffer; called in the Great Chain pass. */
    fun render(poseStack: PoseStack, camera: Camera, consumer: VertexConsumer, level: ClientLevel) {
        if (ids.isEmpty()) return
        val chains = level.shipObjectWorld.allChains
        val sprite = Minecraft.getInstance().getTextureAtlas(InventoryMenu.BLOCK_ATLAS).apply(SPRITE)
        val alpha = Mth.clamp(Minecraft.getInstance().frameTime.toDouble(), 0.0, 1.0)
        val cam = camera.position
        val last = poseStack.last()
        val tint = (AncriteChainBlock.getColorForPower(0) and 0xFF) / 255f
        for (id in ids) {
            val chain = chains.getById(id) ?: continue
            var n = chain.copyInterpolatedNodePositions(alpha, nodes)
            if (n * 3 > nodes.size) {
                nodes = DoubleArray(n * 3)
                n = chain.copyInterpolatedNodePositions(alpha, nodes)
            }
            if (n < 2) continue
            val dx = nodes[0] - cam.x
            val dy = nodes[1] - cam.y
            val dz = nodes[2] - cam.z
            if (dx * dx + dy * dy + dz * dz > MAX_DISTANCE_SQR) continue
            val light = GreatChainRenderer.linkLight(level, nodes[0], nodes[1], nodes[2], AncriteChainBlock.LIGHT_EMISSION)
            // The texture runs on along the chain, one 16 px tile for each block of length.
            var v = 0.0
            for (i in 0 until n - 1) {
                a.set(nodes[i * 3], nodes[i * 3 + 1], nodes[i * 3 + 2])
                b.set(nodes[i * 3 + 3], nodes[i * 3 + 4], nodes[i * 3 + 5])
                val length = axis.set(b).sub(a).length()
                if (length < 1.0e-4) continue
                axis.div(length)
                if (Math.abs(axis.y) < PARALLEL) side1.set(0.0, 1.0, 0.0) else side1.set(1.0, 0.0, 0.0)
                axis.cross(side1, side1).normalize()
                axis.cross(side1, side2).normalize()
                val v0 = v
                v += length * TEXTURE_PX
                segment(last, consumer, sprite, cam.x, cam.y, cam.z, v0, v, tint, light)
            }
        }
    }

    /** Two planes crossed at 90 degrees about the axis, as the ancrite chain block model; the tile wraps every 16 px. */
    private fun segment(
        last: PoseStack.Pose, consumer: VertexConsumer, sprite: TextureAtlasSprite, cx: Double, cy: Double, cz: Double,
        v0: Double, v1: Double, tint: Float, light: Int,
    ) {
        var from = v0
        // A segment is shorter than a tile, so it crosses at most one tile edge; the cap only bounds the loop.
        var guard = 0
        while (from < v1 && guard++ < 4) {
            val tileEnd = (Math.floor(from / TEXTURE_PX) + 1.0) * TEXTURE_PX
            val to = minOf(v1, tileEnd)
            val tv0 = sprite.getV(from - (tileEnd - TEXTURE_PX))
            val tv1 = sprite.getV(to - (tileEnd - TEXTURE_PX))
            val t0 = (from - v0) / (v1 - v0)
            val t1 = (to - v0) / (v1 - v0)
            plane(last, consumer, side1, t0, t1, cx, cy, cz, sprite.getU(0.0), sprite.getU(3.0), tv0, tv1, tint, light)
            plane(last, consumer, side2, t0, t1, cx, cy, cz, sprite.getU(3.0), sprite.getU(6.0), tv0, tv1, tint, light)
            from = to
        }
    }

    /** One plane from [t0] to [t1] of the way from a to b, both faces, so the cutout sheet's culling hides neither. */
    private fun plane(
        last: PoseStack.Pose, consumer: VertexConsumer, side: Vector3d, t0: Double, t1: Double,
        cx: Double, cy: Double, cz: Double, u0: Float, u1: Float, v0: Float, v1: Float, tint: Float, light: Int,
    ) {
        val pose = last.pose()
        val normal = last.normal()
        val ax = a.x + (b.x - a.x) * t0 - cx
        val ay = a.y + (b.y - a.y) * t0 - cy
        val az = a.z + (b.z - a.z) * t0 - cz
        val bx = a.x + (b.x - a.x) * t1 - cx
        val by = a.y + (b.y - a.y) * t1 - cy
        val bz = a.z + (b.z - a.z) * t1 - cz
        val sx = side.x * HALF_WIDTH
        val sy = side.y * HALF_WIDTH
        val sz = side.z * HALF_WIDTH
        vertex(consumer, pose, normal, ax - sx, ay - sy, az - sz, u0, v0, tint, light)
        vertex(consumer, pose, normal, bx - sx, by - sy, bz - sz, u0, v1, tint, light)
        vertex(consumer, pose, normal, bx + sx, by + sy, bz + sz, u1, v1, tint, light)
        vertex(consumer, pose, normal, ax + sx, ay + sy, az + sz, u1, v0, tint, light)
        vertex(consumer, pose, normal, ax + sx, ay + sy, az + sz, u1, v0, tint, light)
        vertex(consumer, pose, normal, bx + sx, by + sy, bz + sz, u1, v1, tint, light)
        vertex(consumer, pose, normal, bx - sx, by - sy, bz - sz, u0, v1, tint, light)
        vertex(consumer, pose, normal, ax - sx, ay - sy, az - sz, u0, v0, tint, light)
    }

    // Normal up, as the model's shade:false faces read at full face light.
    private fun vertex(
        consumer: VertexConsumer, pose: Matrix4f, normal: Matrix3f, x: Double, y: Double, z: Double,
        u: Float, v: Float, tint: Float, light: Int,
    ) {
        consumer.vertex(pose, x.toFloat(), y.toFloat(), z.toFloat())
            .color(tint, tint, tint, 1f)
            .uv(u, v)
            .overlayCoords(OverlayTexture.NO_OVERLAY)
            .uv2(light)
            .normal(normal, 0f, 1f, 0f)
            .endVertex()
    }
}
