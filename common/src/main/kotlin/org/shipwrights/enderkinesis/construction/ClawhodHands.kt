package org.shipwrights.enderkinesis.construction

import it.unimi.dsi.fastutil.objects.Reference2IntMap
import it.unimi.dsi.fastutil.objects.Reference2IntMaps
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.Items
import net.minecraft.world.level.block.Block
import org.joml.Matrix4dc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.shipwrights.enderkinesis.util.TICKS_PER_SECOND
import org.shipwrights.enderkinesis.util.pointVelocity
import kotlin.math.ceil

/** How far a hand goes from the gem (blocks, gem centre to block centre). Also the build area. */
const val CLAWHOD_REACH = 8.0

const val CLAWHOD_HANDS = 2
const val HAND_SLOTS = 2

/** Hand flight speed (blocks per tick). The client draws the hands at the same speed. */
const val HAND_SPEED = 0.5

/** The gem sits this far (blocks) from the block centre along the column: the crepusculite cube at (8, 9.5, 8) px. */
const val GEM_LIFT = 9.5 / 16.0 - 0.5

/** Sets this vector to the gem of the clawhod block at [pos] whose column points along [facing], in the block's frame. */
fun Vector3d.setClawhodGem(pos: BlockPos, facing: Direction): Vector3d =
    set(pos.x + 0.5 + facing.stepX * GEM_LIFT, pos.y + 0.5 + facing.stepY * GEM_LIFT, pos.z + 0.5 + facing.stepZ * GEM_LIFT)

/** Sets this vector to the unit world direction of [facing] on a block that [shipToWorld] carries; null when not on a ship. */
fun Vector3d.setClawhodFacingWorld(facing: Direction, shipToWorld: Matrix4dc?): Vector3d {
    set(facing.stepX.toDouble(), facing.stepY.toDouble(), facing.stepZ.toDouble())
    shipToWorld?.transformDirection(this)
    return normalize()
}

/**
 * Sets this vector to the velocity (world axes, blocks per tick) of a gem as a passenger of a ship sees it. The gem is
 * at [gem] and moves at [gemVel]; the ship has [shipVel] and [shipOmega] (per second) round [shipCentre].
 */
internal fun Vector3d.setDeckVelocity(
    gem: Vector3dc, gemVel: Vector3dc, shipVel: Vector3dc, shipOmega: Vector3dc, shipCentre: Vector3dc,
): Vector3d = pointVelocity(shipVel, shipOmega, shipCentre, gem, this).mul(-1.0 / TICKS_PER_SECOND).add(gemVel)

/** Moves this world point into a deck frame that keeps world block sizes ([scale] is the ship's); a null matrix is the world. */
internal fun Vector3d.toDeck(worldToShip: Matrix4dc?, scale: Double): Vector3d =
    if (worldToShip == null) this else worldToShip.transformPosition(this).mul(scale)

/** The way the hands point at rest: the heading for a vertical column, else the column itself (out of the wall). */
fun clawhodForward(facing: Direction, heading: Direction): Direction = if (facing.axis.isVertical) heading else facing

/** A planned work position keeps its cells this far inside the reach sideways: the carrier stops up to 1.25 off its target. */
const val WORK_SPOT_MARGIN = 1.25

/** True when the centre of the block at ([bx], [by], [bz]) is within [reach] of the point ([x], [y], [z]). */
internal fun withinReach(x: Double, y: Double, z: Double, bx: Int, by: Int, bz: Int, reach: Double = CLAWHOD_REACH): Boolean {
    require(reach >= 0.0) { "Reach must not be negative: $reach" }
    val dx = bx + 0.5 - x
    val dy = by + 0.5 - y
    val dz = bz + 0.5 - z
    return dx * dx + dy * dy + dz * dz <= reach * reach
}

/** A walking carrier's gem keeps a cell this far inside the reach at the hand's predicted place ticks (blocks). */
const val MOVING_REACH_MARGIN = 0.5

