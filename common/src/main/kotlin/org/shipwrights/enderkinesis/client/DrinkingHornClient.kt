package org.shipwrights.enderkinesis.client

import dev.architectury.registry.client.rendering.ColorHandlerRegistry
import dev.architectury.registry.item.ItemPropertiesRegistry
import net.minecraft.client.color.item.ItemColor
import net.minecraft.resources.ResourceLocation
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.item.hornPool
import org.shipwrights.enderkinesis.registry.EKItems

object DrinkingHornClient {

    private val FILLED = ResourceLocation(EnderkinesisMod.MOD_ID, "filled")

    fun init() {
        // The filled model carries the overlay layer; the plain model has none.
        ItemPropertiesRegistry.register(EKItems.DRINKING_HORN.get(), FILLED) { stack, _, _, _ ->
            if (stack.hornPool().isEmpty) 0f else 1f
        }
        ColorHandlerRegistry.registerItemColors(
            ItemColor { stack, tintIndex -> if (tintIndex == 1) stack.hornPool().color or OPAQUE else -1 },
            EKItems.DRINKING_HORN.get(),
        )
    }

    private const val OPAQUE = 0xFF000000.toInt()
}
