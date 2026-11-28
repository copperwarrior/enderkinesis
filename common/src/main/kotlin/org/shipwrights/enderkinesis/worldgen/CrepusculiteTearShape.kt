package org.shipwrights.enderkinesis.worldgen

import net.minecraft.util.RandomSource
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

const val TEAR_AIR: Byte = 0
const val TEAR_STONE: Byte = 1
const val TEAR_ORE: Byte = 2
const val TEAR_BLOCK: Byte = 3
const val TEAR_GLASS: Byte = 4
const val TEAR_LATTICE: Byte = 5
const val TEAR_LIGHT: Byte = 6

const val TEAR_GRID = 40
private const val CENTRE = TEAR_GRID / 2 + 0.5
private const val Y0 = 7
private const val HEIGHT = 22
private const val LATTICE_Y = 18
private const val WINDOW_Y = LATTICE_Y - 1
private const val EXPONENT = 0.65
private const val MID_Y = Y0 + HEIGHT * 0.45
private const val SHELL = 1.3
private const val WINDOW_RADIUS = 2.7
private const val LOS_STEP = 0.2

private val HOLLOW_WINDOWS = doubleArrayOf(0.8, 2.9, 5.0)
private val FACES = arrayOf(
    intArrayOf(1, 0, 0), intArrayOf(-1, 0, 0), intArrayOf(0, 1, 0),
    intArrayOf(0, -1, 0), intArrayOf(0, 0, 1), intArrayOf(0, 0, -1),
)

class TearCrack(val angle: Double, val halfWidth: Double, val fromY: Int, val toY: Int)
class TearRidge(val angle: Double, val fromY: Int, val rise: Int, val width: Double)

/** The user-approved W1..W8 options; the reference generator is shapeW() on the crepusculite shapes page. */
enum class LeaningTear(
    val radius: Double,
    val tilt: Double = 0.0,
    val cut: Double = 0.0,
    val latticeShift: Int = 0,
    val windows: DoubleArray = HOLLOW_WINDOWS,
    val crack: TearCrack? = null,
    val ridge: TearRidge? = null,
) {
    W1(8.0, tilt = 0.27),
    W2(7.6, tilt = 0.84, latticeShift = 2),
    W3(7.6) {
        override fun axisX(y: Double): Double {
            val t = (y - Y0) / HEIGHT
            return 10 * (1 - (2 * t - 1).pow(2)) - 6
        }
    },
    W4(7.6) {
        override fun axisX(y: Double): Double = 10 * ((y - Y0) / HEIGHT).pow(2.6) - 4
        override fun axisZ(y: Double): Double = 5 * ((y - Y0) / HEIGHT).pow(3) - 1.5
    },
    W5(7.6) {
        override fun axisX(y: Double): Double = 4.6 * sin(2 * PI * (y - Y0) / HEIGHT) + 0.2 * (y - LATTICE_Y)
    },
    W6(8.8, tilt = 0.45, cut = 0.15),
    W7(
        8.0, tilt = 0.45, windows = doubleArrayOf(PI - 0.9, PI, PI + 0.9),
        ridge = TearRidge(PI, fromY = 15, rise = 3, width = 2.3),
    ),
    W8(8.0, tilt = 0.45, windows = DoubleArray(0), crack = TearCrack(0.0, 1.1, fromY = -4, toY = 5));

    open fun axisX(y: Double): Double = tilt * (y - MID_Y)
    open fun axisZ(y: Double): Double = 0.0

    fun radiusAt(y: Double): Double {
        val q = radius * sin(PI * (cut + (1 - cut) * (y + 0.5 - Y0) / HEIGHT).pow(EXPONENT))
        return if (q > 0) q else 0.0
    }
}

class TearCell(val x: Int, val y: Int, val z: Int)

/** Cells index as (y * TEAR_GRID + z) * TEAR_GRID + x; the anchor cell maps to the feature origin. */
class TearStructure(
    val cells: ByteArray,
    val hollow: BooleanArray,
    val lattice: TearCell,
    val openings: DoubleArray,
    val anchor: TearCell,
    val reach: Int,
) {
    operator fun get(x: Int, y: Int, z: Int): Byte =
        if (inGrid(x, y, z)) cells[tearIndex(x, y, z)] else TEAR_AIR
}

