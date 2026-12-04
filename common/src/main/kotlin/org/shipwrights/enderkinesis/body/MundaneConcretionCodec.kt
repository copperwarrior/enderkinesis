package org.shipwrights.enderkinesis.body

import net.minecraft.nbt.CompoundTag
import net.minecraft.server.level.ServerLevel
import org.valkyrienskies.core.api.bodies.ServerVsBody

/** Stores the concretion's hold; the weld to its fragment ship is made again before the wake ends. */
internal object MundaneConcretionCodec : BodyCodec {
    override val kind: String = "mundane_concretion"

    override fun save(level: ServerLevel, body: ServerVsBody): CompoundTag {
        val tag = CompoundTag()
        val data = MundaneConcretions.get(level, body.id)
        if (data != null) tag.putByteArray("Hold", data.hold.saveBytes())
        return tag
    }

    override fun forget(level: ServerLevel, bodyId: Long) = MundaneConcretions.forget(level, bodyId)

    override fun forgetDeleted(level: ServerLevel, bodyId: Long) = MundaneConcretions.forgetDeleted(level, bodyId)

    override fun restore(level: ServerLevel, record: BodyRecord): Long? =
        MundaneConcretions.restoreStored(level, record.position, record.rotation, MundaneConcretionHold.fromBytes(record.hold.getByteArray("Hold")))

    override fun isReady(level: ServerLevel, bodyId: Long): Boolean = MundaneConcretions.isWelded(level, bodyId)
}