/** The gem moves at least this fast (blocks per tick) before picks plan for where it will be. */
const val MOVING_GEM_SPEED = 0.02

/**
 * True when a gem at ([gx], [gy], [gz]) that moves ([vx], [vy], [vz]) blocks per tick reaches the point ([px], [py],
 * [pz]), [margin] inside [reach], at tick [arrive] and at tick [arrive] + [dwell]. The path is straight, so the two
 * ends bound the whole place clip: a hand of a walking carrier finishes a cell behind it or starts one ahead of it.
 */
@Suppress("LongParameterList") // Plain values keep it testable without a level.
internal fun reachesWhileMoving(
    gx: Double, gy: Double, gz: Double, vx: Double, vy: Double, vz: Double,
    px: Double, py: Double, pz: Double, arrive: Int, dwell: Int, reach: Double, margin: Double = MOVING_REACH_MARGIN,
): Boolean {
    require(arrive >= 0 && dwell >= 0) { "Ticks must not be negative: arrive=$arrive dwell=$dwell" }
    val r = reach - margin
    if (r <= 0.0) return false
    val end = (arrive + dwell).toDouble()
    return pointWithin(gx + vx * arrive, gy + vy * arrive, gz + vz * arrive, px, py, pz, r) &&
        pointWithin(gx + vx * end, gy + vy * end, gz + vz * end, px, py, pz, r)
}

@Suppress("LongParameterList") // Two points and a radius.
private fun pointWithin(x: Double, y: Double, z: Double, px: Double, py: Double, pz: Double, r: Double): Boolean {
    val dx = px - x
    val dy = py - y
    val dz = pz - z
    return dx * dx + dy * dy + dz * dz <= r * r
}

/**
 * A hand goes on from its last cell to its next pick, not home: a cut while it has its tool (a broken tool sends it
 * home for a new one), a place or fix while it has blocks left.
 */
internal fun chainsOn(kind: TaskKind, toolLeft: Boolean, blocksLeft: Int): Boolean = when (kind) {
    TaskKind.CUT -> toolLeft
    TaskKind.PLACE, TaskKind.FIX -> blocksLeft > 0
    TaskKind.SCOOP -> false
}

/**
 * How many more a hand that holds [held] of a block takes at a supply: none while it holds over half a [stack],
 * else up to one stack, within its [room] and the supply's [free] stock.
 */
internal fun topUpCount(held: Int, room: Int, stack: Int, free: Int): Int {
    require(held >= 0 && room >= 0 && stack > 0) { "Bad top-up input: held=$held room=$room stack=$stack" }
    if (held * 2 > stack) return 0
    return maxOf(0, minOf(stack - held, room, free))
}

/** Ticks a hand needs to fly [distance] blocks: at least one. */
internal fun flightTicks(distance: Double, speed: Double = HAND_SPEED): Int {
    require(distance >= 0.0) { "Distance must not be negative: $distance" }
    require(speed > 0.0) { "Speed must be positive: $speed" }
    return maxOf(1, ceil(distance / speed).toInt())
}

/** The block a hand can place: that of the first slot that holds a placeable block, or null. */
internal fun handBlock(slots: List<ItemStack>): Block? {
    for (slot in slots) clawhodBlockOf(slot)?.let { return it }
    return null
}

/** How many of [block] the hand holds in all its slots. */
internal fun handCount(slots: List<ItemStack>, block: Block): Int = handCount(slots, block.asItem())

/** How many plain (untagged) [item] the hand holds in all its slots. */
internal fun handCount(slots: List<ItemStack>, item: Item): Int {
    var n = 0
    for (slot in slots) if (slot.`is`(item) && !slot.hasTag()) n += slot.count
    return n
}

/** How many more plain [item] fit in the slots, with no stack made: room on its stacks, then empty slots. */
internal fun handRoomFor(slots: List<ItemStack>, item: Item): Int {
    var room = 0
    for (slot in slots) {
        room += when {
            slot.isEmpty -> item.maxStackSize
            slot.`is`(item) && !slot.hasTag() -> (slot.maxStackSize - slot.count).coerceAtLeast(0)
            else -> 0
        }
    }
    return room
}

