package org.shipwrights.enderkinesis.broomstick

import net.minecraft.ChatFormatting
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtUtils
import net.minecraft.nbt.Tag
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.Entity
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.TooltipFlag
import net.minecraft.world.item.context.UseOnContext
import net.minecraft.world.item.enchantment.Enchantment
import net.minecraft.world.item.enchantment.EnchantmentHelper
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.enchantment.BroomstickEnchantment
import org.shipwrights.enderkinesis.registry.EKEnchantments
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.util.GameTickOnly

/**
 * A picked-up broomstick. The stack holds a reference to the ship (its id), not a copy; [BroomstickStorage] keeps the
 * ship out of the world until a stack puts it back. The stack also holds a picture of the blocks for the inventory.
 */
class BroomstickItem(properties: Properties) : Item(properties) {

    override fun useOn(context: UseOnContext): InteractionResult {
        val level = context.level as? ServerLevel ?: return InteractionResult.SUCCESS
        val stack = context.itemInHand
        val at = Vec3.atCenterOf(context.clickedPos.relative(context.clickedFace))
        val look = context.player?.lookAngle ?: Vec3(0.0, 0.0, 1.0)
        if (!BroomstickStorage.placeFromStack(level, stack, at, look.x, look.z, context.player)) return InteractionResult.FAIL
        if (context.player?.abilities?.instabuild != true) stack.shrink(1)
        return InteractionResult.CONSUME
    }

    override fun isEnchantable(stack: ItemStack): Boolean = stack.count == 1

    override fun getEnchantmentValue(): Int = ENCHANTABILITY

    @Suppress("unused") // Called by Forge (IForgeItem) through JVM dispatch; Fabric asks acceptsAtTable through a mixin.
    fun canApplyAtEnchantingTable(stack: ItemStack, enchantment: Enchantment): Boolean =
        acceptsAtTable(enchantment) || enchantment.category.canEnchant(stack.item)

    override fun inventoryTick(stack: ItemStack, level: Level, entity: Entity, slot: Int, selected: Boolean) {
        if (level is ServerLevel && level.gameTime % NAME_SYNC_TICKS == 0L) BroomstickStorage.syncName(level, stack)
    }

    override fun appendHoverText(stack: ItemStack, level: Level?, tooltip: MutableList<Component>, flag: TooltipFlag) {
        val name = stack.tag?.getString(TAG_SHIP_NAME)?.takeIf { it.isNotEmpty() } ?: return
        tooltip.add(Component.literal(name).withStyle(ChatFormatting.GRAY))
    }

    companion object {
        const val TAG_SHIP_ID = "ShipId"
        const val TAG_SHIP_NAME = "ShipName"
        const val TAG_ALONG_X = "AlongX"
        const val TAG_LAMP_AT_MIN = "LampAtMin"
        const val TAG_PICTURE = "Picture"
        const val TAG_PALETTE = "Palette"
        const val TAG_CELLS = "Cells"
        const val TAG_SIZE = "Size"
        private const val NAME_SYNC_TICKS = 20L
        private const val ENCHANTABILITY = 15

        @JvmStatic
        fun acceptsAtTable(enchantment: Enchantment): Boolean = enchantment is BroomstickEnchantment

        /** Cells in one picture, and the largest palette index and box offset that 8 bits hold. */
        const val MAX_CELLS = 1024
        private const val BYTE_MAX = 255
        /** Empty cells around the blocks. They set how much of a slot the picture fills. */
        private const val PICTURE_PAD = 1

        fun packCell(palette: Int, x: Int, y: Int, z: Int): Int = (palette shl 24) or (x shl 16) or (y shl 8) or z

        /** A stack for [ship], with a picture of its blocks. */
        @OptIn(GameTickOnly::class) // Called from a block use on the server thread.
        fun create(item: Item, level: ServerLevel, ship: LoadedServerShip, mark: BroomstickShip): ItemStack {
            val stack = ItemStack(item)
            val tag = stack.getOrCreateTag()
            tag.putLong(TAG_SHIP_ID, ship.id)
            ship.slug?.let { tag.putString(TAG_SHIP_NAME, it) }
            tag.putBoolean(TAG_ALONG_X, mark.alongX)
            tag.putBoolean(TAG_LAMP_AT_MIN, mark.lampAtMin)
            tag.put(TAG_PICTURE, picture(level, mark))
            val enchantments = HashMap<Enchantment, Int>()
            if (mark.goodspeed > 0) enchantments[EKEnchantments.GOODSPEED.get()] = mark.goodspeed
            if (mark.agility > 0) enchantments[EKEnchantments.AGILITY.get()] = mark.agility
            if (mark.sidecar > 0) enchantments[EKEnchantments.SIDECAR.get()] = mark.sidecar
            if (mark.love > 0) enchantments[EKEnchantments.LOVE_OF_THE_MOTHER.get()] = mark.love
            EnchantmentHelper.setEnchantments(enchantments, stack)
            return stack
        }

        private fun picture(level: ServerLevel, mark: BroomstickShip): CompoundTag {
            // The full length, so the picture keeps its size when an end block is gone.
            val blocks = BroomstickGuard.tightBox(level, mark)
            val box = if (mark.alongX) blocks.copy(minX = mark.first, maxX = mark.last) else blocks.copy(minZ = mark.first, maxZ = mark.last)
            val minX = box.minX - PICTURE_PAD
            val minY = box.minY - PICTURE_PAD
            val minZ = box.minZ - PICTURE_PAD
            val sizeX = (box.maxX + PICTURE_PAD - minX + 1).coerceAtMost(BYTE_MAX + 1)
            val sizeY = (box.maxY + PICTURE_PAD - minY + 1).coerceAtMost(BYTE_MAX + 1)
            val sizeZ = (box.maxZ + PICTURE_PAD - minZ + 1).coerceAtMost(BYTE_MAX + 1)
            val palette = ArrayList<BlockState>()
            val cells = ArrayList<Int>()
            val cursor = BlockPos.MutableBlockPos()
            // The guard keeps every block in this box, so its size bounds the loops.
            for (x in 0 until sizeX) for (y in 0 until sizeY) for (z in 0 until sizeZ) {
                val state = level.loadedBlockState(cursor.set(minX + x, minY + y, minZ + z))
                if (state.isAir || cells.size >= MAX_CELLS) continue
                var index = palette.indexOf(state)
                if (index < 0) {
                    if (palette.size > BYTE_MAX) continue
                    palette.add(state)
                    index = palette.size - 1
                }
                cells.add(packCell(index, x, y, z))
            }
            val out = CompoundTag()
            out.put(TAG_PALETTE, ListTag().apply { palette.forEach { add(NbtUtils.writeBlockState(it)) } })
            out.putIntArray(TAG_CELLS, cells.toIntArray())
            out.putIntArray(TAG_SIZE, intArrayOf(sizeX, sizeY, sizeZ))
            return out
        }

        fun readPalette(level: Level, picture: CompoundTag): List<BlockState> {
            val lookup = level.holderLookup(Registries.BLOCK)
            return picture.getList(TAG_PALETTE, Tag.TAG_COMPOUND.toInt()).map { NbtUtils.readBlockState(lookup, it as CompoundTag) }
        }
    }
}
