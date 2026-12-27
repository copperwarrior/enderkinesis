package org.shipwrights.enderkinesis.broomstick

/** A box of whole block cells in the shipyard. Each max is the last cell in the box. */
data class BroomstickBox(val minX: Int, val minY: Int, val minZ: Int, val maxX: Int, val maxY: Int, val maxZ: Int) {

    fun contains(x: Int, y: Int, z: Int): Boolean = x in minX..maxX && y in minY..maxY && z in minZ..maxZ

    fun including(x: Int, y: Int, z: Int): BroomstickBox =
        if (contains(x, y, z)) this
        else BroomstickBox(minOf(minX, x), minOf(minY, y), minOf(minZ, z), maxOf(maxX, x), maxOf(maxY, y), maxOf(maxZ, z))

    fun across(alongX: Boolean): Int = if (alongX) maxZ - minZ + 1 else maxX - minX + 1

    val height: Int get() = maxY - minY + 1
}

/**
 * The size a broomstick may have. Its blocks stay between the layers [first] and [last] that it was made with, as its
 * scale comes from that length. The box around all its blocks stays at most [maxWidth] across and high.
 */
data class BroomstickLimits(val alongX: Boolean, val first: Int, val last: Int, val maxWidth: Int) {

    /** The box around [blocks] and the cell, or null when a block in the cell makes the broomstick too big. */
    fun grown(blocks: BroomstickBox, x: Int, y: Int, z: Int): BroomstickBox? {
        if ((if (alongX) x else z) !in first..last) return null
        val box = blocks.including(x, y, z)
        // The ritual measures block shapes, so slabs can span one cell more. Such a side may stay, but not grow.
        val fits = box.across(alongX) <= maxOf(maxWidth, blocks.across(alongX)) && box.height <= maxOf(maxWidth, blocks.height)
        return box.takeIf { fits }
    }

    /** Every cell that can hold a block of a broomstick with [some] of its blocks known. */
    fun reach(some: BroomstickBox): BroomstickBox {
        val more = maxWidth - 1
        return if (alongX) BroomstickBox(first, some.minY - more, some.minZ - more, last, some.maxY + more, some.maxZ + more)
        else BroomstickBox(some.minX - more, some.minY - more, first, some.maxX + more, some.maxY + more, last)
    }
}
