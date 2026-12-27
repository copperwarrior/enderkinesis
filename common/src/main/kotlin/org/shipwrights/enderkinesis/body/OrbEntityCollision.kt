package org.shipwrights.enderkinesis.body

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.mod.common.vsCore

@OptIn(VsBeta::class)
object OrbEntityCollision : BodyEntityCollision(vsCore.newSphereBodyShape(ORB_RADIUS), ORB_RADIUS) {

    override fun mayCollide(level: Level): Boolean =
        if (level.isClientSide) !ClientOrbRegistry.isEmpty() else !OrbBodyRegistry.hasNone()

    // The server table is empty on the client of a dedicated server; the client has its own table, sent by the server.
    override fun nearIds(level: Level): LongArray = when {
        level is ServerLevel -> OrbBodyRegistry.near(level)
        level.isClientSide -> ClientOrbRegistry.near(level)
        else -> NO_IDS
    }

    private val NO_IDS = LongArray(0)
}

private const val ORB_RADIUS = 1.5
