package org.shipwrights.enderkinesis.gametest

import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.Container
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.item.Item
import net.minecraft.world.phys.AABB
import org.shipwrights.enderkinesis.construction.BuildJobs
import org.shipwrights.enderkinesis.construction.BuildLog
import org.shipwrights.enderkinesis.construction.PlanAnchor
import org.shipwrights.enderkinesis.construction.PlanSections

/**
 * Per item: what the open plan cells still cost against what is left in the supplies, the hands and loose on the
 * ground. A short item means a load was lost or used on a wrong cell.
 */
internal fun itemLedger(
    level: ServerLevel, sections: PlanSections, anchor: PlanAnchor, supplies: List<BlockPos>, yard: AABB, shortOnly: Boolean,
): String {
    val needs = planNeeds(level, sections, anchor)
    if (needs.isEmpty()) return "ledger: nothing left to build"
    val chests = HashMap<Item, Int>()
    for (pos in supplies) {
        val box = level.getBlockEntity(pos) as? Container ?: continue
        for (slot in 0 until box.containerSize) {
            val stack = box.getItem(slot)
            if (!stack.isEmpty) chests.merge(stack.item, stack.count, Int::plus)
        }
    }
    val hands = HashMap<Item, Int>()
    for (w in BuildJobs.get(level).relays.all) w.heldItems(hands)
    val loose = HashMap<Item, Int>()
    for (e in level.getEntitiesOfClass(ItemEntity::class.java, yard)) loose.merge(e.item.item, e.item.count, Int::plus)
    val lines = needs.entries.mapNotNull { (item, need) ->
        val c = chests[item] ?: 0
        val h = hands[item] ?: 0
        val l = loose[item] ?: 0
        val short = need - c - h - l
        if (shortOnly && short <= 0) null else "${BuildLog.itemName(item)} need=$need chests=$c hands=$h loose=$l short=${maxOf(0, short)}"
    }
    return if (lines.isEmpty()) "ledger: no item short" else lines.joinToString("; ", prefix = "ledger: ")
}
