package org.shipwrights.enderkinesis.item

import net.minecraft.world.item.Item

/** [ScrollOfUnravelling] handles the use in an event, ahead of vanilla's `LecternBlock.use`, which would open the book. */
class ScrollOfUnravellingItem(properties: Properties) : Item(properties)
