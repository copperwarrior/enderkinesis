package org.shipwrights.enderkinesis.client.profile.bench

import it.unimi.dsi.fastutil.floats.FloatArrayList
import it.unimi.dsi.fastutil.ints.IntArrayList
import java.util.Random
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import org.shipwrights.enderkinesis.block.WohlonnogondoniaTreeGrower

internal class BenchTree(val segments: FloatArray, val tips: IntArray)

private const val SEED = 7_041_771L
private const val BRANCHES = 7
private const val TWIGS = 2
private const val ROOTS = 6
private const val TAU = Math.PI * 2

/**
 * A fixed tree skeleton for the ghost, in the ghost packet's units (from the candle).
 * The real skeleton comes from a ritual's off-thread tree job, which has no public entry; this is test data of a mid-size tree.
 */
internal fun benchTree(): BenchTree {
    val rng = Random(SEED)
    val seg = FloatArrayList(64 * WohlonnogondoniaTreeGrower.GHOST_SEGMENT_FLOATS)
    val tips = IntArrayList()
    fun put(ax: Double, ay: Double, az: Double, bx: Double, by: Double, bz: Double, ra: Double, rb: Double, root: Boolean) {
        for (v in doubleArrayOf(ax, ay, az, bx, by, bz, ra, rb)) seg.add(v.toFloat())
        seg.add(if (root) 1f else 0f)
    }
    put(0.0, 0.0, 0.0, 0.0, 8.0, 0.0, 1.8, 1.4, false)
    put(0.0, 8.0, 0.0, 0.6, 16.0, 0.4, 1.4, 1.0, false)
    put(0.6, 16.0, 0.4, 0.0, 22.0, 0.0, 1.0, 0.6, false)
    for (i in 0 until BRANCHES) {
        val a = i * TAU / BRANCHES + rng.nextDouble() * 0.4
        val y0 = 11.0 + rng.nextInt(9)
        val len = 7.0 + rng.nextDouble() * 4.0
        val ex = cos(a) * len
        val ez = sin(a) * len
        val ey = y0 + 3.0 + rng.nextDouble() * 3.0
        put(0.0, y0, 0.0, ex, ey, ez, 0.8, 0.4, false)
        for (t in 0 until TWIGS) {
            val ta = a + if (t == 0) -0.6 else 0.6
            val tl = 3.0 + rng.nextDouble() * 2.0
            val tx = ex + cos(ta) * tl
            val tz = ez + sin(ta) * tl
            val ty = ey + 1.0 + rng.nextDouble()
            put(ex, ey, ez, tx, ty, tz, 0.4, 0.2, false)
            tips.add(tx.roundToInt()); tips.add(ty.roundToInt()); tips.add(tz.roundToInt())
        }
    }
    for (i in 0 until ROOTS) {
        val a = i * TAU / ROOTS + rng.nextDouble() * 0.5
        val len = 7.0 + rng.nextDouble() * 3.0
        put(0.0, 0.0, 0.0, cos(a) * len, -2.0 - rng.nextDouble() * 2.0, sin(a) * len, 1.2, 0.3, true)
    }
    return BenchTree(seg.toFloatArray(), tips.toIntArray())
}
