// TEMPORARY checklist GameTests: delete when the set is signed off
@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.gametest.checklist

import com.mojang.authlib.GameProfile
import io.netty.channel.embedded.EmbeddedChannel
import java.util.UUID
import net.minecraft.core.BlockPos
import net.minecraft.gametest.framework.GameTestHelper
import net.minecraft.network.Connection
import net.minecraft.network.ConnectionProtocol
import net.minecraft.network.PacketSendListener
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.PacketFlow
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.EquipmentSlot
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.inventory.ClickType
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.GameType
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.dimension.YgannAbyss
import org.shipwrights.enderkinesis.entity.EatenNameData
import org.shipwrights.enderkinesis.entity.NameEaterEntity
import org.shipwrights.enderkinesis.entity.NameEaterMenu
import org.shipwrights.enderkinesis.entity.releaseEatenName
import org.shipwrights.enderkinesis.entity.restoreOwner
import org.shipwrights.enderkinesis.gametest.gameTestFail
import org.shipwrights.enderkinesis.registry.EKEntities
import org.shipwrights.enderkinesis.registry.EKItems
import org.valkyrienskies.core.api.util.GameTickOnly

/** Small template, for tests whose scene is built in code, mostly in Ygann. */
internal const val PAD = "enderkinesis_gametest:checklist_pad"

/** 48 x 24 x 12: room for a 40-block chain span. */
internal const val SPAN = "enderkinesis_gametest:checklist_span"
private val SPAN_SIZE = BlockPos(48, 24, 12)

/** The world box of a [SPAN] test; GameTestHelper has no bounds getter in 1.20.1. */
internal fun spanBox(helper: GameTestHelper): AABB =
    AABB(Vec3.atLowerCornerOf(helper.absolutePos(BlockPos.ZERO)), Vec3.atLowerCornerOf(helper.absolutePos(SPAN_SIZE)))

/** Name prefix of every checklist test player, so a test can remove the players that a failed test left. */
private const val PLAYER_PREFIX = "ck-"

internal fun ygann(helper: GameTestHelper): ServerLevel =
    helper.level.server.getLevel(YgannAbyss.LEVEL_KEY) ?: gameTestFail("the GameTest world has no Ygann level")

/** Same reason as MockBuilder's connection: an EmbeddedChannel lets the VS2 physics thread corrupt its queue. */
private class SilentConnection : Connection(PacketFlow.SERVERBOUND) {
    override fun send(packet: Packet<*>) = Unit

    override fun send(packet: Packet<*>, listener: PacketSendListener?) = Unit
}

/** A player in the player list that never ticks, so it stays where the test puts it. */
internal class TestPlayer private constructor(val player: ServerPlayer, private val channel: EmbeddedChannel) {

    fun leave() {
        val list = player.server.playerList
        if (list.getPlayer(player.uuid) != null) list.remove(player)
        channel.finishAndReleaseAll()
    }

    fun moveTo(level: ServerLevel, at: Vec3) {
        player.teleportTo(level, at.x, at.y, at.z, 0f, 0f)
        level.chunkSource.move(player)
    }

    fun wearHood() = player.setItemSlot(EquipmentSlot.HEAD, ItemStack(EKItems.END_CULT_HOOD.get()))

    /** The real right-click on [eater]: Mob.interact, then the Name Eater's mobInteract. */
    fun openTrade(eater: NameEaterEntity): NameEaterMenu {
        player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY)
        player.interactOn(eater, InteractionHand.MAIN_HAND)
        return player.containerMenu as? NameEaterMenu ?: gameTestFail("the right-click opened no Name Eater trade")
    }

    fun tradeOpen(): Boolean = player.containerMenu is NameEaterMenu

    companion object {
        fun join(level: ServerLevel, at: Vec3, name: String, mode: GameType): TestPlayer {
            val full = PLAYER_PREFIX + name
            require(full.length <= MAX_NAME) { "player name too long: $full" }
            val player = ServerPlayer(level.server, level, GameProfile(UUID.randomUUID(), full))
            val connection = SilentConnection()
            val channel = EmbeddedChannel(connection)
            channel.attr(Connection.ATTRIBUTE_PROTOCOL).set(ConnectionProtocol.PLAY)
            level.server.playerList.placeNewPlayer(connection, player)
            player.setGameMode(mode)
            return TestPlayer(player, channel).also { it.moveTo(level, at) }
        }

        fun removeLeftovers(server: MinecraftServer) {
            val list = server.playerList
            for (p in list.players.filter { it.gameProfile.name.startsWith(PLAYER_PREFIX) }) list.remove(p)
        }

        private const val MAX_NAME = 16
    }
}