/**
 * How many more of [block] the hand takes: 0 when it already holds another block type. A block with no item
 * (a cut gives only loot) takes a stack's worth while a slot is empty.
 */
internal fun handRoom(slots: List<ItemStack>, block: Block): Int {
    val held = handBlock(slots)
    if (held != null && held != block) return 0
    val item = block.asItem()
    if (item == Items.AIR) return if (slots.any { it.isEmpty }) DEFAULT_STACK else 0
    return pickupRoom(slots, ItemStack(item))
}

/** True when the hand holds anything other than a tool: the tool stays in the hand through unloads. */
internal fun handHasItems(slots: List<ItemStack>): Boolean = slots.any { !it.isEmpty && !isClawhodTool(it) }

internal fun handTake(slots: MutableList<ItemStack>, block: Block, count: Int): Int = handTake(slots, block.asItem(), count)

/** Takes [count] plain [item] out of the slots, from the last slot first. Returns how many it took. */
internal fun handTake(slots: MutableList<ItemStack>, item: Item, count: Int): Int {
    require(count >= 0) { "Count must not be negative: $count" }
    var left = count
    for (i in slots.indices.reversed()) {
        if (left == 0) break
        val slot = slots[i]
        if (!slot.`is`(item) || slot.hasTag()) continue
        val n = minOf(left, slot.count)
        slot.shrink(n)
        if (slot.isEmpty) slots[i] = ItemStack.EMPTY
        left -= n
    }
    return count - left
}

private const val DEFAULT_STACK = 64

/**
 * The item a stock-up gives a second empty hand: [first] again while the plan needs more of it than [oneHand]
 * holds; else the other item with the largest [pending] count that [inSupply] has. Null for none: a second hand of
 * [first] that one hand covers comes back to be unloaded.
 */
internal fun <T : Any> secondStockItem(pending: Reference2IntMap<T>, first: T, oneHand: Int, inSupply: (T) -> Boolean): T? {
    require(oneHand >= 0) { "One hand's room must not be negative: $oneHand" }
    if (pending.getInt(first) > oneHand) return first
    var best: T? = null
    var bestCount = 0
    for (e in Reference2IntMaps.fastIterable(pending)) {
        val item = e.key
        if (item === first || e.intValue <= bestCount || !inSupply(item)) continue
        best = item
        bestCount = e.intValue
    }
    return best
}

/**
 * [secondStockItem] by the [near] counts of the open cells round the carrier's destination first, then by [all] the
 * job's counts: the job-wide top item often had no cell at the destination, and that hand idled there.
 */
@Suppress("LongParameterList") // Two counts, the first item, one hand's room and the supply test.
internal fun <T : Any> nearSecondStockItem(
    near: Reference2IntMap<T>, all: Reference2IntMap<T>, first: T, oneHand: Int, inSupply: (T) -> Boolean,
): T? = secondStockItem(near, first, oneHand, inSupply) ?: secondStockItem(all, first, oneHand, inSupply)

/** A leftover fills at most this part of a stack: 1 / [REMNANT_DIVISOR]. */
const val REMNANT_DIVISOR = 4

/**
 * True when a hand's [held] blocks are a remnant of a [stack]. At a stock-up a remnant goes back to the supply: one
 * stair held for a far cell kept the hand from every stock-up for minutes.
 */
internal fun isRemnant(held: Int, stack: Int): Boolean {
    require(held >= 0 && stack > 0) { "Bad remnant input: held=$held stack=$stack" }
    return held in 1..maxOf(1, stack / REMNANT_DIVISOR)
}

/**
 * A remnant goes back only when it is left over from work. Blocks fetched since the carrier's last move ([fetchMove]
 * equals [movesSent]) are the load for the next stop: putting them back made a fetch / put-back loop at the supply.
 */
