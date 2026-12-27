package org.shipwrights.enderkinesis.entity

import net.minecraft.server.level.ServerLevel
import net.minecraft.util.RandomSource
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.worldgen.fragment.FragmentPair
import org.shipwrights.enderkinesis.worldgen.fragment.SiteKind
import org.shipwrights.enderkinesis.worldgen.fragment.VillageRecord
import org.shipwrights.enderkinesis.worldgen.fragment.YgannFragmentData

/** The village that holds ship [shipId], or null. */
internal fun ServerLevel.nameEaterVillage(shipId: Long): VillageRecord? {
    if (shipId == NO_SHIP) return null
    val villages = YgannFragmentData.get(this).villages
    for (record in villages.values) if (record.ships.containsValue(shipId)) return record
    return null
}

/** The chapel ship of [village], or [NO_SHIP] before it is built. */
internal fun chapelShip(village: VillageRecord): Long {
    val temple = village.sites.firstOrNull { it.kind == SiteKind.TEMPLE } ?: return NO_SHIP
    return village.ships.get(temple.seed)
}

/** Laid chains of [village] with a deck step-off cell at both ends; a fallback anchor below the deck is not walkable. */
internal fun ServerLevel.walkableVillagePairs(village: VillageRecord): List<FragmentPair> =
    YgannFragmentData.get(this).pairs.filter {
        it.village == village.id && it.laid && it.a.shipId != NO_SHIP && it.b.shipId != NO_SHIP &&
            it.a.anchor != null && it.b.anchor != null && it.a.stepOff != null && it.b.stepOff != null
    }

/** The chain legs from ship [from] to ship [to] over [pairs], in walk order; null when no walkable route exists. */
internal fun nameEaterRoute(from: Long, to: Long, pairs: List<FragmentPair>): List<ChainLeg>? {
    val edges = LongArray(pairs.size * 2)
    for ((k, p) in pairs.withIndex()) {
        edges[k * 2] = p.a.shipId
        edges[k * 2 + 1] = p.b.shipId
    }
    val route = villageRoute(from, to, edges) ?: return null
    val legs = ArrayList<ChainLeg>(route.size)
    var at = from
    for (k in route) {
        val p = pairs[k]
        val (near, far) = if (p.a.shipId == at) p.a to p.b else p.b to p.a
        legs.add(
            ChainLeg(
                near.shipId, checkNotNull(near.anchor), checkNotNull(near.stepOff),
                far.shipId, checkNotNull(far.anchor), checkNotNull(far.stepOff),
            ),
        )
        at = far.shipId
    }
    return legs
}

/** A trip goal from home: the chapel or a house one chain away, each about half the time; [NO_SHIP] when none. */
internal fun pickTripShip(home: Long, village: VillageRecord, pairs: List<FragmentPair>, random: RandomSource): Long {
    val chapel = chapelShip(village)
    val neighbours = pairs.mapNotNull {
        when (home) {
            it.a.shipId -> it.b.shipId
            it.b.shipId -> it.a.shipId
            else -> null
        }
    }.filter { it != chapel }
    val chapelUsable = chapel != NO_SHIP && chapel != home
    if (chapelUsable && (neighbours.isEmpty() || random.nextBoolean())) return chapel
    return if (neighbours.isEmpty()) NO_SHIP else neighbours[random.nextInt(neighbours.size)]
}
