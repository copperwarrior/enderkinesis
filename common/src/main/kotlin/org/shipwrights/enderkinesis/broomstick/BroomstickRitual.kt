package org.shipwrights.enderkinesis.broomstick

import com.google.gson.JsonObject
import net.minecraft.core.registries.Registries
import net.minecraft.resources.ResourceLocation
import net.minecraft.sounds.SoundSource
import net.minecraft.tags.TagKey
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.ritual.RitualContext
import org.shipwrights.enderkinesis.ritual.RitualEffect
import org.shipwrights.enderkinesis.util.ServerTicks

/**
 * Ritual of the Broomstick. The first lighting shows the build region above the circle; the next lighting
 * checks the build in it and makes it a broomstick ship.
 */
class BroomstickRitual(
    val lamp: TagKey<Block>,
    val tail: TagKey<Block>,
    val region: BroomstickRegion,
    /** The fewest layers from end to end, the lamp and the tail included. */
    val minLength: Double,
    val shrinkLength: Double,
) : RitualEffect {

    override fun resolve(context: RitualContext, offered: List<ItemStack>): ItemStack {
        val level = context.level
        val center = context.center.immutable()
        // As a pedestal rite closes: the center goes out, so the player can light it again.
        val state = level.getBlockState(center)
        if (state.hasProperty(BlockStateProperties.LIT)) {
            level.setBlock(center, state.setValue(BlockStateProperties.LIT, false), Block.UPDATE_ALL_IMMEDIATE)
        }
        val circle = BroomstickCircles.find(level, center)
        if (circle == null) {
            BroomstickCircles.open(level, center, context.ritual, this)
            level.playSound(null, center.x + 0.5, center.y + 0.5, center.z + 0.5, EKSounds.BROOMSTICK_REGION_SHOW.get(), SoundSource.BLOCKS, 2f, 1f)
        } else {
            // This runs inside the lighting setBlock; the assembly must not move blocks there.
            ServerTicks.runAfter(level.server, 1) { BroomstickCircles.tryBuild(circle) }
        }
        return ItemStack.EMPTY
    }

    companion object {
        /** The "#namespace:path" block tag at [key] of [json], or null. */
        private fun blockTag(json: JsonObject, key: String): TagKey<Block>? {
            val id = json.get(key)?.takeIf { it.isJsonPrimitive }?.asString ?: return null
            if (!id.startsWith("#")) return null
            return TagKey.create(Registries.BLOCK, ResourceLocation.tryParse(id.substring(1)) ?: return null)
        }

        fun parse(json: JsonObject): BroomstickRitual? {
            val lamp = blockTag(json, "lamp") ?: return null
            val tail = blockTag(json, "tail") ?: return null
            val minLength = json.get("min_length")?.asDouble ?: return null
            val maxLength = json.get("max_length")?.asDouble ?: return null
            val maxWidth = json.get("max_width")?.asDouble ?: return null
            val shrinkLength = json.get("shrink_length")?.asDouble ?: return null
            if (maxLength <= 0.0 || maxWidth <= 0.0 || shrinkLength <= 0.0) return null
            if (minLength <= 0.0 || minLength > maxLength) return null
            return BroomstickRitual(lamp, tail, BroomstickRegion(maxLength, maxWidth), minLength, shrinkLength)
        }
    }
}

/**
 * The build region: a disc over the circle, centred on the center block, [maxLength] across and [maxWidth] high. It
 * starts one block over the center block.
 */
class BroomstickRegion(val maxLength: Double, val maxWidth: Double) {
    init {
        require(maxLength > 0.0 && maxWidth > 0.0) { "broomstick region $maxLength x $maxWidth" }
    }

    val radius: Double get() = maxLength / 2

    /** The largest horizontal cell offset from the center block that the disc holds. */
    val reach: Int = kotlin.math.floor(radius).toInt()

    /** Cell offsets over the center block that the disc touches. */
    val upCells: IntRange = 1..(kotlin.math.ceil(1.0 + maxWidth).toInt() - 1)

    /** True when the centre of the cell at this horizontal offset from the center block is in the disc. */
    fun holds(dx: Int, dz: Int): Boolean = dx * dx + dz * dz <= radius * radius
}
