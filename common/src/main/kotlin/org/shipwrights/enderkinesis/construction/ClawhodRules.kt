package org.shipwrights.enderkinesis.construction

import it.unimi.dsi.fastutil.HashCommon
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.levelgen.structure.BoundingBox
import org.joml.Vector3dc

/** The last fetch that gave a hand nothing. It holds while the supply epoch and what the hand holds stay the same,
 *  so a refused item waits for a real change instead of a new pick at once. */
internal class FetchRefusal {
    private var item: Any? = null
    private var epoch = 0
    private var held: Any? = null
    private var count = 0

    fun refuse(item: Any, epoch: Int, held: Any?, count: Int) {
        require(count >= 0) { "Held count must not be negative: $count" }
        this.item = item
        this.epoch = epoch
        this.held = held
        this.count = count
    }

    fun refuses(item: Any, epoch: Int, held: Any?, count: Int): Boolean =
        this.item === item && this.epoch == epoch && this.held === held && this.count == count

    fun clear() {
        item = null
        held = null
    }
}

/** How many of [stack] fit in [slots]: room on stacks of the same item and tags, then empty slots. */
internal fun pickupRoom(slots: List<ItemStack>, stack: ItemStack): Int {
    if (stack.isEmpty) return 0
    var room = 0
    for (slot in slots) {
        room += when {
            slot.isEmpty -> stack.maxStackSize
            ItemStack.isSameItemSameTags(slot, stack) -> (slot.maxStackSize - slot.count).coerceAtLeast(0)
            else -> 0
        }
    }
    return room
}

/** Puts up to [limit] of [stack] in [slots], same-item stacks first; [stack] is not changed. Returns the count. */
internal fun pickupInsert(slots: MutableList<ItemStack>, stack: ItemStack, limit: Int): Int {
    require(limit >= 0) { "Limit must not be negative: $limit" }
    var left = minOf(limit, stack.count)
    for (i in slots.indices) {
        if (left == 0) break
        val slot = slots[i]
        if (slot.isEmpty || !ItemStack.isSameItemSameTags(slot, stack)) continue
        val add = minOf(left, slot.maxStackSize - slot.count)
        if (add <= 0) continue
        slot.grow(add)
        left -= add
    }
    for (i in slots.indices) {
        if (left == 0) break
        if (!slots[i].isEmpty) continue
        val add = minOf(left, stack.maxStackSize)
        slots[i] = stack.copyWithCount(add)
        left -= add
    }
    return minOf(limit, stack.count) - left
}

/**
 * Cells a pocket test reads as solid besides the cell it tests: taken PLACE cells near the carrier that no hand
 * placed yet. r24 run 3: each crow's-nest floor cell passed alone, and the batches of 3-4 shut the carrier in.
 */
internal class PretendSolids(capacity: Int) {
    init {
        require(capacity > 0) { "Capacity must be positive: $capacity" }
    }

    private val cells = LongArray(capacity)

    var size = 0
        private set

    /** A cell did not fit: the set is short of the cells taken, so the test cannot prove a way out. */
    var overflow = false
        private set

    fun clear() {
        size = 0
        overflow = false
    }

    fun add(cell: Long) {
        if (contains(cell)) return
        if (size == cells.size) {
            overflow = true
            return
        }
        cells[size++] = cell
    }

    fun contains(cell: Long): Boolean {
        for (i in 0 until size) if (cells[i] == cell) return true
        return false
    }

    /** An order-free hash of the cells and the overflow flag, for memo keys. */
    fun signature(): Long {
        var sig = if (overflow) OVERFLOW_SIG else 0L
        for (i in 0 until size) sig += HashCommon.mix(cells[i])
        return sig
    }

    private companion object {
        const val OVERFLOW_SIG = 0x5DEECE66DL
    }
}

/** Cell ([x], [y], [z]) lies within [range] (Chebyshev) of the carrier's feet ([fx], [fy], [fz]). */
@Suppress("LongParameterList") // Two unpacked cells and a range: a BlockPos pair would allocate in the pick loop.
internal fun nearFeet(fx: Int, fy: Int, fz: Int, x: Int, y: Int, z: Int, range: Int): Boolean =
    maxOf(Math.abs(x - fx), Math.abs(y - fy), Math.abs(z - fz)) <= range

/** The first cell of slab [rank] when [count] slabs share [span] cells from [min]; slab [count] starts past the end. */
internal fun zoneSlabStart(min: Int, span: Int, rank: Int, count: Int): Int {
    require(count > 0 && rank in 0..count) { "Slab $rank of $count" }
    return min + span * rank / count
}

/** No cell centre of [box] is within [reach] of [gem]; all three are in the plan's frame. */
internal fun outOfPlanReach(gem: Vector3dc, box: BoundingBox, reach: Double): Boolean {
    val dx = gem.x() - gem.x().coerceIn(box.minX() + 0.5, box.maxX() + 0.5)
    val dy = gem.y() - gem.y().coerceIn(box.minY() + 0.5, box.maxY() + 0.5)
    val dz = gem.z() - gem.z().coerceIn(box.minZ() + 0.5, box.maxZ() + 0.5)
    return dx * dx + dy * dy + dz * dz > reach * reach
}

/** The Clawhod lets its claims go when its carrier falls out of the plan's reach. Once [lost], it stays so until the fall
 *  ends: a body that falls past the plan again takes no work. */
internal fun carrierLost(falling: Boolean, lost: Boolean, outOfReach: Boolean): Boolean = falling && (lost || outOfReach)