fun tearIndex(x: Int, y: Int, z: Int): Int = (y * TEAR_GRID + z) * TEAR_GRID + x

private fun inGrid(x: Int, y: Int, z: Int): Boolean =
    x in 0 until TEAR_GRID && y in 0 until TEAR_GRID && z in 0 until TEAR_GRID

private fun angDiff(a: Double, b: Double): Double {
    val d = a - b
    return atan2(sin(d), cos(d))
}

/** The shape turns by [yaw] around the vertical axis; [random] only picks the materials. */
fun buildLeaningTear(variant: LeaningTear, yaw: Double, random: RandomSource): TearStructure {
    val builder = TearBuilder(variant, yaw)
    builder.carveShell()
    builder.ridge()
    builder.dripAndLattice()
    builder.pruneToLattice()
    builder.fade(random)
    builder.accent()
    return builder.result()
}

private class TearBuilder(val v: LeaningTear, yaw: Double) {
    val cells = ByteArray(TEAR_GRID * TEAR_GRID * TEAR_GRID)
    val hollow = BooleanArray(cells.size)
    val cosYaw = cos(yaw)
    val sinYaw = sin(yaw)
    val yawAngle = yaw
    var lx = 0
    var lz = 0

    fun offX(y: Double): Double = v.axisX(y) * cosYaw - v.axisZ(y) * sinYaw
    fun offZ(y: Double): Double = v.axisX(y) * sinYaw + v.axisZ(y) * cosYaw

    fun get(x: Int, y: Int, z: Int): Byte = if (inGrid(x, y, z)) cells[tearIndex(x, y, z)] else TEAR_AIR
    fun set(x: Int, y: Int, z: Int, m: Byte) {
        if (inGrid(x, y, z)) cells[tearIndex(x, y, z)] = m
    }
    fun isHollow(x: Int, y: Int, z: Int): Boolean = inGrid(x, y, z) && hollow[tearIndex(x, y, z)]

    // The y-1..y+1 test keeps the wall face-linked where a curved axis slides the layers sideways.
    fun inside(x: Int, y: Int, z: Int): Boolean {
        for (k in -1..1) {
            val yy = (y + k).toDouble()
            if (hypot(x + 0.5 - CENTRE - offX(yy), z + 0.5 - CENTRE - offZ(yy)) > v.radiusAt(yy) - SHELL) return false
        }
        return true
    }

    fun isOpen(x: Int, y: Int, z: Int, cx: Double, cz: Double, rad: Double): Boolean {
        val a = atan2(z + 0.5 - cz, x + 0.5 - cx)
        for (w in v.windows) {
            if (hypot(angDiff(a, w + yawAngle) * rad, (y - WINDOW_Y).toDouble()) < WINDOW_RADIUS) return true
        }
        val c = v.crack ?: return false
        return abs(angDiff(a, c.angle + yawAngle) * rad) < c.halfWidth &&
            y >= LATTICE_Y + c.fromY && y <= LATTICE_Y + c.toY
    }

    fun carveShell() {
        val m = ceil(v.radius + 3).toInt() + 1
        for (y in Y0 until Y0 + HEIGHT) {
            val yd = y.toDouble()
            val cx = CENTRE + offX(yd)
            val cz = CENTRE + offZ(yd)
            val rad = v.radiusAt(yd)
            for (z in floor(cz).toInt() - m..floor(cz).toInt() + m) for (x in floor(cx).toInt() - m..floor(cx).toInt() + m) {
                if (hypot(x + 0.5 - cx, z + 0.5 - cz) > rad) continue
                val base = y < Y0 + 3
                if (base || !inside(x, y, z)) {
                    if (base || !isOpen(x, y, z, cx, cz, rad)) set(x, y, z, TEAR_STONE)
                } else {
                    set(x, y, z, TEAR_AIR)
                    if (inGrid(x, y, z)) hollow[tearIndex(x, y, z)] = true
                }
            }
        }
    }

