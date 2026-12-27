package org.shipwrights.enderkinesis.body

import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import org.valkyrienskies.core.api.bodies.ServerVsBody

/** Keyed by the cage's own key, because body ids change on each restore. */
fun gamylanUnitKey(cageKey: String): String = "gamylan:$cageKey"

/**
 * Takes the cage out of the pedestals, the registry, the force listener and the clients. The contents are the caller's.
 * A cage that left for storage is no break, so its clients get no shatter.
 */
internal fun ServerLevel.discardGamylanCage(data: GamylanCageData, shatter: Boolean = true) {
    GamylanCagePedestals.forgetBody(this, data)
    GamylanCageRegistry.remove(this, data.bodyId)
    GamylanCageBodyForce.forgetBody(data.bodyId)
    GamylanCageNetwork.broadcastRemoved(this, data.bodyId, shatter)
}

/** The hold is the whole cage record, so a stored cage is in the hold only: the contents cannot be lost or doubled.
 *  A null restore keeps the stored record, so nothing is released on failure. */
internal object GamylanCageCodec : BodyCodec {
    override val kind: String = "gamylan_cage"

    override fun save(level: ServerLevel, body: ServerVsBody): CompoundTag =
        GamylanCageRegistry.get(level, body.id)?.toTag() ?: CompoundTag()

    override fun forget(level: ServerLevel, bodyId: Long) {
        val data = GamylanCageRegistry.get(level, bodyId) ?: return
        level.discardGamylanCage(data, shatter = false)
    }

    override fun restore(level: ServerLevel, record: BodyRecord): Long? {
        val data = record.hold.toGamylanCageData() ?: return null
        // A live record with this key means a wake already ran, so a second cage would double the contents.
        if (GamylanCagePersistence.forLevel(level).records.containsKey(data.key)) return null
        val id = level.createCageBody(
            data.shapeDims, data.entityCullSize, data.isTribulla,
            record.position, record.rotation, record.velocity, record.angularVelocity, record.scale, isStatic = true,
        ) ?: return null
        data.bodyId = id
        GamylanCageRegistry.add(level, data)
        GamylanCageNetwork.broadcastAdded(level, data)
        return id
    }
}