internal fun putsRemnantBack(held: Int, stack: Int, fetchMove: Int, movesSent: Int): Boolean =
    fetchMove != movesSent && isRemnant(held, stack)

/** Rings of [WORK_SPOT_OFFSETS] at scale 1: a floor further out than the reach less the stop margin never reaches. */
const val WORK_SPOT_RINGS = 6

/** The most rings a scaled reach may use: it bounds the floor search. */
const val WORK_SPOT_MAX_RINGS = 12

/** Rings to search for a [reach] and stop [margin] in the walk frame's units: the floor of their difference, bounded. */
internal fun workSpotRings(reach: Double, margin: Double): Int = Math.floor(reach - margin).toInt().coerceIn(1, WORK_SPOT_MAX_RINGS)

/**
 * Floor offsets round a target column a carrier may stand on: rings 1 to [WORK_SPOT_MAX_RINGS], the four sides before
 * the corners, so the first `rings * 16` values are rings 1 to `rings`.
 */
internal val WORK_SPOT_OFFSETS: IntArray = buildList {
    for (d in 1..WORK_SPOT_MAX_RINGS) {
        for ((x, z) in listOf(0 to -d, d to 0, 0 to d, -d to 0, d to -d, d to d, -d to d, -d to -d)) {
            add(x)
            add(z)
        }
    }
}.toIntArray()

/** Work spot classes: the ground, a floor outside the plan, and the top of finished work. */
const val SPOT_GROUND: Byte = 0
const val SPOT_OUTSIDE: Byte = 1
const val SPOT_TOP: Byte = 2
internal val SPOT_CLASS_NAMES = arrayOf("ground", "outside", "top")

/** The ground and floors outside the plan rank equal; a finished-work top is used only when neither reaches. */
internal fun spotRank(spotClass: Byte): Int = if (spotClass == SPOT_TOP) 1 else 0

/** Pending cells of a layer that one spot choice counts at most. */
const val COVER_CAP = 256

/** Cells a far cell opens ([openedCells]) that one spot choice counts at most. */
const val OPEN_CAP = 16

/**
 * The best floor (packed pos, in the walk frame) to stand the carrier on, or [NO_POS]. A floor puts the gem at its
 * top centre plus [lift]; it must reach the first point of [targets] (x, y, z triples in the same frame). Then, in
 * order: the better [classes] rank ([spotRank]); the [supply] point (null for none) in reach; the most of the other
 * [targets] and of the [cover] points in reach; and last the floor whose gem is [furthest] from the first target,
 * or the closest after a failed move. Floors in [tried] are skipped. [faces] (null: all floors) holds each spot's
 * support face, for its gem point ([spotGemX]).
 */
@Suppress("LongParameterList") // Plain values keep it testable without a level.
internal fun chooseWorkSpot(
    floors: LongArray, classes: ByteArray, count: Int, lift: Double, targets: DoubleArray, targetCount: Int,
    supply: DoubleArray?, cover: DoubleArray, coverCount: Int, tried: LongArray, triedCount: Int, furthest: Boolean,
    reach: Double = CLAWHOD_REACH, margin: Double = WORK_SPOT_MARGIN, faces: ByteArray? = null,
): Long {
    require(count in 0..minOf(floors.size, classes.size)) { "Count $count is outside 0..${floors.size}" }
    require(targetCount in 1..targets.size / 3) { "Target count $targetCount is outside 1..${targets.size / 3}" }
    require(coverCount in 0..cover.size / 3) { "Cover count $coverCount is outside 0..${cover.size / 3}" }
    val wx = targets[0]
    val wy = targets[1]
    val wz = targets[2]
    var best = NO_POS
    var bestRank = 0
    var bestSupply = false
    var bestVotes = 0
    var bestDist = 0.0
    for (i in 0 until count) {
        val f = floors[i]
        if (contains(tried, triedCount, f)) continue
        val face = if (faces == null) FLOOR_FACE else faces[i].toInt()
        val gx = spotGemX(f, face, lift)
        val gy = spotGemY(f, face, lift)
        val gz = spotGemZ(f, face, lift)
        if (!plannedReachTo(gx, gy, gz, wx, wy, wz, reach, margin)) continue
        val rank = spotRank(classes[i])
        val hasSupply = supply != null && plannedReachTo(gx, gy, gz, supply[0], supply[1], supply[2], reach, margin)
        val votes = coverVotes(gx, gy, gz, targets, targetCount, cover, coverCount, reach, margin)
        val dist = (gx - wx) * (gx - wx) + (gy - wy) * (gy - wy) + (gz - wz) * (gz - wz)
        val better = when {
            best == NO_POS -> true
            rank != bestRank -> rank < bestRank
            hasSupply != bestSupply -> hasSupply
            votes != bestVotes -> votes > bestVotes
            else -> if (furthest) dist > bestDist else dist < bestDist
        }
        if (!better) continue
        best = f
        bestRank = rank
        bestSupply = hasSupply
        bestVotes = votes
        bestDist = dist
    }
    return best
}

