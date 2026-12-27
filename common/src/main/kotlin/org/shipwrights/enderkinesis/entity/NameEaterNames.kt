package org.shipwrights.enderkinesis.entity

import com.google.gson.JsonParseException
import com.mojang.logging.LogUtils
import dev.architectury.event.EventResult
import dev.architectury.event.events.common.EntityEvent
import java.util.UUID
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.saveddata.SavedData
import org.shipwrights.enderkinesis.registry.EKItems

/**
 * Whether a Name Eater may eat the name of an entity with these traits. A player is fair game only in survival or
 * adventure; its name counts while no Name Eater holds it. End Cult gear protects a name; a Crown of the Dark Star
 * wearer counts as unnamed.
 */
@Suppress("LongParameterList") // One flag for each rule, so the rules stay pure.
internal fun nameEaterMayEat(
    alive: Boolean, named: Boolean, player: Boolean, survival: Boolean, nameEater: Boolean, endCultGear: Boolean,
    darkStarCrown: Boolean,
): Boolean = alive && named && (!player || survival) && !nameEater && !endCultGear && !darkStarCrown

internal fun LivingEntity.wearsEndCultGear(): Boolean =
    getItemBySlot(EquipmentSlot.HEAD).`is`(EKItems.END_CULT_HOOD.get()) ||
        getItemBySlot(EquipmentSlot.CHEST).`is`(EKItems.END_CULT_ROBES.get()) ||
        getItemBySlot(EquipmentSlot.LEGS).`is`(EKItems.END_CULT_ROBE_BOTTOMS.get()) ||
        getItemBySlot(EquipmentSlot.FEET).`is`(EKItems.END_CULT_SHOES.get())

internal fun LivingEntity.wearsDarkStarCrown(): Boolean = getItemBySlot(EquipmentSlot.HEAD).`is`(EKItems.CROWN_OF_THE_DARK_STAR.get())

internal fun LivingEntity.isNameEaterPrey(): Boolean = nameEaterMayEat(
    alive = isAlive,
    named = if (this is ServerPlayer) !isNameEaten() else hasCustomName(),
    player = this is Player,
    survival = this is Player && !isCreative && !isSpectator,
    nameEater = this is NameEaterEntity,
    endCultGear = wearsEndCultGear(),
    darkStarCrown = wearsDarkStarCrown(),
)

/** A player may trade with a Name Eater when it has no name (eaten), wears the Crown of the Dark Star, or the End Cult hood. */
internal fun nameEaterTrades(nameless: Boolean, darkStarCrown: Boolean, endCultHood: Boolean): Boolean =
    nameless || darkStarCrown || endCultHood

internal fun Player.mayTradeWithNameEater(): Boolean = nameEaterTrades(
    nameless = this is ServerPlayer && isNameEaten(),
    darkStarCrown = wearsDarkStarCrown(),
    endCultHood = getItemBySlot(EquipmentSlot.HEAD).`is`(EKItems.END_CULT_HOOD.get()),
)

/** Eaten names waiting for their owner to load: owner UUID to the name as JSON text. */
class NameRestoreBook {
    private val pending = LinkedHashMap<UUID, String>()

    val size: Int get() = pending.size

    fun put(owner: UUID, nameJson: String) {
        pending[owner] = nameJson
    }

    /** The name waiting for [owner], removed from the book; null when none waits. */
    fun take(owner: UUID): String? = pending.remove(owner)

    fun isEmpty(): Boolean = pending.isEmpty()

    fun save(tag: CompoundTag): CompoundTag {
        for ((owner, json) in pending) tag.putString(owner.toString(), json)
        return tag
    }

    fun load(tag: CompoundTag) {
        for (key in tag.allKeys) runCatching { UUID.fromString(key) }.getOrNull()?.let { pending[it] = tag.getString(key) }
    }
}

/** Saved with the overworld: names given back while their owner was not loaded. */
class NameRestoreData : SavedData() {
    val book = NameRestoreBook()

    override fun save(tag: CompoundTag): CompoundTag = book.save(tag)

    companion object {
        private const val KEY = "enderkinesis_name_restores"

        fun get(server: MinecraftServer): NameRestoreData = server.overworld().dataStorage.computeIfAbsent(
            { NameRestoreData().apply { book.load(it) } }, ::NameRestoreData, KEY,
        )
    }
}

/** Gives [name] back to [owner] now when it is loaded in any level, else when it next loads. */
internal fun MinecraftServer.restoreName(owner: UUID, name: Component) {
    for (level in allLevels) {
        val entity = level.getEntity(owner) ?: continue
        entity.customName = name
        return
    }
    val data = NameRestoreData.get(this)
    data.book.put(owner, Component.Serializer.toJson(name))
    data.setDirty()
}

/** Applies pending names as entities join a level; the book is empty almost always, so the check costs little. */
fun registerNameEaterRestores() {
    EntityEvent.ADD.register { entity, level ->
        if (level is ServerLevel) applyPendingName(level, entity)
        EventResult.pass()
    }
}

private fun applyPendingName(level: ServerLevel, entity: Entity) {
    val data = NameRestoreData.get(level.server)
    if (data.book.isEmpty()) return
    val json = data.book.take(entity.uuid) ?: return
    data.setDirty()
    nameFromJson(json, "restore of ${entity.uuid}")?.let { entity.customName = it }
}

private val LOG = LogUtils.getLogger()

/** The saved name text, or null with a warning when it is not valid text JSON, so a bad save loads with no name. */
internal fun nameFromJson(json: String, where: String): Component? = try {
    Component.Serializer.fromJson(json)
} catch (e: JsonParseException) {
    LOG.warn("Name Eater: bad saved name in {}: {}", where, e.message)
    null
}
