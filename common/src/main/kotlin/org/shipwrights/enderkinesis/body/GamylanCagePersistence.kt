package org.shipwrights.enderkinesis.body

import java.util.UUID
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtUtils
import net.minecraft.nbt.Tag
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.saveddata.SavedData
import org.joml.Vector3d

/**
 * Per-dimension SavedData for the LIVE [GamylanCageData] of a dimension, keyed by [GamylanCageData.key].
 * A cage in a stored unit lives in that unit's hold instead, so no cage is in both places.
 * Cages are pure VS bodies, so HP, capture pose and break-time drops ride this data and not an entity.
 */
class GamylanCagePersistence : SavedData() {

    val records: MutableMap<String, GamylanCageData> = mutableMapOf()

    override fun save(tag: CompoundTag): CompoundTag {
        val list = ListTag()
        for (data in records.values) list.add(data.toTag())
        tag.put("cages", list)
        return tag
    }

    companion object {
        private const val NAME = "enderkinesis_gamylan_cages"

        fun forLevel(level: ServerLevel): GamylanCagePersistence =
            level.dataStorage.computeIfAbsent(::load, ::GamylanCagePersistence, NAME)

        fun markDirty(level: ServerLevel) {
            forLevel(level).setDirty()
        }

        fun load(tag: CompoundTag): GamylanCagePersistence {
            val out = GamylanCagePersistence()
            val list = tag.getList("cages", Tag.TAG_COMPOUND.toInt())
            for (i in 0 until list.size) {
                val data = list.getCompound(i).toGamylanCageData() ?: continue
                out.records[data.key] = data
            }
            return out
        }
    }
}

/** The save form of a cage, for the SavedData and for the hold of a stored unit. */
internal fun GamylanCageData.toTag(): CompoundTag {
    val d = this
    val t = CompoundTag()
    t.putString("key", d.key)
    t.putLong("bodyId", d.bodyId)
    t.put("captured", d.capturedTag)
    t.put("animation", d.animationTag)
    t.putBoolean("isTribulla", d.isTribulla)
    putVec3d(t, "origin", d.captureOrigin)
    putVec3d(t, "hover", d.hoverPos)
    t.putLong("addedAt", d.addedAtGameTime)
    t.putInt("maxHp", d.maxHp)
    t.putInt("hp", d.hp)
    putVec3d(t, "shape", d.shapeDims)
    putVec3d(t, "cull", d.entityCullSize)
    t.putString("dimId", d.dimId)
    t.putLong("fadeEnd", d.fadeEndGameTime)
    t.putBoolean("fadeDone", d.fadeComplete)
    t.putLong("lastDmg", d.lastDamageTick)
    if (d.playerProfileUuid != null) t.putUUID("uuid", d.playerProfileUuid)
    if (d.playerName != null) t.putString("name", d.playerName)
    t.putByte("custom", d.playerCustomizationByte)
    t.put("equipment", writeItems(d.playerEquipment))
    t.put("drops", writeItems(d.droppedItems))
    if (!d.displayedItem.isEmpty) t.put("displayItem", d.displayedItem.save(CompoundTag()))
    d.homePedestalPos?.let { t.put("homePedestal", NbtUtils.writeBlockPos(it)) }
    d.homePedestalShipId?.let { t.putLong("homePedestalShip", it) }
    if (d.carrierShipId != null && d.hoverInShip != null) {
        t.putLong("carrierShip", d.carrierShipId)
        putVec3d(t, "hoverInShip", d.hoverInShip)
    }
    return t
}

/** Null when [this] has no key. The terrain is not ready for a cage that was just read. */
internal fun CompoundTag.toGamylanCageData(): GamylanCageData? {
    val t = this
    val key = t.getString("key")
    if (key.isEmpty()) return null
    val uuid: UUID? = if (t.hasUUID("uuid")) t.getUUID("uuid") else null
    val name: String? = if (t.contains("name", Tag.TAG_STRING.toInt())) t.getString("name") else null
    return GamylanCageData(
        key = key,
        bodyId = t.getLong("bodyId"),
        capturedTag = t.getCompound("captured"),
        animationTag = t.getCompound("animation"),
        isTribulla = t.getBoolean("isTribulla"),
        captureOrigin = getVec3d(t, "origin"),
        hoverPos = getVec3d(t, "hover"),
        addedAtGameTime = t.getLong("addedAt"),
        maxHp = t.getInt("maxHp"),
        hp = t.getInt("hp"),
        shapeDims = getVec3d(t, "shape"),
        entityCullSize = getVec3d(t, "cull"),
        dimId = t.getString("dimId"),
        fadeEndGameTime = t.getLong("fadeEnd"),
        fadeComplete = t.getBoolean("fadeDone"),
        lastDamageTick = t.getLong("lastDmg"),
        terrainReady = false,
        playerProfileUuid = uuid,
        playerName = name,
        playerCustomizationByte = t.getByte("custom"),
        playerEquipment = readItems(t.getList("equipment", Tag.TAG_COMPOUND.toInt())),
        displayedItem = if (t.contains("displayItem", Tag.TAG_COMPOUND.toInt()))
            ItemStack.of(t.getCompound("displayItem")) else ItemStack.EMPTY,
        homePedestalPos = readBlockPos(t, "homePedestal"),
        homePedestalShipId = if (t.contains("homePedestalShip", Tag.TAG_LONG.toInt())) t.getLong("homePedestalShip") else null,
        droppedItems = ArrayList(readItems(t.getList("drops", Tag.TAG_COMPOUND.toInt()))),
        carrierShipId = if (t.contains("carrierShip", Tag.TAG_LONG.toInt())) t.getLong("carrierShip") else null,
        hoverInShip = if (t.contains("carrierShip", Tag.TAG_LONG.toInt())) getVec3d(t, "hoverInShip") else null,
    )
}

private fun readBlockPos(tag: CompoundTag, key: String): BlockPos? {
    if (!tag.contains(key, Tag.TAG_COMPOUND.toInt())) return null
    return NbtUtils.readBlockPos(tag.getCompound(key))
}

private fun writeItems(items: List<ItemStack>): ListTag {
    val list = ListTag()
    for (stack in items) list.add(stack.save(CompoundTag()))
    return list
}

private fun readItems(list: ListTag): List<ItemStack> {
    if (list.isEmpty()) return emptyList()
    return List(list.size) { ItemStack.of(list.getCompound(it)) }
}

private fun putVec3d(tag: CompoundTag, key: String, v: Vector3d) {
    tag.putDouble("${key}x", v.x)
    tag.putDouble("${key}y", v.y)
    tag.putDouble("${key}z", v.z)
}

private fun getVec3d(tag: CompoundTag, key: String): Vector3d =
    Vector3d(tag.getDouble("${key}x"), tag.getDouble("${key}y"), tag.getDouble("${key}z"))
