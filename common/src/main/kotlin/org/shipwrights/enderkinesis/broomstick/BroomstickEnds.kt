package org.shipwrights.enderkinesis.broomstick

import net.minecraft.core.BlockPos
import net.minecraft.tags.TagKey
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState

/** Which end layers of a broomstick hold a lamp block and a tail block. The ritual and the flight use the same rule. */
class BroomstickEnds {
    private var minLamp = false
    private var minTail = false
    private var maxLamp = false
    private var maxTail = false

    val anyLamp: Boolean get() = minLamp || maxLamp
    val anyTail: Boolean get() = minTail || maxTail

    /** Counts one block of the end layer with the smaller coordinate when [atMin], else of the other end layer. */
    fun add(atMin: Boolean, isLamp: Boolean, isTail: Boolean) {
        if (atMin) {
            minLamp = minLamp || isLamp
            minTail = minTail || isTail
        } else {
            maxLamp = maxLamp || isLamp
            maxTail = maxTail || isTail
        }
    }

    /** True when a broomstick with its lamp end at the smaller coordinate, or not, has a lamp and a tail there. */
    fun fly(lampAtMin: Boolean): Boolean = if (lampAtMin) minLamp && maxTail else maxLamp && minTail
}

/** The layers from end to end of [blocks], as whole cells: a lantern at an end is thinner than its cell. */
internal fun layersOf(blocks: Set<BlockPos>, alongX: Boolean): IntRange {
    val axisOf = { pos: BlockPos -> if (alongX) pos.x else pos.z }
    return blocks.minOf(axisOf)..blocks.maxOf(axisOf)
}

/** What is wrong with a build of [layers] with these ends, or null. A build with only one layer has all its blocks at "min". */
internal fun BroomstickEnds.fault(layers: IntRange, minLength: Double): BroomstickBuild.Fault? {
    val oneLayer = layers.first == layers.last
    val complete = if (oneLayer) anyLamp && anyTail else fly(lampAtMin = true) || fly(lampAtMin = false)
    return when {
        !anyLamp -> BroomstickBuild.Fault.MISSING_LAMP
        !complete -> BroomstickBuild.Fault.MISSING_TAIL
        oneLayer || layers.last - layers.first + 1 < minLength -> BroomstickBuild.Fault.TOO_SHORT
        else -> null
    }
}

internal fun BroomstickEnds.add(atMin: Boolean, state: BlockState, lamp: TagKey<Block>, tail: TagKey<Block>) =
    add(atMin, state.`is`(lamp), state.`is`(tail))

/** The end layers of the broomstick of [mark], or null when a chunk of them is not loaded. */
internal fun Level.endsOf(mark: BroomstickShip, lamp: TagKey<Block>, tail: TagKey<Block>): BroomstickEnds? {
    val ends = BroomstickEnds()
    val box = mark.box()
    val cursor = BlockPos.MutableBlockPos()
    val sides = if (mark.alongX) box.minZ..box.maxZ else box.minX..box.maxX
    // The limits of the broomstick bound these loops.
    for (atMin in ENDS) for (side in sides) for (y in box.minY..box.maxY) {
        val along = if (atMin) mark.first else mark.last
        if (mark.alongX) cursor.set(along, y, side) else cursor.set(side, y, along)
        if (!isLoaded(cursor)) return null
        ends.add(atMin, getBlockState(cursor), lamp, tail)
    }
    return ends
}

private val ENDS = booleanArrayOf(true, false)
