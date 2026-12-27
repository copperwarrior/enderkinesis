package org.shipwrights.enderkinesis.entity

import dev.architectury.event.EventResult
import dev.architectury.event.events.common.ChatEvent
import dev.architectury.event.events.common.PlayerEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import java.util.EnumSet
import java.util.UUID
import net.minecraft.ChatFormatting
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.ListTag
import net.minecraft.nbt.StringTag
import net.minecraft.nbt.Tag
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ClientboundPlayerInfoUpdatePacket
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.saveddata.SavedData
import org.shipwrights.enderkinesis.EnderkinesisMod

/** Who holds an eaten player name, and the name as JSON text, for restore tags sold by any Name Eater. */
class EatenName(val holder: UUID, val nameJson: String)

/**
 * Players whose name a Name Eater holds, and the last chat lines of each player. Lines of players with a name are
 * kept only while they are online; lines of an eaten player are saved, so its Name Eater can echo them.
 */
class EatenNameBook {
    private val eaten = LinkedHashMap<UUID, EatenName>()
    private val lines = HashMap<UUID, ArrayDeque<String>>()

    val eatenPlayers: Set<UUID> get() = eaten.keys

    fun isEaten(player: UUID): Boolean = player in eaten

    fun entry(player: UUID): EatenName? = eaten[player]

    /** Marks the name of [player] as held by [holder]; false when it already was eaten, as one name has one eater. */
    fun eat(player: UUID, holder: UUID, nameJson: String): Boolean {
        if (player in eaten) return false
        eaten[player] = EatenName(holder, nameJson)
        return true
    }

    /** Gives the name of [player] back and forgets its lines; false when it was not eaten. */
    fun release(player: UUID): Boolean {
        if (eaten.remove(player) == null) return false
        lines.remove(player)
        return true
    }

    /**
     * Up to [limit] eaten players whose holder is not [self] and not loaded, in eat order, so their names stay buyable
     * when the holder is lost or far away.
     */
    fun strayNames(self: UUID, limit: Int, loaded: (UUID) -> Boolean): List<UUID> {
        val out = ArrayList<UUID>(limit)
        for ((player, entry) in eaten) {
            if (out.size >= limit) break
            if (entry.holder != self && !loaded(entry.holder)) out.add(player)
        }
        return out
    }

    /** Keeps [line] as the newest of the last [MAX_LINES] lines of [player]. */
    fun record(player: UUID, line: String) {
        val text = line.trim().take(MAX_LINE_LENGTH)
        if (text.isEmpty()) return
        val kept = lines.getOrPut(player) { ArrayDeque(MAX_LINES) }
        if (kept.size == MAX_LINES) kept.removeFirst()
        kept.addLast(text)
    }

    fun lines(player: UUID): List<String> = lines[player] ?: emptyList()

    /** Drops the lines of a player who left, unless a Name Eater holds its name. */
    fun forget(player: UUID) {
        if (player !in eaten) lines.remove(player)
    }

    fun save(tag: CompoundTag): CompoundTag {
        for ((player, entry) in eaten) {
            val one = CompoundTag()
            one.putUUID(TAG_HOLDER, entry.holder)
            one.putString(TAG_NAME, entry.nameJson)
            val list = ListTag()
            lines[player]?.forEach { list.add(StringTag.valueOf(it)) }
            one.put(TAG_LINES, list)
            tag.put(player.toString(), one)
        }
        return tag
    }

    fun load(tag: CompoundTag) {
        for (key in tag.allKeys) {
            val player = runCatching { UUID.fromString(key) }.getOrNull() ?: continue
            val one = tag.getCompound(key)
            if (!one.hasUUID(TAG_HOLDER)) continue
            eaten[player] = EatenName(one.getUUID(TAG_HOLDER), one.getString(TAG_NAME))
            val list = one.getList(TAG_LINES, Tag.TAG_STRING.toInt())
            for (i in 0 until minOf(list.size, MAX_LINES)) record(player, list.getString(i))
        }
    }

    companion object {
        const val MAX_LINES = 8

        // The vanilla chat limit.
        const val MAX_LINE_LENGTH = 256

        private const val TAG_HOLDER = "Holder"
        private const val TAG_NAME = "Name"
        private const val TAG_LINES = "Lines"
    }
}

/** Saved with the overworld, as an eaten name outlives the Name Eater being loaded and the player being online. */
class EatenNameData : SavedData() {
    val book = EatenNameBook()

    override fun save(tag: CompoundTag): CompoundTag = book.save(tag)

    companion object {
        private const val KEY = "enderkinesis_eaten_player_names"

        fun get(server: MinecraftServer): EatenNameData = server.overworld().dataStorage.computeIfAbsent(
            { EatenNameData().apply { book.load(it) } }, ::EatenNameData, KEY,
        )
    }
}

