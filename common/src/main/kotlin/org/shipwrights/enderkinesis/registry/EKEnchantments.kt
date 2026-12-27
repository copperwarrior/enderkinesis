package org.shipwrights.enderkinesis.registry

import dev.architectury.registry.registries.DeferredRegister
import dev.architectury.registry.registries.RegistrySupplier
import net.minecraft.core.registries.Registries
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.enchantment.Enchantment
import net.minecraft.world.item.enchantment.EnchantmentHelper
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.enchantment.AgilityEnchantment
import org.shipwrights.enderkinesis.enchantment.DeepDraughtEnchantment
import org.shipwrights.enderkinesis.enchantment.GoodspeedEnchantment
import org.shipwrights.enderkinesis.enchantment.HealthToTheCompanyEnchantment
import org.shipwrights.enderkinesis.enchantment.LoveOfTheMotherEnchantment
import org.shipwrights.enderkinesis.enchantment.PerpetualStewEnchantment
import org.shipwrights.enderkinesis.enchantment.SidecarEnchantment

object EKEnchantments {
    val ENCHANTMENTS: DeferredRegister<Enchantment> =
        DeferredRegister.create(EnderkinesisMod.MOD_ID, Registries.ENCHANTMENT)

    val LOVE_OF_THE_MOTHER: RegistrySupplier<Enchantment> =
        ENCHANTMENTS.register("love_of_the_mother") { LoveOfTheMotherEnchantment() }

    val DEEP_DRAUGHT: RegistrySupplier<Enchantment> =
        ENCHANTMENTS.register("deep_draught") { DeepDraughtEnchantment() }

    val HEALTH_TO_THE_COMPANY: RegistrySupplier<Enchantment> =
        ENCHANTMENTS.register("health_to_the_company") { HealthToTheCompanyEnchantment() }

    val PERPETUAL_STEW: RegistrySupplier<Enchantment> =
        ENCHANTMENTS.register("perpetual_stew") { PerpetualStewEnchantment() }

    val GOODSPEED: RegistrySupplier<Enchantment> =
        ENCHANTMENTS.register("goodspeed") { GoodspeedEnchantment() }

    val AGILITY: RegistrySupplier<Enchantment> =
        ENCHANTMENTS.register("agility") { AgilityEnchantment() }

    val SIDECAR: RegistrySupplier<Enchantment> =
        ENCHANTMENTS.register("sidecar") { SidecarEnchantment() }

    @JvmStatic
    fun holdsLoveOfTheMother(player: Player): Boolean =
        EnchantmentHelper.getItemEnchantmentLevel(LOVE_OF_THE_MOTHER.get(), player.mainHandItem) > 0

    fun register() = ENCHANTMENTS.register()
}
