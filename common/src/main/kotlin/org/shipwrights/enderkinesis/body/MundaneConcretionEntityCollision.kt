package org.shipwrights.enderkinesis.body

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.Level
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.client.MundaneConcretionClient
import org.shipwrights.enderkinesis.util.TICKS_PER_SECOND
import org.shipwrights.enderkinesis.util.hitboxMass
import org.valkyrienskies.core.api.VsBeta

@OptIn(VsBeta::class)
object MundaneConcretionEntityCollision : BodyEntityCollision(concretionBodyShape, CONCRETION.boundingRadius) {

    override fun mayCollide(level: Level): Boolean =
        if (level.isClientSide) !MundaneConcretionClient.ids.isEmpty() else !MundaneConcretions.hasNone()

    // The server table is empty on the client of a dedicated server.
    override fun nearIds(level: Level): LongArray = when {
        level is ServerLevel -> MundaneConcretions.near(level)
        level.isClientSide -> MundaneConcretionClient.near(level)
        else -> NO_IDS
    }

    // Only the client sees its own player stopped, so that player's push comes back as a packet.
    override fun onBlocked(entity: Entity, level: Level, bodyId: Long, blocked: Vec3, tickMovement: Vec3) {
        if (level is ServerLevel) {
            val box = entity.boundingBox
            MundaneConcretions.pushFromEntity(
                level, bodyId, Vector3d(blocked.x, blocked.y, blocked.z),
                Vector3d(tickMovement.x, tickMovement.y, tickMovement.z).mul(TICKS_PER_SECOND.toDouble()),
                Vector3d(box.center.x, box.center.y, box.center.z), entity.hitboxMass(),
            )
        } else if (level.isClientSide) {
            MundaneConcretionClient.sendPush(entity, level, bodyId, blocked, tickMovement)
        }
    }

    private val NO_IDS = LongArray(0)
}
