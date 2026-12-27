package org.shipwrights.enderkinesis.client.volume

import com.mojang.blaze3d.platform.GlStateManager
import java.nio.ByteBuffer
import net.minecraft.client.renderer.EffectInstance
import net.minecraft.util.Mth
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11

/**
 * Empty-space skipping for a march over a cell grid of up to [maxCellsX] x [maxCellsY] x [maxCellsZ]: each brick of
 * [brick]³ cells holds its Chebyshev distance, in bricks, to the nearest marked brick. The shader side is
 * `volume_bricks.glsl`. Fill it with [clear], [mark] or [markBox], and [finish] on one thread at a time, then [upload]
 * and [bind] on the render thread.
 */
class BrickDistanceGrid(
    private val maxCellsX: Int,
    private val maxCellsY: Int,
    private val maxCellsZ: Int,
    val brick: Int = DEFAULT_BRICK,
) {
    init {
        require(maxCellsX > 0 && maxCellsY > 0 && maxCellsZ > 0) { "Empty grid $maxCellsX x $maxCellsY x $maxCellsZ" }
        require(brick > 0) { "Brick size $brick" }
    }

    private val capacityX = bricksFor(maxCellsX)
    private val capacityY = bricksFor(maxCellsY)
    private val capacityZ = bricksFor(maxCellsZ)
    private val dist = ByteArray(capacityX * capacityY * capacityZ)
    private val data: ByteBuffer = BufferUtils.createByteBuffer(dist.size)
    private var textureId = -1

    var bricksX = capacityX
        private set
    var bricksY = capacityY
        private set
    var bricksZ = capacityZ
        private set
    private var cellsX = maxCellsX
    private var cellsY = maxCellsY
    private var cellsZ = maxCellsZ

    init {
        clear()
    }

    /** Marks no cell, over a grid of [cellsX] x [cellsY] x [cellsZ] cells (at most the size it was made for). */
    fun clear(cellsX: Int = maxCellsX, cellsY: Int = maxCellsY, cellsZ: Int = maxCellsZ) {
        require(cellsX in 1..maxCellsX && cellsY in 1..maxCellsY && cellsZ in 1..maxCellsZ) {
            "Grid $cellsX x $cellsY x $cellsZ is past $maxCellsX x $maxCellsY x $maxCellsZ"
        }
        this.cellsX = cellsX
        this.cellsY = cellsY
        this.cellsZ = cellsZ
        bricksX = bricksFor(cellsX)
        bricksY = bricksFor(cellsY)
        bricksZ = bricksFor(cellsZ)
        dist.fill(FAR.toByte(), 0, bricksX * bricksY * bricksZ)
    }

    /** Marks the cell; cells outside the grid are ignored. Call [finish] after the last mark. */
    fun mark(x: Int, y: Int, z: Int) = markBox(x, y, z, x, y, z)

    /** Marks the cells from ([x0], [y0], [z0]) to ([x1], [y1], [z1]), both included; the part outside the grid is ignored. */
    @Suppress("LongParameterList") // Two raw corners: called for each cell of a build.
    fun markBox(x0: Int, y0: Int, z0: Int, x1: Int, y1: Int, z1: Int) {
        val bx1 = minOf(Math.floorDiv(x1, brick), bricksX - 1)
        val by1 = minOf(Math.floorDiv(y1, brick), bricksY - 1)
        val bz1 = minOf(Math.floorDiv(z1, brick), bricksZ - 1)
        for (bz in maxOf(Math.floorDiv(z0, brick), 0)..bz1) {
            for (by in maxOf(Math.floorDiv(y0, brick), 0)..by1) {
                for (bx in maxOf(Math.floorDiv(x0, brick), 0)..bx1) dist[index(bx, by, bz)] = 0
            }
        }
    }

    /** Turns the marks into distances: two raster passes of the 26-neighbour chamfer, exact for the Chebyshev metric. */
    fun finish() {
        for (z in 0 until bricksZ) for (y in 0 until bricksY) for (x in 0 until bricksX) relax(x, y, z, BEFORE)
        for (z in bricksZ - 1 downTo 0) for (y in bricksY - 1 downTo 0) for (x in bricksX - 1 downTo 0) relax(x, y, z, AFTER)
        data.clear()
        data.put(dist, 0, bricksX * bricksY * bricksZ)
        data.flip()
    }

    // The 13 neighbours that the raster scan has already visited, given as (dx, dy, dz) triples in [side].
    private fun relax(x: Int, y: Int, z: Int, side: IntArray) {
        val i = index(x, y, z)
        var best = dist[i].toInt() and BYTE
        if (best == 0) return
        var n = 0
        while (n < side.size) {
            val nx = x + side[n]; val ny = y + side[n + 1]; val nz = z + side[n + 2]
            n += 3
            if (nx < 0 || ny < 0 || nz < 0 || nx >= bricksX || ny >= bricksY || nz >= bricksZ) continue
            best = minOf(best, (dist[index(nx, ny, nz)].toInt() and BYTE) + 1)
        }
        dist[i] = minOf(best, FAR).toByte()
    }

    /**
     * After [finish]: true when no marked cell is in the cell box from ([x0], [y0], [z0]) to ([x1], [y1], [z1]), clamped
     * to the grid as a clamp-to-edge read is. Conservative: it tests the box against the empty cube round its middle brick.
     */
    @Suppress("LongParameterList") // Two raw corners.
    fun boxFree(x0: Float, y0: Float, z0: Float, x1: Float, y1: Float, z1: Float): Boolean {
        val bx0 = brickOf(x0, cellsX); val bx1 = brickOf(x1, cellsX)
        val by0 = brickOf(y0, cellsY); val by1 = brickOf(y1, cellsY)
        val bz0 = brickOf(z0, cellsZ); val bz1 = brickOf(z1, cellsZ)
        val cx = (bx0 + bx1) / 2; val cy = (by0 + by1) / 2; val cz = (bz0 + bz1) / 2
        // Every brick within d - 1 of the middle brick is unmarked.
        val room = (dist[index(cx, cy, cz)].toInt() and BYTE) - 1
        return room >= 0 && maxOf(cx - bx0, bx1 - cx) <= room && maxOf(cy - by0, by1 - cy) <= room && maxOf(cz - bz0, bz1 - cz) <= room
    }

    private fun brickOf(cell: Float, cells: Int) = Mth.clamp(Mth.floor(cell), 0, cells - 1) / brick

    private fun index(x: Int, y: Int, z: Int) = (z * bricksY + y) * bricksX + x

    private fun bricksFor(cells: Int) = (cells + brick - 1) / brick

    /** Sends the distances of the last [finish] to the GPU; the first call makes the texture. Render thread only. */
    fun upload() {
        if (textureId == -1) {
            textureId = GlStateManager._genTexture()
            VolumeTextures.allocateR8x3D(textureId, capacityX, capacityY, capacityZ, GL11.GL_NEAREST)
        }
        VolumeTextures.beginUpload3D(textureId)
        VolumeTextures.uploadR8x3D(0, 0, 0, bricksX, bricksY, bricksZ, data)
        VolumeTextures.endUpload3D()
    }

    /** Binds the texture on [unit] (the `VmBricks` value in the program JSON) and sets the brick uniforms of [effect]. */
    fun bind(effect: EffectInstance, unit: Int) {
        check(textureId != -1) { "BrickDistanceGrid.bind before upload" }
        VolumeTextures.bind3D(unit, textureId)
        effect.safeGetUniform("VmBrickCount").set(bricksX.toFloat(), bricksY.toFloat(), bricksZ.toFloat())
        effect.safeGetUniform("VmBrickSize").set(brick.toFloat())
    }

    /** Frees the texture; a later [upload] makes it again. Render thread only. */
    fun free() {
        if (textureId != -1) GlStateManager._deleteTexture(textureId)
        textureId = -1
    }

    companion object {
        const val DEFAULT_BRICK = 4
        private const val FAR = 255
        private const val BYTE = 0xFF

        // A raster scan from the low corner has visited the neighbours whose first non-zero offset (z, then y, then x)
        // is negative; the scan back from the high corner, those where it is positive.
        private val BEFORE = neighbours(-1)
        private val AFTER = neighbours(1)

        private fun neighbours(side: Int): IntArray {
            val out = IntArray(NEIGHBOURS_EACH_SIDE * 3)
            var n = 0
            for (dz in -1..1) for (dy in -1..1) for (dx in -1..1) {
                val first = if (dz != 0) dz else if (dy != 0) dy else dx
                if (first != side) continue
                out[n++] = dx; out[n++] = dy; out[n++] = dz
            }
            return out
        }

        private const val NEIGHBOURS_EACH_SIDE = 13
    }
}