    fun ridge() {
        val r = v.ridge ?: return
        val yEnd = Y0 + HEIGHT
        val top = yEnd + r.rise
        val steps = (top - r.fromY) * 2
        for (s in 0..steps) {
            val y = r.fromY + s * 0.5
            val f = (y - r.fromY) / (top - r.fromY)
            val ay = min(y, yEnd.toDouble())
            val rr = v.radiusAt(min(y, yEnd - 0.5)) + 1
            val a = r.angle + yawAngle
            ball(CENTRE + offX(ay) + cos(a) * rr, y + 0.5, CENTRE + offZ(ay) + sin(a) * rr, r.width * (1 - 0.55 * f))
        }
    }

    private fun ball(cx: Double, cy: Double, cz: Double, rad: Double) {
        val m = ceil(rad).toInt() + 1
        for (y in floor(cy).toInt() - m..floor(cy).toInt() + m)
            for (z in floor(cz).toInt() - m..floor(cz).toInt() + m)
                for (x in floor(cx).toInt() - m..floor(cx).toInt() + m) {
                    val dx = x + 0.5 - cx
                    val dy = y + 0.5 - cy
                    val dz = z + 0.5 - cz
                    if (sqrt(dx * dx + dy * dy + dz * dz) > rad) continue
                    if (!isHollow(x, y, z) && get(x, y, z) == TEAR_AIR) set(x, y, z, TEAR_STONE)
                }
    }

    fun dripAndLattice() {
        val ry = (LATTICE_Y + 2).toDouble()
        lx = floor(CENTRE + offX(ry) + v.latticeShift * cosYaw).toInt()
        lz = floor(CENTRE + offZ(ry) + v.latticeShift * sinYaw).toInt()
        var roof = -1
        for (y in TEAR_GRID - 1 downTo 0) {
            if (isHollow(lx, y, lz)) {
                roof = y
                break
            }
        }
        val len = roof - LATTICE_Y
        for (k in 0 until len) {
            val y = roof - k
            val rr = 1.0 + 0.14 * (len - 1 - k)
            for (z in lz - 4..lz + 4) for (x in lx - 5..lx + 5) {
                if (isHollow(x, y, z) && hypot((x - lx).toDouble(), (z - lz).toDouble()) <= rr) set(x, y, z, TEAR_STONE)
            }
        }
        set(lx, LATTICE_Y, lz, TEAR_LATTICE)
    }

    // Only face links count for the lattice ship assembly; diagonal touches fall away.
    fun pruneToLattice() {
        val seen = BooleanArray(cells.size)
        // Only solid cells enter the queue (the lattice too), so a 1-2k queue replaces a 256 KB one on each C2ME worker.
        var solid = 0
        for (c in cells) if (c != TEAR_AIR) solid++
        val queue = IntArray(solid)
        var head = 0
        var tail = 0
        val start = tearIndex(lx, LATTICE_Y, lz)
        seen[start] = true
        queue[tail++] = start
        while (head < tail) {
            val i = queue[head++]
            val x = i % TEAR_GRID
            val z = (i / TEAR_GRID) % TEAR_GRID
            val y = i / (TEAR_GRID * TEAR_GRID)
            for (d in FACES) {
                val nx = x + d[0]
                val ny = y + d[1]
                val nz = z + d[2]
                if (!inGrid(nx, ny, nz)) continue
                val n = tearIndex(nx, ny, nz)
                if (cells[n] != TEAR_AIR && !seen[n]) {
                    seen[n] = true
                    queue[tail++] = n
                }
            }
        }
        for (i in cells.indices) if (!seen[i]) cells[i] = TEAR_AIR
    }

    // Inverted G4: glass at the top, end stone at the bottom, so the heavy stone keeps the tear upright.
    fun fade(random: RandomSource) {
        var yMin = Int.MAX_VALUE
        var yMax = Int.MIN_VALUE
        for (i in cells.indices) {
            if (cells[i] == TEAR_AIR) continue
            val y = i / (TEAR_GRID * TEAR_GRID)
            yMin = min(yMin, y)
            yMax = max(yMax, y)
        }
        val span = max(1, yMax - yMin).toDouble()
        for (i in cells.indices) {
            val c = cells[i]
            if (c == TEAR_AIR || c == TEAR_LATTICE) continue
            val p = ((i / (TEAR_GRID * TEAR_GRID) - yMin) / span).coerceIn(0.0, 1.0)
            cells[i] = gradientMaterial(random, p)
        }
    }

