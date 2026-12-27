package org.shipwrights.enderkinesis.enchantment

import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.enchantment.Enchantment
import net.minecraft.world.item.enchantment.EnchantmentCategory
import org.shipwrights.enderkinesis.broomstick.BroomstickItem

// As DrinkingHornEnchantment: EnchantmentCategory is a closed enum in 1.20.1, so canEnchant gates the item; Fabric's table also needs EnchantmentHelperDrinkingHornMixin.
open class BroomstickEnchantment(rarity: Rarity, private val maxLevel: Int) :
    Enchantment(rarity, EnchantmentCategory.BREAKABLE, arrayOf(EquipmentSlot.MAINHAND, EquipmentSlot.OFFHAND)) {

    override fun canEnchant(stack: ItemStack): Boolean = stack.item is BroomstickItem

    override fun getMaxLevel(): Int = maxLevel

    override fun getMinCost(level: Int): Int = BASE_COST + (level - 1) * LEVEL_COST

    override fun getMaxCost(level: Int): Int = getMinCost(level) + COST_SPAN

    private companion object {
        const val BASE_COST = 5
        const val LEVEL_COST = 10
        const val COST_SPAN = 30
    }
}

class GoodspeedEnchantment : BroomstickEnchantment(Rarity.UNCOMMON, 3)

class AgilityEnchantment : BroomstickEnchantment(Rarity.UNCOMMON, 2)

class SidecarEnchantment : BroomstickEnchantment(Rarity.RARE, 1)