/** Chunks held loaded and entity-ticking by force tickets, so entities tick with no player near. */
internal class ForcedArea(private val level: ServerLevel, centre: BlockPos, radiusChunks: Int) {
    private val chunks: List<ChunkPos> = ChunkPos(centre).let { c ->
        val out = ArrayList<ChunkPos>()
        for (dx in -radiusChunks..radiusChunks) for (dz in -radiusChunks..radiusChunks) out.add(ChunkPos(c.x + dx, c.z + dz))
        out
    }

    init {
        for (c in chunks) level.setChunkForced(c.x, c.z, true)
    }

    fun ticking(): Boolean = chunks.all { level.isPositionEntityTicking(it.worldPosition) }

    fun release() {
        for (c in chunks) level.setChunkForced(c.x, c.z, false)
    }
}

/**
 * One Name Eater test scene in Ygann. A failed test leaves no clean-up, so each scene first removes what an earlier
 * scene left: test players, Name Eaters near the spot, and eaten names.
 */
internal class EaterScene(helper: GameTestHelper, val spot: BlockPos) {
    val level: ServerLevel = ygann(helper)
    val server: MinecraftServer = level.server
    private val area = ForcedArea(level, spot, 1)
    private val players = ArrayList<TestPlayer>()
    private val eaters = ArrayList<NameEaterEntity>()

    init {
        TestPlayer.removeLeftovers(server)
        for (old in level.getEntitiesOfClass(NameEaterEntity::class.java, AABB(spot).inflate(CLEAN_RANGE))) old.discard()
        clearEatenNames(server)
    }

    fun ready(): Boolean = area.ticking()

    fun at(dx: Double, dz: Double = 0.0): Vec3 = Vec3(spot.x + 0.5 + dx, spot.y.toDouble(), spot.z + 0.5 + dz)

    fun player(name: String, mode: GameType, dx: Double, target: ServerLevel = level): TestPlayer =
        TestPlayer.join(target, at(dx), name, mode).also(players::add)

    /** A Name Eater with no AI and no gravity: its aiStep still runs (Ygann check, trade reach, eat clip). */
    fun stillEater(dx: Double = 0.0, target: ServerLevel = level, at: Vec3 = at(dx)): NameEaterEntity {
        val eater = EKEntities.NAME_EATER.get().create(target) ?: gameTestFail("no Name Eater was made")
        eater.moveTo(at.x, at.y, at.z, 0f, 0f)
        eater.isNoAi = true
        eater.isNoGravity = true
        if (!target.addFreshEntity(eater)) gameTestFail("the Name Eater did not join the level")
        eaters.add(eater)
        return eater
    }

    fun close() {
        for (p in players) p.leave()
        for (e in eaters) if (!e.isRemoved) e.discard()
        clearEatenNames(server)
        area.release()
    }

    private companion object {
        const val CLEAN_RANGE = 32.0
    }
}

internal fun clearEatenNames(server: MinecraftServer) {
    for (player in EatenNameData.get(server).book.eatenPlayers.toList()) server.releaseEatenName(player)
}

internal fun isEaten(server: MinecraftServer, player: ServerPlayer): Boolean = EatenNameData.get(server).book.isEaten(player.uuid)

/** One trade through the menu, as the client's trade buttons and a click on the result slot do it. */
internal fun buy(trader: ServerPlayer, menu: NameEaterMenu, index: Int) {
    val offer = menu.offers.getOrNull(index) ?: gameTestFail("no offer $index")
    trader.inventory.add(offer.costA.copy())
    if (!offer.costB.isEmpty) trader.inventory.add(offer.costB.copy())
    menu.setSelectionHint(index)
    menu.tryMoveItems(index)
    if (menu.getSlot(RESULT_SLOT).item.isEmpty) gameTestFail("offer $index shows no result after payment")
    menu.clicked(RESULT_SLOT, 0, ClickType.PICKUP, trader)
    menu.carried = ItemStack.EMPTY
}

/** One line per offer, to compare an offer list by index: the restore owner, or the result's name. */
internal fun offerKeys(menu: NameEaterMenu): List<String> =
    menu.offers.map { o -> o.restoreOwner()?.let { "restore:$it" } ?: "item:${o.result.hoverName.string}" }

internal fun chainItems(level: ServerLevel, box: AABB): Int =
    level.getEntitiesOfClass(ItemEntity::class.java, box) { it.item.`is`(EKItems.GREAT_CHAIN.get()) }.sumOf { it.item.count }

private const val RESULT_SLOT = 2
