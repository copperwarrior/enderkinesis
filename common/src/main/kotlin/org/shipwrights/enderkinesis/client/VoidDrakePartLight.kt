@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.client

import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.renderer.LevelRenderer
import net.minecraft.client.renderer.LightTexture
import net.minecraft.core.BlockPos
import net.minecraft.util.Mth
import org.joml.Matrix4f
import org.joml.Vector3d
import org.joml.Vector3f
import org.joml.primitives.AABBd
import org.shipwrights.enderkinesis.entity.VoidDrakeEntity
import org.shipwrights.enderkinesis.spell.gasGlowAt
import org.shipwrights.enderkinesis.spell.gasGlowEmpty
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Light for each drawn part of a Void Drake while Drake Breath glows: vanilla lights the whole model from one probe,
 * so a glow that reaches the probe lit all of it. Render thread only; inactive, and free, while no glow exists.
 */
class VoidDrakePartLight {
    var active = false
        private set

    /** The light vanilla gave the whole model this frame; a pass with any other light is not the main pass. */
    var baseLight = 0
        private set

    /** Each lit part's light, sampled once a frame by the first pass that draws the parts. */
    val parts = IntArray(MAX_PARTS)
    var sampled = false

    private var level: ClientLevel? = null
    private var baseBlock = 0
    private var ex = 0.0
    private var ey = 0.0
    private var ez = 0.0
    private val toEntity = Matrix4f()
    private val point = Vector3f()
    private val shipPoint = Vector3d()
    private val scan = AABBd()
    private val ships = ArrayList<ClientShip>()
    private val cell = BlockPos.MutableBlockPos()

    /** [entityPose] is the pose at the entity's feet before the renderer turns it. */
    fun begin(entity: VoidDrakeEntity, partialTick: Float, entityPose: Matrix4f, packedLight: Int) {
        val lvl = entity.level() as? ClientLevel
        active = lvl != null && !gasGlowEmpty() && packedLight != LightTexture.FULL_BRIGHT
        if (!active || lvl == null) return
        sampled = false
        level = lvl
        baseLight = packedLight
        toEntity.set(entityPose).invert()
        val f = partialTick.toDouble()
        ex = Mth.lerp(f, entity.xo, entity.x)
        ey = Mth.lerp(f, entity.yo, entity.y)
        ez = Mth.lerp(f, entity.zo, entity.z)
        collectShips(lvl, entity)
        // The glow may have set the probe's block light; only light above it comes from other sources (lamps, VS2).
        val probeGlow = glowAt(lvl, ex, ey + entity.eyeHeight, ez) shl LIGHT_SHIFT
        val block = packedLight and BLOCK_HALF
        baseBlock = if (block > probeGlow) block else 0
    }

    fun end() {
        active = false
        level = null
        ships.clear()
    }

    /** Packed light at point ([x], [y], [z]) in pixels in the part frame of [pose]. */
    fun lightAt(pose: Matrix4f, x: Float, y: Float, z: Float): Int {
        val lvl = level ?: return baseLight
        pose.transformPosition(point.set(x / PX, y / PX, z / PX))
        toEntity.transformPosition(point)
        val wx = ex + point.x
        val wy = ey + point.y
        val wz = ez + point.z
        cell.set(Mth.floor(wx), Mth.floor(wy), Mth.floor(wz))
        // A part that pokes into a solid block reads 0 there and would turn black.
        if (lvl.getBlockState(cell).isSolidRender(lvl, cell)) return baseLight
        // World gas glow comes through the block light engine hook; ship gas glows in the shipyard.
        val here = LevelRenderer.getLightColor(lvl, cell)
        val block = maxOf(here and BLOCK_HALF, baseBlock, shipGlowAt(wx, wy, wz) shl LIGHT_SHIFT)
        val sky = maxOf(here ushr HALF_SHIFT, baseLight ushr HALF_SHIFT)
        return (sky shl HALF_SHIFT) or block
    }

    private fun collectShips(lvl: ClientLevel, entity: VoidDrakeEntity) {
        ships.clear()
        val box = entity.boundingBox
        scan.setMin(box.minX - REACH, box.minY - REACH, box.minZ - REACH).setMax(box.maxX + REACH, box.maxY + REACH, box.maxZ + REACH)
        for (ship in lvl.shipObjectWorld.loadedShips.getIntersecting(scan, lvl.dimensionId)) {
            if (ship is ClientShip) ships.add(ship)
        }
    }

    private fun glowAt(lvl: ClientLevel, x: Double, y: Double, z: Double): Int {
        cell.set(Mth.floor(x), Mth.floor(y), Mth.floor(z))
        if (!lvl.isLoaded(cell)) return 0
        return maxOf(gasGlowAt(cell.x, cell.y, cell.z), shipGlowAt(x, y, z))
    }

    private fun shipGlowAt(x: Double, y: Double, z: Double): Int {
        var glow = 0
        for (i in 0 until ships.size) {
            val ship = ships[i]
            if (!ship.worldAABB.containsPoint(x, y, z)) continue
            ship.renderTransform.worldToShip.transformPosition(shipPoint.set(x, y, z))
            glow = maxOf(glow, gasGlowAt(Mth.floor(shipPoint.x), Mth.floor(shipPoint.y), Mth.floor(shipPoint.z)))
        }
        return glow
    }

    private companion object {
        const val MAX_PARTS = 8
        const val PX = 16f
        const val REACH = 3.0
        const val BLOCK_HALF = 0xFFFF
        const val HALF_SHIFT = 16
        const val LIGHT_SHIFT = 4
    }
}
