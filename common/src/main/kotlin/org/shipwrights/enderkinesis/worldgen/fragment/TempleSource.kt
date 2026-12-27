package org.shipwrights.enderkinesis.worldgen.fragment

import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceLocation
import org.shipwrights.enderkinesis.EnderkinesisMod

/**
 * The temple template, seated on a quarry fragment like a house: its chapel floor row goes on the pad, and the rows
 * under it sink into the rock. Its structure voids mark the rock it needs, which [seatHouse] fills.
 */
object TempleSource {
    val TEMPLE_ID = ResourceLocation(EnderkinesisMod.MOD_ID, "ygann_temple")

    /** Template cell on the chapel hall floor, where its Name Eater spawns. */
    val TEMPLE_HOME = BlockPos(11, 24, 20)

    /** The cut's ground only sets the height and gives the rock its blocks, so any ground under the footprint will do. */
    private const val MIN_COVER = 0.0

    /** The temple's floor row: its widest layer, the chapel floor. */
    fun floorRow(template: TemplateBlocks): Int {
        var bestRow = 0
        var best = -1
        for (y in 0 until template.sizeY) {
            var n = 0
            for (z in 0 until template.sizeZ) for (x in 0 until template.sizeX) {
                val state = template.states[template.index(x, y, z)]
                if (state != null && !state.isAir) n++
            }
            if (n > best) {
                best = n
                bestRow = y
            }
        }
        return bestRow
    }

    /**
     * How the temple sits, by user rule: its fragment is the template and [TempleShape]'s rock, dressed in the quarry
     * cut's own blocks. The cut sets the height (the floor row at its median ground) and gives the blocks.
     */
    fun seat(template: TemplateBlocks): SeatTemplate {
        lastSeat?.let { if (it.blocks === template) return it }
        val row = floorRow(template)
        return SeatTemplate(template, row, template.footprintMask(row), MIN_COVER, grade = false, shape = TempleShape.of(template, row))
            .also { lastSeat = it }
    }

    // TemplateBlocks.load hands out one instance until the template changes, so the seat of that instance holds.
    @Volatile private var lastSeat: SeatTemplate? = null
}