/** Plan cell [pos] may vote for a spot round [target]: no higher than layer [maxY] and within [box] on every axis. */
internal fun votesFor(pos: Long, target: Long, maxY: Int, box: Int): Boolean =
    BlockPos.getY(pos) <= maxY && Math.abs(BlockPos.getY(pos) - BlockPos.getY(target)) <= box &&
        Math.abs(BlockPos.getX(pos) - BlockPos.getX(target)) <= box && Math.abs(BlockPos.getZ(pos) - BlockPos.getZ(target)) <= box

/** How many of the other [targets] and of the [cover] points a gem planned at ([x], [y], [z]) reaches. */
@Suppress("LongParameterList") // Plain values keep it testable without a level.
internal fun coverVotes(
    x: Double, y: Double, z: Double, targets: DoubleArray, targetCount: Int, cover: DoubleArray, coverCount: Int,
    reach: Double = CLAWHOD_REACH, margin: Double = WORK_SPOT_MARGIN,
): Int {
    var votes = 0
    for (t in 1 until targetCount) {
        if (plannedReachTo(x, y, z, targets[t * 3], targets[t * 3 + 1], targets[t * 3 + 2], reach, margin)) votes++
    }
    for (c in 0 until coverCount) if (plannedReachTo(x, y, z, cover[c * 3], cover[c * 3 + 1], cover[c * 3 + 2], reach, margin)) votes++
    return votes
}

/**
 * The climb step toward an out-of-reach target point ([tx], [ty], [tz]): the floor whose gem comes nearest it, if
 * that is at least [CLIMB_MIN_GAIN] nearer than the gem at ([fromX], [fromY], [fromZ]) is now; else [NO_POS].
 * Floors in [tried] are skipped, so the carrier never goes back and forth.
 */
@Suppress("LongParameterList") // Plain values keep it testable without a level.
internal fun closerWorkSpot(
    floors: LongArray, count: Int, lift: Double, tx: Double, ty: Double, tz: Double,
    fromX: Double, fromY: Double, fromZ: Double, tried: LongArray, triedCount: Int, faces: ByteArray? = null,
): Long {
    require(count in 0..floors.size) { "Count $count is outside 0..${floors.size}" }
    val now = Math.sqrt((tx - fromX) * (tx - fromX) + (ty - fromY) * (ty - fromY) + (tz - fromZ) * (tz - fromZ))
    var best = NO_POS
    var bestDist = now - CLIMB_MIN_GAIN
    for (i in 0 until count) {
        val f = floors[i]
        if (contains(tried, triedCount, f)) continue
        val face = if (faces == null) FLOOR_FACE else faces[i].toInt()
        val dx = spotGemX(f, face, lift) - tx
        val dy = spotGemY(f, face, lift) - ty
        val dz = spotGemZ(f, face, lift) - tz
        val d = Math.sqrt(dx * dx + dy * dy + dz * dz)
        if (d <= bestDist) {
            best = f
            bestDist = d
        }
    }
    return best
}

