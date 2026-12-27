package org.shipwrights.enderkinesis.worldgen.fragment

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The chapel's rock, by user rule, in the template's box widened by [MARGIN] columns on each side: the lower building
 * set in ground up to [ENCASE_TOP_ABOVE_FLOOR] rows above the floor, a smooth envelope round everything under the
 * floor (so the lower tunnel flows out of the island), land on the north side, only voids and a skin on the south
 * side, and never rock in the building's insides or in front of its entrances. Voids are always rock; template blocks
 * always win. The template-only parts are worked out once; [rock] adds the seeded natural surface for one fragment.
 */
class TempleShape(
    private val templateX: Int, templateY: Int, private val templateZ: Int, templateKinds: ByteArray, val floorRow: Int,
) {
    val sizeX = templateX + 2 * MARGIN
    val sizeY = templateY
    val sizeZ = templateZ + 2 * MARGIN
    private val n = sizeX * sizeY * sizeZ

    fun index(x: Int, y: Int, z: Int): Int = (y * sizeZ + z) * sizeX + x
    fun xOf(i: Int): Int = i % sizeX
    fun zOf(i: Int): Int = (i / sizeX) % sizeZ
    fun yOf(i: Int): Int = i / (sizeX * sizeZ)

    /** AIR, VOID or BLOCK of the template at a widened cell; AIR outside the template. */
    private val kind = ByteArray(n).also { k ->
        require(templateKinds.size == templateX * templateY * templateZ) { "kinds size" }
        for (i in templateKinds.indices) {
            val x = i % templateX
            val z = (i / templateX) % templateZ
            val y = i / (templateX * templateZ)
            k[index(x + MARGIN, y, z + MARGIN)] = templateKinds[i]
        }
    }

    fun isBlock(i: Int): Boolean = kind[i] == BLOCK

    /** The template index of a widened cell inside the template. */
    fun templateIndex(i: Int): Int = (yOf(i) * templateZ + (zOf(i) - MARGIN)) * templateX + (xOf(i) - MARGIN)

    /** Columns where the building's walls stand: a template block above the floor. The floor slab's rim is not one, so
     * the encasing meets the walls flush. */
    private val plan = BooleanArray(sizeX * sizeZ).also { p ->
        for (y in floorRow + 1 until sizeY) for (z in 0 until sizeZ) for (x in 0 until sizeX) {
            if (kind[index(x, y, z)] == BLOCK) p[x + z * sizeX] = true
        }
    }

    /** Chessboard distance of each column from the building's plan, capped at [ENCASE_REACH] + 1. */
    private val planDistance = IntArray(sizeX * sizeZ) { Int.MAX_VALUE }.also { d ->
        val queue = IntArray(sizeX * sizeZ)
        var tail = 0
        for (c in d.indices) if (plan[c]) {
            d[c] = 0
            queue[tail++] = c
        }
        var head = 0
        // Each column joins the queue at most once.
        while (head < tail) {
            val c = queue[head++]
            if (d[c] > ENCASE_REACH) continue
            val x = c % sizeX
            val z = c / sizeX
            for (dz in -1..1) for (dx in -1..1) {
                val nx = x + dx
                val nz = z + dz
                if (nx !in 0 until sizeX || nz !in 0 until sizeZ) continue
                val o = nx + nz * sizeX
                if (d[o] != Int.MAX_VALUE) continue
                d[o] = d[c] + 1
                queue[tail++] = o
            }
        }
    }

    /** The template's north edge (least z of its plan) and the south wall row past which the south side stays clear. */
    private val northEdge: Int
    private val southEdge: Int

    init {
        var north = sizeZ
        for (c in plan.indices) if (plan[c]) north = min(north, c / sizeX)
        northEdge = north
        var south = 0
        for (z in 0 until sizeZ) {
            var count = 0
            for (x in 0 until sizeX) if (kind[index(x, floorRow, z)] == BLOCK) count++
            if (count >= SOUTH_WALL_WIDTH) south = z
        }
        southEdge = south
    }

    /** Cells that never hold rock: the building's insides, its entrance corridors and the air over its floor. */
    val clear = BooleanArray(n)

    init {
        markInterior()
        markCorridors()
    }

    /**
     * Inside air: air with a block or void over it and walls (blocks or voids) on both sides along x or along z. Above
     * the floor the walls and roof may be any way off (the hall); under it they must be within [TUNNEL_REACH] (a
     * tunnel or passage, not the open air under the floor's rim).
     */
    private fun markInterior() {
        for (i in 0 until n) {
            if (kind[i] != AIR) continue
            val x = xOf(i)
            val y = yOf(i)
            val z = zOf(i)
            if (x !in MARGIN until MARGIN + templateX || z !in MARGIN until MARGIN + templateZ) continue
            val reach = if (y > floorRow) sizeX + sizeZ else TUNNEL_REACH
            if (!wallOn(x, y, z, 0, 1, 0, reach)) continue
            val alongX = wallOn(x, y, z, 1, 0, 0, reach) && wallOn(x, y, z, -1, 0, 0, reach)
            if (alongX || (wallOn(x, y, z, 0, 0, 1, reach) && wallOn(x, y, z, 0, 0, -1, reach))) clear[i] = true
        }
    }

    @Suppress("LongParameterList") // A cell, a direction and how far to look.
    private fun wallOn(x: Int, y: Int, z: Int, dx: Int, dy: Int, dz: Int, reach: Int): Boolean {
        for (k in 1..reach) {
            val nx = x + dx * k
            val ny = y + dy * k
            val nz = z + dz * k
            if (nx !in 0 until sizeX || ny !in 0 until sizeY || nz !in 0 until sizeZ) return false
            if (kind[index(nx, ny, nz)] != AIR) return true
        }
        return false
    }

    /**
     * Any row: air beside the inside, standing on a block or void with head room, is an entrance. Its approach is kept
     * free of rock: one block wider each side, one block taller than a door, out [APPROACH_LENGTH] blocks (past the
     * envelope's surface). Rock may stay under it, so the ground in front is at most flush with the door's floor.
     */
    private fun markCorridors() {
        val inside = clear.copyOf()
        for (y in 1 until sizeY - 1) for (z in 1 until sizeZ - 1) for (x in 1 until sizeX - 1) {
            val i = index(x, y, z)
            if (kind[i] != AIR || inside[i] || kind[index(x, y - 1, z)] == AIR || kind[index(x, y + 1, z)] != AIR) continue
            for (d in SIDES) {
                if (inside[index(x + d[0], y, z + d[1])]) clearApproach(x, y, z, -d[0], -d[1])
            }
        }
    }

    @Suppress("LongParameterList") // A door cell and the way out.
    private fun clearApproach(x: Int, y: Int, z: Int, outX: Int, outZ: Int) {
        for (k in 0..APPROACH_LENGTH) for (side in -1..1) {
            // Across the way out: along z for an x-facing door, along x for a z-facing one.
            val cx = x + outX * k + if (outX == 0) side else 0
            val cz = z + outZ * k + if (outZ == 0) side else 0
            if (cx !in 0 until sizeX || cz !in 0 until sizeZ) continue
            for (yy in y until min(sizeY, y + DOOR_HEIGHT + 1)) {
                val j = index(cx, yy, cz)
                if (kind[j] == AIR) clear[j] = true
            }
        }
    }

    /** Rock before the natural surface: voids, the encasing round the lower building, the floor in front of doors, and
     * the envelope under the floor with its skirt. */
    private val base = BooleanArray(n).also { r ->
        for (i in 0 until n) {
            if (kind[i] == VOID) {
                r[i] = true
                continue
            }
            if (kind[i] != AIR || clear[i]) continue
            val y = yOf(i)
            val z = zOf(i)
            if (z > southEdge || y < floorRow) continue
            val dp = planDistance[xOf(i) + z * sizeX]
            if (dp in 1..ENCASE_REACH && y <= ENCASE_TOP_ABOVE_FLOOR + floorRow - (dp - 1)) r[i] = true
        }
        envelope(r)
    }

    // closing(dilate(S, grow), close) of what stands under the floor, then the 1:1 skirt; rows under the floor only.
    private fun envelope(r: BooleanArray) {
        val s = BooleanArray(n)
        for (i in 0 until n) {
            val y = yOf(i)
            if ((y < floorRow && (kind[i] == BLOCK || kind[i] == VOID)) || (y == floorRow && (r[i] || kind[i] == BLOCK))) s[i] = true
        }
        val closed = erode(dilate(dilate(s, ENVELOPE_GROW), ENVELOPE_CLOSE), ENVELOPE_CLOSE)
        val tops = IntArray(sizeX * sizeZ) { -1 }
        for (i in 0 until n) {
            if (!closed[i] || yOf(i) >= floorRow) continue
            val c = xOf(i) + zOf(i) * sizeX
            tops[c] = max(tops[c], yOf(i))
        }
        // Skirt: no column top more than one block under a neighbour's; each pass moves the slope one column.
        repeat(floorRow) {
            var moved = false
            for (c in tops.indices) {
                if (tops[c] < 0) continue
                val x = c % sizeX
                val z = c / sizeX
                var best = -1
                for (dz in -1..1) for (dx in -1..1) {
                    val nx = x + dx
                    val nz = z + dz
                    if (nx in 0 until sizeX && nz in 0 until sizeZ) best = max(best, tops[nx + nz * sizeX])
                }
                val want = min(best - 1, floorRow - 1)
                if (want > tops[c]) {
                    tops[c] = want
                    moved = true
                }
            }
            if (!moved) return@repeat
        }
        for (c in tops.indices) {
            if (tops[c] < 0) continue
            val x = c % sizeX
            val z = c / sizeX
            var low = -1
            for (y in 0..tops[c]) if (closed[index(x, y, z)]) {
                low = y
                break
            }
            if (low < 0) continue
            for (y in low..tops[c]) {
                val i = index(x, y, z)
                if (kind[i] == AIR && !clear[i]) r[i] = true
            }
        }
    }

    private fun ball(radius: Double): IntArray {
        val k = floor(radius).toInt()
        val out = ArrayList<Int>()
        for (dy in -k..k) for (dz in -k..k) for (dx in -k..k) {
            if (dx * dx + dy * dy + dz * dz <= radius * radius) {
                out.add(dx)
                out.add(dy)
                out.add(dz)
            }
        }
        return out.toIntArray()
    }

    private fun dilate(src: BooleanArray, radius: Double): BooleanArray {
        val offsets = ball(radius)
        val out = BooleanArray(n)
        for (i in 0 until n) {
            if (!src[i]) continue
            val x = xOf(i)
            val y = yOf(i)
            val z = zOf(i)
            for (o in offsets.indices step 3) {
                val nx = x + offsets[o]
                val ny = y + offsets[o + 1]
                val nz = z + offsets[o + 2]
                if (nx in 0 until sizeX && ny in 0 until sizeY && nz in 0 until sizeZ) out[index(nx, ny, nz)] = true
            }
        }
        return out
    }

    private fun erode(src: BooleanArray, radius: Double): BooleanArray {
        val offsets = ball(radius)
        val out = BooleanArray(n)
        for (i in 0 until n) {
            if (!src[i]) continue
            val x = xOf(i)
            val y = yOf(i)
            val z = zOf(i)
            var all = true
            var o = 0
            while (all && o < offsets.size) {
                val nx = x + offsets[o]
                val ny = y + offsets[o + 1]
                val nz = z + offsets[o + 2]
                all = nx in 0 until sizeX && ny in 0 until sizeY && nz in 0 until sizeZ && src[index(nx, ny, nz)]
                o += 3
            }
            out[i] = all
        }
        return out
    }

    /**
     * The rock of one fragment: [base] and the north land, with its surface moved in or out by up to about
     * [SURFACE_AMPLITUDE] blocks of mixed-scale noise, small spikes under the underside, then the clear cells and
     * template blocks taken out and the voids put back.
     */
    fun rock(seed: Long): BooleanArray {
        val solid = base.copyOf()
        northLand(solid, seed)
        val depth = surfaceDistance(solid)
        val out = BooleanArray(n)
        for (i in 0 until n) {
            if (depth[i] == FAR_OUT) continue
            val x = xOf(i)
            val y = yOf(i)
            val z = zOf(i)
            val bump = (noise3(seed, x / LARGE_SCALE, y / LARGE_SCALE, z / LARGE_SCALE) - 0.5) * 2.0 * SURFACE_AMPLITUDE +
                (noise3(seed + 1, x / SMALL_SCALE, y / SMALL_SCALE, z / SMALL_SCALE) - 0.5) * SURFACE_AMPLITUDE
            // Above the floor the rock may only shrink in whole steps; it never grows past its cap.
            val raw = if (y >= floorRow) min(0.0, floor(bump * TERRACE_SHARE)) else bump
            // Growth fades at the widened box's sides, so no rock is cut flat against them.
            val edge = min(min(x, sizeX - 1 - x), min(z, sizeZ - 1 - z)) - 1.0
            val move = if (raw > 0.0) min(raw, edge) else raw
            if (depth[i] + move > 0.0) out[i] = true
        }
        spikes(out, seed)
        // Rock that meets a wall stays, so the noise never opens a gap or a lowered strip along the building.
        for (i in 0 until n) if (solid[i] && besideWall(i)) out[i] = true
        for (i in 0 until n) {
            val y = yOf(i)
            val over = y > floorRow + ENCASE_TOP_ABOVE_FLOOR || (y >= floorRow && y > 0 && kind[i - sizeX * sizeZ] == BLOCK)
            if (kind[i] == VOID) out[i] = true else if (kind[i] == BLOCK || clear[i] || over) out[i] = false
        }
        trimSouth(out)
        return out
    }

    /**
     * By user rule the south side (past the hall's south wall, every row) keeps only its voids and a one-block skin
     * round them that holds its foundations: no envelope bulk, spikes or land.
     */
    private fun trimSouth(out: BooleanArray) {
        for (i in 0 until n) {
            if (!out[i] || kind[i] == VOID || zOf(i) <= southEdge) continue
            var skin = false
            forSides(i) { j -> if (kind[j] == VOID) skin = true }
            if (!skin) out[i] = false
        }
    }

    // North land: a lobe north of the building with a harmonic edge, tapered under the floor, its top at the floor.
    private fun northLand(solid: BooleanArray, seed: Long) {
        val cx = sizeX / 2.0
        val phaseA = unitOf(hashOf(seed, NORTH_SALT)) * 2.0 * PI
        val phaseB = unitOf(hashOf(seed, NORTH_SALT + 1)) * 2.0 * PI
        for (z in 0 until min(sizeZ, northEdge + 2)) for (x in 0 until sizeX) {
            val angle = atan2((z - northEdge).toDouble(), x - cx)
            val reach = NORTH_REACH + NORTH_WAVE_A * sin(3.0 * angle + phaseA) + NORTH_WAVE_B * sin(5.0 * angle + phaseB)
            val d = sqrt(((x - cx) * NORTH_SQUASH).pow(2) + ((z - northEdge).toDouble()).pow(2))
            if (d > reach) continue
            val drop = (1.0 - (d / reach).pow(1.6)).coerceAtLeast(0.0).pow(0.7) * NORTH_DEPTH
            val top = if (d < reach * NORTH_FLAT_SHARE) floorRow else floorRow - 1
            for (y in max(0, floorRow - drop.toInt())..min(top, sizeY - 1)) {
                val i = index(x, y, z)
                if (kind[i] == AIR && !clear[i]) solid[i] = true
            }
        }
    }

    /** Signed steps to the surface of [solid] (6 neighbours, capped): positive inside, zero or less outside, [FAR_OUT] far out. */
    private fun surfaceDistance(solid: BooleanArray): IntArray {
        val d = IntArray(n) { if (solid[it]) SURFACE_REACH else FAR_OUT }
        val seen = BooleanArray(n)
        val queue = IntArray(n)
        var tail = 0
        for (i in 0 until n) if (touchesOther(solid, i)) {
            d[i] = if (solid[i]) 1 else 0
            seen[i] = true
            queue[tail++] = i
        }
        var head = 0
        // Each cell joins the queue at most once.
        while (head < tail) {
            val i = queue[head++]
            val next = if (solid[i]) d[i] + 1 else d[i] - 1
            if (next >= SURFACE_REACH || next <= -SURFACE_REACH) continue
            forSides(i) { j ->
                if (!seen[j] && solid[j] == solid[i]) {
                    seen[j] = true
                    d[j] = next
                    queue[tail++] = j
                }
            }
        }
        return d
    }

    private fun besideWall(i: Int): Boolean {
        val x = xOf(i)
        val z = zOf(i)
        return (x > 0 && kind[i - 1] == BLOCK) || (x < sizeX - 1 && kind[i + 1] == BLOCK) ||
            (z > 0 && kind[i - sizeX] == BLOCK) || (z < sizeZ - 1 && kind[i + sizeX] == BLOCK)
    }

    private fun touchesOther(solid: BooleanArray, i: Int): Boolean {
        var other = false
        forSides(i) { j -> if (solid[j] != solid[i]) other = true }
        return other
    }

    private inline fun forSides(i: Int, action: (Int) -> Unit) {
        val x = xOf(i)
        val y = yOf(i)
        val z = zOf(i)
        if (x > 0) action(i - 1)
        if (x < sizeX - 1) action(i + 1)
        if (z > 0) action(i - sizeX)
        if (z < sizeZ - 1) action(i + sizeX)
        if (y > 0) action(i - sizeX * sizeZ)
        if (y < sizeY - 1) action(i + sizeX * sizeZ)
    }

    // A ragged underside: some columns hang a few blocks lower, thinning to a point.
    private fun spikes(out: BooleanArray, seed: Long) {
        for (z in 0 until sizeZ) for (x in 0 until sizeX) {
            var low = -1
            for (y in 0 until floorRow) if (out[index(x, y, z)]) {
                low = y
                break
            }
            if (low <= 0) continue
            val roll = unitOf(hashOf(seed, x.toLong(), z.toLong()))
            if (roll >= SPIKE_CHANCE) continue
            val len = (roll / SPIKE_CHANCE * SPIKE_LENGTH).toInt()
            for (k in 1..len) {
                val y = low - k
                if (y < 0) break
                val i = index(x, y, z)
                if (kind[i] == AIR && !clear[i]) out[i] = true
            }
        }
    }

    private fun noise3(seed: Long, x: Double, y: Double, z: Double): Double {
        val a = valueNoise(seed, x, z)
        val b = valueNoise(seed + Y_SALT, y, x + z * HALF)
        return (a + b) * HALF
    }

    companion object {
        const val MARGIN = 9
        const val AIR: Byte = 0
        const val VOID: Byte = 1
        const val BLOCK: Byte = 2

        /** The shape of [template] with its floor at [floorRow]. */
        fun of(template: TemplateBlocks, floorRow: Int): TempleShape {
            val kinds = ByteArray(template.states.size) { i ->
                val state = template.states[i]
                when {
                    state == null -> VOID
                    state.isAir -> AIR
                    else -> BLOCK
                }
            }
            return TempleShape(template.sizeX, template.sizeY, template.sizeZ, kinds, floorRow)
        }
        private val SIDES = arrayOf(intArrayOf(1, 0), intArrayOf(-1, 0), intArrayOf(0, 1), intArrayOf(0, -1))

        /** Rows above the floor that the encasing reaches next to the walls; it drops one row per block out. */
        /** Rows the rock may rise over the floor next to the walls; it drops one row per block out. User cap 1-2. */
        private const val ENCASE_TOP_ABOVE_FLOOR = 2
        private const val ENCASE_REACH = 3
        private const val DOOR_HEIGHT = 3
        private const val APPROACH_LENGTH = 12
        private const val SOUTH_WALL_WIDTH = 10
        private const val TUNNEL_REACH = 4
        private const val ENVELOPE_GROW = 1.5
        private const val ENVELOPE_CLOSE = 5.0
        private const val SURFACE_REACH = 4
        private const val FAR_OUT = Int.MIN_VALUE
        private const val SURFACE_AMPLITUDE = 2.5
        private const val LARGE_SCALE = 7.0
        private const val SMALL_SCALE = 3.0
        private const val TERRACE_SHARE = 0.6
        private const val SPIKE_CHANCE = 0.2
        private const val SPIKE_LENGTH = 5.0
        private const val NORTH_SALT = 0x6e6f727468L
        private const val NORTH_REACH = 9.0
        private const val NORTH_WAVE_A = 2.5
        private const val NORTH_WAVE_B = 1.5
        private const val NORTH_SQUASH = 0.8
        private const val NORTH_DEPTH = 12.0
        private const val NORTH_FLAT_SHARE = 0.7
        private const val Y_SALT = 0x5f3759dfL
        private const val HALF = 0.5
    }
}
