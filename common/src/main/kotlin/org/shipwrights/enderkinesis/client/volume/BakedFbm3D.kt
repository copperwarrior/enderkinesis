package org.shipwrights.enderkinesis.client.volume

import com.mojang.blaze3d.platform.GlStateManager
import java.nio.ShortBuffer
import java.util.concurrent.CompletableFuture
import net.minecraft.Util
import org.lwjgl.opengl.GL11
import org.lwjgl.opengl.GL12
import org.lwjgl.opengl.GL30
import org.lwjgl.system.MemoryUtil

/**
 * An fBm baked into one tiling R16 3D texture, so a march reads the whole octave sum in one fetch. Each octave is the value
 * noise of `vmNoise` (random lattice values, smoothstep blend) on a lattice that repeats [Octave.cells] times in one tile,
 * so the sum tiles with its octave ratios exact. Shaders read it at base-noise coordinates / [tile] (volume_noise.glsl).
 * [prepare] bakes on a worker thread; [textureId] uploads on the render thread.
 */
class BakedFbm3D(val tile: Int, private val size: Int, private vararg val octaves: Octave) {
    /** The octave adds [weight] * noise(p * [cells] / tile + offset) at base coordinate p; [cells] must be whole. */
    class Octave(val weight: Float, val cells: Int, val offsetX: Float, val offsetY: Float, val offsetZ: Float) {
        constructor(weight: Float, cells: Int, offset: Float) : this(weight, cells, offset, offset, offset)
    }

    init {
        require(tile > 0 && size > 0 && octaves.isNotEmpty()) { "Empty fBm: tile $tile, size $size, ${octaves.size} octaves" }
    }

    // Render thread only.
    private var texture = -1
    @Volatile private var pending: CompletableFuture<ShortBuffer>? = null

    fun prepare() {
        if (pending == null) pending = CompletableFuture.supplyAsync(::texels, Util.backgroundExecutor())
    }

    /** Render thread only: waits for the bake the first time. */
    fun textureId(): Int {
        if (texture == -1) {
            val data = pending?.join() ?: texels()
            pending = null
            texture = upload(data)
            MemoryUtil.memFree(data)
        }
        return texture
    }

    private fun texels(): ShortBuffer {
        val n = size
        val out = MemoryUtil.memAllocShort(n * n * n)
        val sum = FloatArray(n * n * n)
        for ((o, octave) in octaves.withIndex()) addOctave(sum, octave, o)
        for (i in sum.indices) out.put(i, (sum[i].coerceIn(0f, 1f) * UNORM16).toInt().toShort())
        return out
    }

    // Per axis, the lattice cell and smoothstep weight of each texel centre, then 8 lattice reads for each texel.
    private fun addOctave(sum: FloatArray, octave: Octave, seed: Int) {
        val n = size
        val cells = octave.cells
        val lattice = FloatArray(cells * cells * cells) { lattice(it % cells, it / cells % cells, it / (cells * cells), seed) }
        val cellX = IntArray(n); val cellY = IntArray(n); val cellZ = IntArray(n)
        val weightX = FloatArray(n); val weightY = FloatArray(n); val weightZ = FloatArray(n)
        axis(cells, octave.offsetX, cellX, weightX)
        axis(cells, octave.offsetY, cellY, weightY)
        axis(cells, octave.offsetZ, cellZ, weightZ)
        for (z in 0 until n) for (y in 0 until n) for (x in 0 until n) {
            val x0 = cellX[x]; val y0 = cellY[y]; val z0 = cellZ[z]
            val x1 = (x0 + 1) % cells; val y1 = (y0 + 1) % cells; val z1 = (z0 + 1) % cells
            val wx = weightX[x]; val wy = weightY[y]; val wz = weightZ[z]
            val r00 = (z0 * cells + y0) * cells
            val r10 = (z0 * cells + y1) * cells
            val r01 = (z1 * cells + y0) * cells
            val r11 = (z1 * cells + y1) * cells
            val a = lerp(wy, lerp(wx, lattice[r00 + x0], lattice[r00 + x1]), lerp(wx, lattice[r10 + x0], lattice[r10 + x1]))
            val b = lerp(wy, lerp(wx, lattice[r01 + x0], lattice[r01 + x1]), lerp(wx, lattice[r11 + x0], lattice[r11 + x1]))
            sum[(z * n + y) * n + x] += octave.weight * lerp(wz, a, b)
        }
    }

    private fun axis(cells: Int, offset: Float, cell: IntArray, weight: FloatArray) {
        for (i in 0 until size) {
            val v = (i + 0.5f) * cells / size + offset
            val floor = Math.floor(v.toDouble())
            val f = (v - floor).toFloat()
            cell[i] = Math.floorMod(floor.toInt(), cells)
            weight[i] = f * f * (3f - 2f * f)
        }
    }

    private fun lerp(t: Float, a: Float, b: Float) = a + (b - a) * t

    private fun upload(data: ShortBuffer): Int {
        val id = GlStateManager._genTexture()
        VolumeTextures.beginUpload3D(id)
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR)
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR)
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_REPEAT)
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_REPEAT)
        GL11.glTexParameteri(GL12.GL_TEXTURE_3D, GL12.GL_TEXTURE_WRAP_R, GL11.GL_REPEAT)
        GL12.glTexImage3D(GL12.GL_TEXTURE_3D, 0, GL30.GL_R16, size, size, size, 0, GL11.GL_RED, GL11.GL_UNSIGNED_SHORT, data)
        VolumeTextures.endUpload3D()
        return id
    }

    private companion object {
        const val UNORM16 = 65535f
        const val HX = 374761393
        const val HY = 668265263
        const val HZ = 1274126177
        const val HS = 1103515245
        const val TWO_POW_24 = 16777216f

        /** A lattice value in [0, 1), a new set for each octave [seed]. */
        fun lattice(x: Int, y: Int, z: Int, seed: Int): Float {
            var h = x * HX + y * HY + z * HZ + seed * HS
            h = (h xor (h ushr 13)) * HZ
            h = h xor (h ushr 16)
            return (h ushr 8) / TWO_POW_24
        }
    }
}

/** The baked fBm stacks of the volume shaders; each must match its `vmFbm` reader in volume_noise.glsl. */
object VolumeFbm {
    // 0.5 n(p) + 0.3 n(2.1 p + 3.7) + 0.2 n(4.3 p + 7.1): weathering fog, fountain. 4 texels for each top-octave cell.
    val WISPS = BakedFbm3D(
        10, 172, BakedFbm3D.Octave(0.5f, 10, 0f), BakedFbm3D.Octave(0.3f, 21, 3.7f), BakedFbm3D.Octave(0.2f, 43, 7.1f),
    )

    // 0.65 n(p) + 0.35 n(2.3 p + 7.1): incantation cone, river column.
    val GUSTS = BakedFbm3D(10, 92, BakedFbm3D.Octave(0.65f, 10, 0f), BakedFbm3D.Octave(0.35f, 23, 7.1f))

    // Black sun octaves 1-2, the chain p -> 2 p + (1.7, 9.2, 3.1), weights 0.5 and 0.25 over their sum 0.75 to use the
    // whole R16 range; its octaves 3-4 stay live. Tile 16 units: 8.9 core radii, past the 7.2 of the envelope.
    val SUN = BakedFbm3D(16, 128, BakedFbm3D.Octave(0.5f / 0.75f, 16, 0f), BakedFbm3D.Octave(0.25f / 0.75f, 32, 1.7f, 9.2f, 3.1f))

    fun prepare() {
        WISPS.prepare()
        GUSTS.prepare()
        SUN.prepare()
    }
}
