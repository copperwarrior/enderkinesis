package org.shipwrights.enderkinesis.body

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import org.shipwrights.enderkinesis.client.GreatChainClient
import org.valkyrienskies.core.api.VsBeta

/** Entities stand on and bump into the links; the links are too heavy for an entity to push. */
@OptIn(VsBeta::class)
// Both sides list link ids in chain order, so a run of ids is a short stretch of one chain.
object GreatChainEntityCollision : BodyEntityCollision(greatChainLinkShape, GREAT_CHAIN_LINK.boundingRadius, groupSize = 16) {

    override fun mayCollide(level: Level): Boolean =
        if (level.isClientSide) !GreatChainClient.ids.isEmpty() else !GreatChains.hasNone()

    // The server table is empty on the client of a dedicated server.
    override fun nearIds(level: Level): LongArray = when {
        level is ServerLevel -> GreatChains.near(level)
        level.isClientSide -> GreatChainClient.near(level)
        else -> NO_IDS
    }

    private val NO_IDS = LongArray(0)
}
