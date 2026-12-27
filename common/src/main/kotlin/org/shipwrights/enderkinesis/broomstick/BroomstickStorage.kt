package org.shipwrights.enderkinesis.broomstick

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.LifecycleEvent
import it.unimi.dsi.fastutil.longs.LongOpenHashSet
import java.util.UUID
import kotlin.math.abs
import kotlin.math.atan2
import net.minecraft.core.BlockSource
import net.minecraft.core.dispenser.DefaultDispenseItemBehavior
import net.minecraft.network.chat.Component
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.item.ItemEntity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.enchantment.EnchantmentHelper
import net.minecraft.world.level.block.DispenserBlock
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Quaterniond
import org.joml.Vector3d
import org.shipwrights.enderkinesis.dimension.SureibjinEntry
import org.shipwrights.enderkinesis.registry.EKEnchantments
import org.shipwrights.enderkinesis.registry.EKItems
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.util.hasHeightFor
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.impl.game.ShipTeleportDataImpl
import org.valkyrienskies.core.internal.VsiTerrainTransferException
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.util.IEntityDraggingInformationProvider
import org.valkyrienskies.mod.common.util.VoidAttachment
import org.valkyrienskies.mod.common.util.WorldBorderAttachment

/**
 * A broomstick that is an item stays a VS2 ship. It is made static and teleported, in its own dimension, past the
 * vanilla world bounds (Level.isInWorldBounds: |x| < 30,000,000), where no block, player or mod play can be. VS2 keeps
 * every ship loaded as a body, so it waits there as a static body until a stack teleports it back. Server thread only.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
object BroomstickStorage {

    private val LOG = LogUtils.getLogger()

    // Past the world bounds and past the largest world border (29,999,984).
    private const val WORLD_BOUND = 30_000_000.0
    private const val STORE_X = 30_000_512.0
    private const val STORE_Y = 128.0
    // Slots along z, far apart, so stored ships never touch.
    private const val STORE_SPACING = 64.0
    private const val STORE_SLOTS = 4096L
    private const val LOG_PREFIX = "[Broomstick]"

    // Stored ships already logged this session, so a restart logs each once.
    private val loggedStored = LongOpenHashSet()

    // A stack that lies on the ground tries each tick, so each missing ship is logged once.
    private val loggedMissing = LongOpenHashSet()
    private const val MIN_DIRECTION = 1.0e-4

    fun init() {
        LifecycleEvent.SERVER_STOPPED.register { _ ->
            loggedStored.clear()
            loggedMissing.clear()
        }
        LifecycleEvent.SETUP.register {
            DispenserBlock.registerBehavior(EKItems.BROOMSTICK.get(), object : DefaultDispenseItemBehavior() {
                override fun execute(source: BlockSource, stack: ItemStack): ItemStack {
                    val facing = source.blockState.getValue(DispenserBlock.FACING)
                    val at = Vec3.atCenterOf(source.pos.relative(facing))
                    val dirX = facing.stepX.toDouble()
                    val dirZ = facing.stepZ.toDouble()
                    if (placeFromStack(source.level, stack, at, dirX, dirZ, null)) stack.shrink(1)
                    return stack
                }
            })
        }
    }

    fun isStored(ship: ServerShip): Boolean = abs(ship.transform.positionInWorld.x()) > WORLD_BOUND

    /** Turns the broomstick into a stack for [player]. False while it shrinks. */
    fun pickUp(player: ServerPlayer, level: ServerLevel, ship: LoadedServerShip): Boolean {
        give(player, takeUp(level, ship, null) ?: return false)
        return true
    }

    /**
     * As [pickUp], for a pilot saved from death who is somewhere else now. With no living [pilot], the stack drops at
     * [fell] in [fellIn].
     */
    fun pickUpAfterDeath(pilot: ServerPlayer?, level: ServerLevel, ship: LoadedServerShip, fellIn: ServerLevel, fell: Vec3): Boolean {
        val stack = takeUp(level, ship, pilot) ?: return false
        if (pilot != null) give(pilot, stack) else drop(fellIn, fell, stack)
        return true
    }

    /** Stores the ship and makes its stack. [away] lets go of the ship too, wherever they are. Null while it shrinks. */
    private fun takeUp(level: ServerLevel, ship: LoadedServerShip, away: ServerPlayer?): ItemStack? {
        val mark = ship.broomstickMark() ?: return null
        if (BroomstickShrink.isShrinking(ship.id)) return null
        BroomstickShips.releaseRider(ship.id)
        val stack = BroomstickItem.create(EKItems.BROOMSTICK.get(), level, ship, mark)
        val at = ship.transform.positionInWorld
        level.playSound(null, at.x(), at.y(), at.z(), EKSounds.BROOMSTICK_PICKUP.get(), SoundSource.NEUTRAL, 1f, 1f)
        if (away != null) {
            letGo(away, ship.id)
            BroomstickRelease.hold(away, ship.id, at)
        }
        releaseStanders(level, ship)
        store(level, ship)
        return stack
    }

    private fun give(player: ServerPlayer, stack: ItemStack) {
        if (SureibjinEntry.keepForWaking(player, stack)) return
        // In creative, add() deletes a stack that has no slot and reports success.
        if (player.inventory.freeSlot >= 0 && player.inventory.add(stack)) return
        // The player can be in another level than the ship.
        drop(player.serverLevel(), player.position(), stack)
    }

    /** A stack with no thrower never makes the ship again when it lands; see [onItemTick]. */
    private fun drop(level: ServerLevel, at: Vec3, stack: ItemStack) {
        if (!level.addFreshEntity(ItemEntity(level, at.x, at.y, at.z, stack))) LOG.error("{} no room for the stack {}", LOG_PREFIX, stack.tag)
    }

    private fun store(level: ServerLevel, ship: LoadedServerShip) {
        loggedStored.add(ship.id)
        keepStored(ship)
        val slot = Math.floorMod(ship.id, STORE_SLOTS).toDouble()
        val data = ShipTeleportDataImpl(
            Vector3d(STORE_X, STORE_Y, slot * STORE_SPACING), ship.transform.shipToWorldRotation,
            Vector3d(), Vector3d(), null, null,
        )
        level.shipObjectWorld.teleportShip(ship, data)
        logStored(ship, "picked up")
    }

    /**
     * Each tick for a stored ship. VS2 adds a WorldBorderAttachment and a VoidAttachment at each load; the first pushes
     * any ship outside the border back with no static check, the second pushes it up.
     */
    fun keepStored(ship: LoadedServerShip) {
        if (!ship.isStatic) ship.isStatic = true
        if (ship.getAttachment(WorldBorderAttachment::class.java) != null) ship.removeAttachment(WorldBorderAttachment::class.java)
        ship.getAttachment(VoidAttachment::class.java)?.disableOverride = true
        if (loggedStored.add(ship.id)) logStored(ship, "stored after load")
    }

    // A check for playtests: a stored ship must stay past the world bounds.
    private fun logStored(ship: LoadedServerShip, reason: String) {
        val at = ship.transform.positionInWorld
        LOG.info("{} ship={} {} at ({}, {}, {}) static={}", LOG_PREFIX, ship.id, reason, at.x(), at.y(), at.z(), ship.isStatic)
    }

    /**
     * VS2 moves an entity that stood on a ship by the ship's move each tick, so a teleport would carry it along.
     * Entities on or in the ship's box let go of it here, and their clients are told to do the same.
     */
    private fun releaseStanders(level: ServerLevel, ship: LoadedServerShip) {
        val box = ship.worldAABB
        val area = AABB(box.minX(), box.minY(), box.minZ(), box.maxX(), box.maxY(), box.maxZ()).inflate(RELEASE_MARGIN)
        for (entity in level.getEntities(null as Entity?, area) { true }) letGo(entity, ship.id)
        val tell = area.inflate(RELEASE_TELL_RANGE)
        val from = ship.transform.positionInWorld
        for (player in level.players()) {
            if (tell.contains(player.position())) BroomstickRelease.hold(player, ship.id, from)
        }
    }

    private fun letGo(entity: Entity, shipId: Long) {
        val info = (entity as? IEntityDraggingInformationProvider)?.draggingInformation ?: return
        if (info.lastShipStoodOn != shipId) return
        info.lastShipStoodOn = null
        info.addedMovementLastTick = Vector3d()
    }

    /**
     * Teleports the ship of [stack] to [at] in [level], with its lamp end toward the horizontal ([dirX], [dirZ]). This
     * also moves a ship that is in the world, so a copied stack moves the one ship. False when the ship is gone.
     */
    @Suppress("LongParameterList") // One place: the stack, the point, the heading and who to tell.
    fun placeFromStack(level: ServerLevel, stack: ItemStack, at: Vec3, dirX: Double, dirZ: Double, player: Player?): Boolean {
        val tag = stack.tag ?: return false
        if (!tag.contains(BroomstickItem.TAG_SHIP_ID)) return false
        val shipId = tag.getLong(BroomstickItem.TAG_SHIP_ID)
        val ship = level.shipObjectWorld.allShips.getById(shipId)
        if (ship == null) {
            if (loggedMissing.add(shipId)) LOG.warn("{} ship={} of a broomstick stack does not exist", LOG_PREFIX, shipId)
            return false
        }
        // Before the riders and standers let go.
        if (!level.hasHeightFor(ship)) {
            player?.displayClientMessage(Component.translatable("message.enderkinesis.broomstick.too_tall_here"), true)
            return false
        }
        BroomstickShips.releaseRider(ship.id)
        val loaded = level.shipObjectWorld.loadedShips.getById(ship.id)
        // A ship in the world must not carry what stands on it to the new place.
        if (loaded != null && loaded.chunkClaimDimension == level.dimensionId && !isStored(loaded)) releaseStanders(level, loaded)
        val alongX = tag.getBoolean(BroomstickItem.TAG_ALONG_X)
        val sign = if (tag.getBoolean(BroomstickItem.TAG_LAMP_AT_MIN)) -1.0 else 1.0
        val frontAngle = if (alongX) atan2(sign, 0.0) else atan2(0.0, sign)
        // JOML rotationY turns the angle atan2(x, z) of a vector by its argument.
        val turn = if (dirX * dirX + dirZ * dirZ < MIN_DIRECTION) 0.0 else atan2(dirX, dirZ) - frontAngle
        val data = ShipTeleportDataImpl(
            Vector3d(at.x, at.y, at.z), Quaterniond().rotationY(turn), Vector3d(), Vector3d(), level.dimensionId, null,
        )
        try {
            level.shipObjectWorld.teleportShipOrThrow(ship, data)
        } catch (e: VsiTerrainTransferException) {
            // VS2 throws before it moves a block, so the ship stays where it was and the stack keeps it.
            LOG.warn("{} ship={} could not go to {}", LOG_PREFIX, ship.id, level.dimensionId, e)
            return false
        }
        loggedStored.remove(ship.id)
        if (stack.hasCustomHoverName()) ship.slug = stack.hoverName.string
        // VS keeps every ship loaded, so the mark is there to take the stack's enchantments.
        loaded?.getAttachment(VoidAttachment::class.java)?.disableOverride = false
        // VS2 adds it again only at the next load, so a placed broom gets a fresh one now.
        if (loaded != null && loaded.getAttachment(WorldBorderAttachment::class.java) == null) loaded.setAttachment(WorldBorderAttachment().apply { border = level.worldBorder })
        loaded?.getAttachment(BroomstickShip::class.java)?.let { mark ->
            mark.checkEndsAgain()
            mark.goodspeed = EnchantmentHelper.getItemEnchantmentLevel(EKEnchantments.GOODSPEED.get(), stack)
            mark.agility = EnchantmentHelper.getItemEnchantmentLevel(EKEnchantments.AGILITY.get(), stack)
            mark.sidecar = EnchantmentHelper.getItemEnchantmentLevel(EKEnchantments.SIDECAR.get(), stack)
            mark.love = EnchantmentHelper.getItemEnchantmentLevel(EKEnchantments.LOVE_OF_THE_MOTHER.get(), stack)
        }
        level.playSound(null, at.x, at.y, at.z, EKSounds.BROOMSTICK_PLACE.get(), SoundSource.NEUTRAL, 1f, 1f)
        return true
    }

    /**
     * An anvil name on the stack renames the ship; a ship renamed in another way renames a stack that has a name of
     * its own. [BroomstickItem.TAG_SHIP_NAME] holds the last name both agreed on.
     */
    fun syncName(level: ServerLevel, stack: ItemStack) {
        val tag = stack.tag ?: return
        if (!tag.contains(BroomstickItem.TAG_SHIP_ID)) return
        val ship = level.shipObjectWorld.allShips.getById(tag.getLong(BroomstickItem.TAG_SHIP_ID)) ?: return
        val synced = tag.getString(BroomstickItem.TAG_SHIP_NAME)
        val slug = ship.slug.orEmpty()
        if (stack.hasCustomHoverName()) {
            val custom = stack.hoverName.string
            when {
                custom != synced -> ship.slug = custom
                slug != synced -> stack.setHoverName(Component.literal(slug))
                else -> return
            }
            tag.putString(BroomstickItem.TAG_SHIP_NAME, ship.slug.orEmpty())
        } else if (slug != synced) {
            tag.putString(BroomstickItem.TAG_SHIP_NAME, slug)
        }
    }

    /** Called by ItemEntityBroomstickMixin each tick: a thrown stack makes its ship again where it lands. */
    @JvmStatic
    fun onItemTick(entity: ItemEntity, thrower: UUID?) {
        val level = entity.level() as? ServerLevel ?: return
        if (thrower == null || !entity.onGround() || entity.item.item !is BroomstickItem) return
        val look = (level.getPlayerByUUID(thrower))?.lookAngle ?: Vec3(0.0, 0.0, 1.0)
        val stack = entity.item
        if (!placeFromStack(level, stack, entity.position().add(0.0, LAND_LIFT, 0.0), look.x, look.z, null)) return
        stack.shrink(1)
        if (stack.isEmpty) entity.discard()
    }

    private const val LAND_LIFT = 0.75
    private const val RELEASE_MARGIN = 2.0
    private const val RELEASE_TELL_RANGE = 64.0

}