    fun accent() {
        var lamp = false
        for (d in FACES) {
            val x = lx + d[0]
            val y = LATTICE_Y + d[1]
            val z = lz + d[2]
            val c = get(x, y, z)
            if (c == TEAR_AIR || c == TEAR_LATTICE) continue
            set(x, y, z, if (lamp) TEAR_BLOCK else TEAR_LIGHT)
            if (lamp) return
            lamp = true
        }
    }

    fun openings(): DoubleArray {
        val crack = v.crack
        val crackYs = if (crack == null) IntArray(0) else intArrayOf(
            LATTICE_Y + crack.fromY + 1,
            LATTICE_Y + Math.round((crack.fromY + crack.toY) / 2.0).toInt(),
            LATTICE_Y + crack.toY - 1,
        )
        val out = DoubleArray((v.windows.size + crackYs.size) * 3)
        var o = 0
        fun put(a: Double, y: Int) {
            val yd = y.toDouble()
            val rr = v.radiusAt(yd) - 0.65
            out[o++] = CENTRE + offX(yd) + cos(a + yawAngle) * rr
            out[o++] = yd + 0.5
            out[o++] = CENTRE + offZ(yd) + sin(a + yawAngle) * rr
        }
        for (w in v.windows) put(w, WINDOW_Y)
        if (crack != null) for (y in crackYs) put(crack.angle, y)
        return out
    }

    fun result(): TearStructure {
        var minX = Int.MAX_VALUE; var maxX = Int.MIN_VALUE
        var minY = Int.MAX_VALUE; var maxY = Int.MIN_VALUE
        var minZ = Int.MAX_VALUE; var maxZ = Int.MIN_VALUE
        for (i in cells.indices) {
            if (cells[i] == TEAR_AIR && !hollow[i]) continue
            val x = i % TEAR_GRID
            val z = (i / TEAR_GRID) % TEAR_GRID
            val y = i / (TEAR_GRID * TEAR_GRID)
            minX = min(minX, x); maxX = max(maxX, x)
            minY = min(minY, y); maxY = max(maxY, y)
            minZ = min(minZ, z); maxZ = max(maxZ, z)
        }
        // Centring the box on the origin keeps the writes inside the 3x3 chunks a feature may touch.
        val ax = (minX + maxX) / 2
        val az = (minZ + maxZ) / 2
        val reach = maxOf(maxX - ax, ax - minX, maxZ - az, az - minZ)
        return TearStructure(cells, hollow, TearCell(lx, LATTICE_Y, lz), openings(), TearCell(ax, (minY + maxY) / 2, az), reach)
    }
}

internal fun gradientMaterial(random: RandomSource, p: Double): Byte {
    if (p > 0.38 && p < 0.62 && random.nextDouble() < 0.35) return TEAR_ORE
    if (p < 0.25 && random.nextDouble() < 0.06) return TEAR_ORE
    return if (random.nextDouble() < p) TEAR_GLASS else TEAR_STONE
}

/** How many openings have a clear line to the lattice centre or its top. */
fun TearStructure.openingsSeeingLattice(): Int {
    var seen = 0
    for (w in 0 until openings.size / 3) {
        val ox = openings[w * 3]
        val oy = openings[w * 3 + 1]
        val oz = openings[w * 3 + 2]
        if (clearLine(ox, oy, oz, lattice.x + 0.5, lattice.y + 0.5, lattice.z + 0.5) ||
            clearLine(ox, oy, oz, lattice.x + 0.5, lattice.y + 0.98, lattice.z + 0.5)
        ) seen++
    }
    return seen
}

private fun TearStructure.clearLine(ox: Double, oy: Double, oz: Double, tx: Double, ty: Double, tz: Double): Boolean {
    val dx = tx - ox
    val dy = ty - oy
    val dz = tz - oz
    val len = sqrt(dx * dx + dy * dy + dz * dz)
    var s = 0.0
    while (s < len) {
        val c = this[floor(ox + dx * s / len).toInt(), floor(oy + dy * s / len).toInt(), floor(oz + dz * s / len).toInt()]
        if (c != TEAR_AIR && c != TEAR_LATTICE) return false
        s += LOS_STEP
    }
    return true
}
