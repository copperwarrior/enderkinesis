package org.shipwrights.enderkinesis.item

import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.Tag
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResultHolder
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block

/** An item that remembers one block between two clicks. The block glows for the player who holds the item. */
interface MarkingItem {
    val markTarget: Block
    /** 0xRRGGBB. */
    val glowColor: Int
    fun marked(stack: ItemStack): OrbSelection?
    fun forget(stack: ItemStack)
}

/** A sneak-use on empty space forgets the mark. Null when it does not apply, so the item does its own use. */
fun MarkingItem.forgetOnSneakUse(level: Level, player: Player, hand: InteractionHand): InteractionResultHolder<ItemStack>? {
    val stack = player.getItemInHand(hand)
    if (!player.isSecondaryUseActive || marked(stack) == null) return null
    if (!level.isClientSide) forget(stack)
    return InteractionResultHolder.sidedSuccess(stack, level.isClientSide)
}

/** A marked block position and its dimension, kept on an item stack under an NBT key. */
data class OrbSelection(val pos: BlockPos, val dim: ResourceLocation) {

    companion object {
        /** The average colour of the orb texture, at full brightness. */
        const val ORB_GLOW: Int = 0xFFA0AB

        fun read(stack: ItemStack, key: String): OrbSelection? {
            val tag = stack.tag ?: return null
            if (!tag.contains(key, Tag.TAG_COMPOUND.toInt())) return null
            val sel = tag.getCompound(key)
            val dim = ResourceLocation.tryParse(sel.getString("Dim")) ?: return null
            return OrbSelection(BlockPos(sel.getInt("X"), sel.getInt("Y"), sel.getInt("Z")), dim)
        }

        /** The selection, or null when it is in a different dimension from [level]. */
        fun readIn(level: ServerLevel, stack: ItemStack, key: String): OrbSelection? =
            read(stack, key)?.takeIf { it.dim == level.dimension().location() }

        fun write(stack: ItemStack, key: String, pos: BlockPos, dim: ResourceLocation) {
            val sub = CompoundTag()
            sub.putInt("X", pos.x); sub.putInt("Y", pos.y); sub.putInt("Z", pos.z)
            sub.putString("Dim", dim.toString())
            stack.orCreateTag.put(key, sub)
        }

        fun clear(stack: ItemStack, key: String) {
            // An empty tag that stays would stop the item from stacking with clean ones.
            stack.removeTagKey(key)
        }
    }
}
