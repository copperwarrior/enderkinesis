package org.shipwrights.enderkinesis.entity

import java.util.UUID
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.NbtUtils
import net.minecraft.nbt.StringTag
import net.minecraft.nbt.Tag

/** The names one Name Eater has eaten, by plain text and, for players, by UUID; the oldest go past [cap]. */
internal class NameEaterEatenMemory(private val cap: Int = EATEN_MEMORY_CAP) {
    private val names = ArrayDeque<String>()
    private val players = ArrayDeque<UUID>()

    init {
        require(cap >= 1) { "cap $cap" }
    }

    fun has(name: String?, player: UUID?): Boolean = (name != null && name in names) || (player != null && player in players)

    fun add(name: String, player: UUID?) {
        if (name !in names) {
            names.addLast(name)
            if (names.size > cap) names.removeFirst()
        }
        if (player != null && player !in players) {
            players.addLast(player)
            if (players.size > cap) players.removeFirst()
        }
    }

    fun save(): CompoundTag = CompoundTag().apply {
        put("Names", ListTag().apply { for (n in names) add(StringTag.valueOf(n)) })
        put("Players", ListTag().apply { for (p in players) add(NbtUtils.createUUID(p)) })
    }

    fun load(tag: CompoundTag) {
        names.clear()
        players.clear()
        for (t in tag.getList("Names", Tag.TAG_STRING.toInt())) names.addLast(t.asString)
        for (t in tag.getList("Players", Tag.TAG_INT_ARRAY.toInt())) players.addLast(NbtUtils.loadUUID(t))
        while (names.size > cap) names.removeFirst()
        while (players.size > cap) players.removeFirst()
    }
}

/** Names a Name Eater keeps; far more than a village meets, so a refusal stays for good in play. */
internal const val EATEN_MEMORY_CAP = 64