/** The support face of a floor spot, as [Direction.get3DDataValue]. */
val FLOOR_FACE = Direction.DOWN.get3DDataValue()

/**
 * The gem point of a spot on support [face] ([Direction.get3DDataValue]): the body's base face centre plus the
 * outward normal times [lift]. A floor spot ([FLOOR_FACE]) is its support block; any other spot is the body cell.
 */
internal fun spotGemX(spot: Long, face: Int, lift: Double): Double =
    gemAxis(BlockPos.getX(spot), Direction.from3DDataValue(face).stepX, lift)

internal fun spotGemY(spot: Long, face: Int, lift: Double): Double =
    gemAxis(BlockPos.getY(spot) + (if (face == FLOOR_FACE) 1 else 0), Direction.from3DDataValue(face).stepY, lift)

internal fun spotGemZ(spot: Long, face: Int, lift: Double): Double =
    gemAxis(BlockPos.getZ(spot), Direction.from3DDataValue(face).stepZ, lift)

private fun gemAxis(cell: Int, step: Int, lift: Double): Double = cell + 0.5 + step * (0.5 - lift)

/** A climb step must bring the gem at least this much nearer the cell (blocks). */
const val CLIMB_MIN_GAIN = 1.0

/**
 * True when a gem planned at ([x], [y], [z]) reaches the block at [packed] even when the carrier stops
 * [WORK_SPOT_MARGIN] off its spot. The carrier stands on the floor, so the margin is horizontal only.
 */
internal fun plannedReach(x: Double, y: Double, z: Double, packed: Long): Boolean =
    plannedReachTo(x, y, z, BlockPos.getX(packed) + 0.5, BlockPos.getY(packed) + 0.5, BlockPos.getZ(packed) + 0.5)

/**
 * [plannedReach] to the exact point ([px], [py], [pz]), such as a ship cell's centre moved into the walk frame.
 * [reach] and [margin] are in that frame's units: the carrier-scaled reach through the frame's own scale.
 */
@Suppress("LongParameterList") // Plain values keep it testable without a level.
internal fun plannedReachTo(
    x: Double, y: Double, z: Double, px: Double, py: Double, pz: Double,
    reach: Double = CLAWHOD_REACH, margin: Double = WORK_SPOT_MARGIN,
): Boolean {
    val dx = px - x
    val dy = py - y
    val dz = pz - z
    val h = Math.sqrt(dx * dx + dz * dz) + margin
    return h * h + dy * dy <= reach * reach
}

/**
 * Stock fetched for cell [far] goes back in the hand that holds it ([held] is [stocked]) before the carrier made a
 * move since the stock-up: the search there found no cell for that block.
 */
internal fun stockPutBackUnused(far: Long, stockMoves: Int, movesSent: Int, stocked: Item?, held: Item?): Boolean =
    far != NO_POS && stockMoves == movesSent && stocked != null && held === stocked

/**
 * A floor order to [spot] from a body at ([x], [y], [z]) arrives at once ([radius] is the order's arrival radius):
 * the carrier does not move, so the planned gem there says nothing the real gem does not.
 */
internal fun floorOrderArrived(spot: Long, x: Double, y: Double, z: Double, radius: Double): Boolean {
    require(radius >= 0.0) { "Radius must not be negative: $radius" }
    val dx = BlockPos.getX(spot) + 0.5 - x
    val dy = BlockPos.getY(spot) + 1.0 - y
    val dz = BlockPos.getZ(spot) + 0.5 - z
    return dx * dx + dy * dy + dz * dz <= radius * radius
}

/**
 * Counts carrier orders in a row that gave no task and left the body where the order before left it. Round 10 sent
 * the carrier to the spot it stood on 171 times in 13 minutes.
 */
