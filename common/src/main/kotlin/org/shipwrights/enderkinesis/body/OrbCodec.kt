package org.shipwrights.enderkinesis.body

import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import org.joml.Vector3d
import org.joml.Vector3dc
import org.valkyrienskies.core.api.bodies.ServerVsBody

/** Keyed by the anchor, because body ids change on each restore. */
fun orbUnitKey(anchor: Vector3dc): String = "orb:" + BlockPos.containing(anchor.x(), anchor.y(), anchor.z()).asLong()

/** The orb's own body is its only member chunk: a carried orb must not freeze when its anchor chunk unloads. */
internal object OrbCodec : BodyCodec {
    override val kind: String = "orb"

    override fun save(level: ServerLevel, body: ServerVsBody): CompoundTag {
        val anchor = OrbBodyRegistry.anchorOf(level, body.id) ?: body.kinematics.position
        return CompoundTag().also {
            it.putDouble("Ax", anchor.x())
            it.putDouble("Ay", anchor.y())
            it.putDouble("Az", anchor.z())
        }
    }

    override fun forget(level: ServerLevel, bodyId: Long) = OrbBodyRegistry.remove(level, bodyId)

    override fun restore(level: ServerLevel, record: BodyRecord): Long? {
        val id = OrbOfPotentialManager.createBody(
            level, record.position, record.rotation, record.velocity, record.angularVelocity, isStatic = true,
        ) ?: return null
        val hold = record.hold
        OrbBodyRegistry.add(level, id, Vector3d(hold.getDouble("Ax"), hold.getDouble("Ay"), hold.getDouble("Az")))
        return id
    }
}