/** S2C: which players have no name, for the name tags that the client draws itself. */
val EATEN_NAMES_PACKET: ResourceLocation = EnderkinesisMod.id("name_eater/eaten_names")

private const val MAX_EATEN_ENTRIES = 10_000

/** What everyone sees in place of an eaten name: chat, tab list, death, join and advancement messages. */
private val NAMELESS: Component =
    Component.translatableWithFallback("name_eater.enderkinesis.nameless", "someone")
        .withStyle(ChatFormatting.GRAY, ChatFormatting.ITALIC)

/** Server side: the name an eaten player shows in place of its own; null when it has its name, and on clients. */
fun eatenDisplayName(player: Player): Component? {
    if (player !is ServerPlayer || !player.isNameEaten()) return null
    // A fresh copy, as some callers style the display name in place.
    return NAMELESS.copy()
}

internal fun ServerPlayer.isNameEaten(): Boolean = EatenNameData.get(server).book.isEaten(uuid)

/** Whether the entity [id] is loaded in any level. */
internal fun MinecraftServer.isEntityLoaded(id: UUID): Boolean = allLevels.any { it.getEntity(id) != null }

/** The look of this player's name that a Name Eater wears: the plain name in its team colour, with no hover or click. */
internal fun ServerPlayer.nameForEater(): Component {
    val name = Component.literal(gameProfile.name)
    val color = team?.color
    return if (color != null && color.isColor) name.withStyle(color) else name
}

/** [holder] eats this player's name, which it wears as [look]; false when a Name Eater already holds it. */
internal fun ServerPlayer.eatName(holder: UUID, look: Component): Boolean {
    val data = EatenNameData.get(server)
    if (!data.book.eat(uuid, holder, Component.Serializer.toJson(look))) return false
    data.setDirty()
    onEatenChanged(server, uuid, eaten = true)
    return true
}

/** Gives the name of [player] back, online or not; false when it was not eaten, or [holder] is given and not its eater. */
internal fun MinecraftServer.releaseEatenName(player: UUID, holder: UUID? = null): Boolean {
    val data = EatenNameData.get(this)
    if (holder != null && data.book.entry(player)?.holder != holder) return false
    if (!data.book.release(player)) return false
    data.setDirty()
    onEatenChanged(this, player, eaten = false)
    return true
}

private fun onEatenChanged(server: MinecraftServer, player: UUID, eaten: Boolean) {
    val list = server.playerList
    // Every open Name Eater trade, so a freed tag sells out everywhere at once and a new stray tag appears.
    for (viewer in list.players) (viewer.containerMenu as? NameEaterMenu)?.eater?.refreshOpenScreen()
    for (recipient in list.players) NetworkManager.sendToPlayer(recipient, EATEN_NAMES_PACKET, eatenPacket(false, eaten, listOf(player)))
    val online = list.getPlayer(player) ?: return
    list.broadcastAll(
        ClientboundPlayerInfoUpdatePacket(EnumSet.of(ClientboundPlayerInfoUpdatePacket.Action.UPDATE_DISPLAY_NAME), listOf(online)),
    )
}

private fun eatenPacket(replaceAll: Boolean, eaten: Boolean, players: Collection<UUID>): FriendlyByteBuf {
    val buf = FriendlyByteBuf(Unpooled.buffer())
    buf.writeBoolean(replaceAll)
    buf.writeBoolean(eaten)
    buf.writeVarInt(players.size)
    for (uuid in players) buf.writeUUID(uuid)
    return buf
}

/** Decoded [EATEN_NAMES_PACKET]: replace the table or not, the new state, and the players it applies to. */
class EatenNamesUpdate(val replaceAll: Boolean, val eaten: Boolean, val players: List<UUID>)

fun readEatenNames(buf: FriendlyByteBuf): EatenNamesUpdate {
    val replaceAll = buf.readBoolean()
    val eaten = buf.readBoolean()
    val count = buf.readVarInt()
    require(count in 0..MAX_EATEN_ENTRIES) { "Eaten name table too large: $count" }
    val players = ArrayList<UUID>(count)
    repeat(count) { players.add(buf.readUUID()) }
    return EatenNamesUpdate(replaceAll, eaten, players)
}

fun registerEatenPlayerNames() {
    ChatEvent.RECEIVED.register { player, message ->
        if (player != null) {
            val data = EatenNameData.get(player.server)
            data.book.record(player.uuid, message.string)
            if (data.book.isEaten(player.uuid)) data.setDirty()
        }
        EventResult.pass()
    }
    PlayerEvent.PLAYER_JOIN.register { player ->
        val eaten = EatenNameData.get(player.server).book.eatenPlayers.take(MAX_EATEN_ENTRIES)
        NetworkManager.sendToPlayer(player, EATEN_NAMES_PACKET, eatenPacket(true, true, eaten))
    }
    PlayerEvent.PLAYER_QUIT.register { player -> EatenNameData.get(player.server).book.forget(player.uuid) }
}
