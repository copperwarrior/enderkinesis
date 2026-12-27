package org.shipwrights.enderkinesis.body

import it.unimi.dsi.fastutil.longs.Long2DoubleOpenHashMap

/** Adds the kg of [links] links of [linkMass] each to the ship ends of a chain, in equal parts for each anchored end. */
internal fun Long2DoubleOpenHashMap.addChainShare(links: Int, linkMass: Double, a: GreatChainAnchorRef?, b: GreatChainAnchorRef?) {
    val ends = (if (a != null) 1 else 0) + (if (b != null) 1 else 0)
    if (ends == 0 || links <= 0) return
    val share = links * linkMass / ends
    if (a != null && a.shipId != NO_SHIP) addTo(a.shipId, share)
    if (b != null && b.shipId != NO_SHIP) addTo(b.shipId, share)
}