internal class IdleMoveGuard(private val limit: Int, private val stillSq: Double) {
    init {
        require(limit > 0 && stillSq >= 0.0) { "Bad guard limit $limit or still distance $stillSq" }
    }

    var count = 0
        private set
    private var lastX = Double.NaN
    private var lastY = Double.NaN
    private var lastZ = Double.NaN

    val tripped: Boolean get() = count >= limit

    /** Records one order sent from ([x], [y], [z]) after [tasks] tasks since the last order. */
    fun record(x: Double, y: Double, z: Double, tasks: Int) {
        val dx = x - lastX
        val dy = y - lastY
        val dz = z - lastZ
        // NaN on the first order fails the compare, so it never counts.
        val still = dx * dx + dy * dy + dz * dz <= stillSq
        count = if (tasks == 0 && still) count + 1 else 0
        lastX = x
        lastY = y
        lastZ = z
    }

    fun reset() {
        count = 0
        lastX = Double.NaN
        lastY = Double.NaN
        lastZ = Double.NaN
    }
}

private fun contains(values: LongArray, count: Int, value: Long): Boolean {
    for (i in 0 until count) if (values[i] == value) return true
    return false
}

/** Ticks a player with an empty hand takes to break a block of [hardness]: [breakTicks] at speed 1. */
internal fun bareHandBreakTicks(hardness: Float, needsTool: Boolean): Int = breakTicks(hardness, 1f, !needsTool)

/** The vanilla crack stage 0..9 after [ticks] of [total]. */
internal fun punchStage(ticks: Int, total: Int): Int {
    require(total > 0) { "Total must be positive: $total" }
    return (ticks.coerceIn(0, total) * CRACK_STAGES / total).coerceAtMost(CRACK_STAGES - 1)
}

private const val CRACK_STAGES = 10

/** Ticks of one punch: vanilla plays the hit sound every 4 ticks while a player breaks a block. */
const val PUNCH_TICKS = 4

/** The id a hand reserves cells by: one per hand, made from the clawhod's id so it lasts over a reload. */
internal fun handWorkerId(clawhod: java.util.UUID, hand: Int): java.util.UUID {
    require(hand in 0 until CLAWHOD_HANDS) { "Hand $hand is outside 0 until $CLAWHOD_HANDS" }
    return java.util.UUID(clawhod.mostSignificantBits, clawhod.leastSignificantBits xor (hand + 1L))
}

/** Client: one hand's drawn motion. Render thread only; made once per block entity. */
internal class HandMotion {
    /** Drawn position in world space; NaN until the first frame. */
    val pos = org.joml.Vector3d(Double.NaN, 0.0, 0.0)

    /** Where the leg started, in the Clawhod's ship frame (shipyard), or the world when not on a ship. */
    val from = org.joml.Vector3d()

    /** [pos] in the Clawhod's ship frame, so the ship's motion between frames carries the hand; NaN off a ship. */
    val deck = org.joml.Vector3d(Double.NaN, 0.0, 0.0)
    val prev = org.joml.Vector3d()
    var start = 0.0
    var duration = 0.0
    var target = Long.MAX_VALUE
    var punch = false
    var yaw = 0f
    var pitch = 0f
    var roll = 0f

    /** The clip drawn now and the one it blends from (indexes of the renderer's clip table; -1 for none yet). */
    var clip = -1
    var clipStart = 0.0
    var prevClip = -1
    var prevStart = 0.0
    var switchAt = 0.0

    /** The cell a place clip already played at, so it plays once for each arrival. */
    var placeTarget = Long.MAX_VALUE

    /** A cell this hand reached while it was open: it counts as open until the hand leaves, though the place fills it. */
    var openTarget = Long.MAX_VALUE

    /** 0 for the empty-hand rest position, 1 for the holding one; eased between them. */
    var homeHold = 0.0
}

/** Smooth start and stop, no overshoot: 0 at 0, 1 at 1. */
internal fun easeInOut(t: Double): Double {
    val c = t.coerceIn(0.0, 1.0)
    return if (c < HALF) 4 * c * c * c else 1 - Math.pow(-2 * c + 2, 3.0) / 2
}

/** Height a flying hand lifts at leg fraction [t]: a low arc, full height from [ARC_FULL_LENGTH] blocks up. */
internal fun legLift(t: Double, length: Double): Double =
    ARC_LIFT * minOf(1.0, length / ARC_FULL_LENGTH) * Math.sin(Math.PI * t.coerceIn(0.0, 1.0))

/**
 * How far a punching hand stands back from the cell centre at punch [phase] (0 to 1): it draws back a little
 * (wind-up), jabs in fast, then eases back (follow-through). Continuous, and [PUNCH_REST] at both ends.
 */
internal fun punchBack(phase: Double): Double {
    val p = phase.coerceIn(0.0, 1.0)
    return when {
        p < PUNCH_WIND_END -> PUNCH_REST + PUNCH_WIND * Math.sin(Math.PI * p / PUNCH_WIND_END)
        p < PUNCH_JAB_END -> PUNCH_REST - PUNCH_DEPTH * easeOut((p - PUNCH_WIND_END) / (PUNCH_JAB_END - PUNCH_WIND_END))
        else -> PUNCH_REST - PUNCH_DEPTH * (1 - easeInOut((p - PUNCH_JAB_END) / (1 - PUNCH_JAB_END)))
    }
}

/** The small press of a place, [k] = 0 to 1 after arrival: down and back up. */
internal fun placeDip(k: Double): Double = if (k <= 0.0 || k >= 1.0) 0.0 else PLACE_DIP * Math.sin(Math.PI * k)

private fun easeOut(t: Double): Double = 1 - Math.pow(1 - t.coerceIn(0.0, 1.0), 3.0)

private const val HALF = 0.5

// Hand motion values (blocks, ticks, radians), tuned to look calm.
const val ARC_LIFT = 0.5
const val ARC_FULL_LENGTH = 4.0
const val PUNCH_REST = 0.85
/** A placing hand's palm stops this far (blocks) from the cell centre: fingertips (0.41 ahead) and the clip's 0.28 reach stay outside the cell. */
const val PLACE_REST = 1.2
const val PUNCH_WIND = 0.08
const val PUNCH_DEPTH = 0.25
const val PUNCH_WIND_END = 0.45
const val PUNCH_JAB_END = 0.65
const val PLACE_DIP = 0.06
const val PLACE_DIP_TICKS = 5.0
const val IDLE_BOB = 0.03
const val IDLE_SWAY = 0.015
const val IDLE_PERIOD_TICKS = 80.0
const val TURN_TICKS = 4.0
const val MAX_PITCH = 0.5f
/** A leg for a punch start or stop at the same cell. */
const val SHIFT_TICKS = 3.0

/**
 * The "place" clip (1.375 s) plays at [PLACE_SPEED] times its speed and starts when the hand arrives at the cell.
 * Its palm reaches furthest in at 0.708 s, which is 7 ticks at that speed: the block appears then. The hand stays
 * until the clip ends (14 ticks) before it flies on.
 */
const val PLACE_SPEED = 2.0
const val PLACE_PRESS_TICKS = 7L
const val PLACE_CLIP_TICKS = 14L

/** Crossfade between two hand clips (ticks). */
const val HAND_BLEND_TICKS = 4.0

/** Ticks a hand that arrived [sinceArrival] ticks ago waits before the place press (0 when it is time). */
internal fun placeWait(sinceArrival: Long): Long = (PLACE_PRESS_TICKS - sinceArrival).coerceAtLeast(0L)

/** Ticks a hand that arrived [sinceArrival] ticks ago stays before it flies on (0 when the clip is over). */
internal fun placeHold(sinceArrival: Long): Long = (PLACE_CLIP_TICKS - sinceArrival).coerceAtLeast(0L)
