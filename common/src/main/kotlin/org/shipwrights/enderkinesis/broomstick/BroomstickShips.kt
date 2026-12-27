package org.shipwrights.enderkinesis.broomstick

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.PlayerEvent
import dev.architectury.event.events.common.TickEvent
import dev.architectury.networking.NetworkManager
import io.netty.buffer.Unpooled
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.registries.Registries
import net.minecraft.tags.TagKey
import net.minecraft.util.Mth
import net.minecraft.world.level.block.Block
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.level.TicketType
import net.minecraft.sounds.SoundSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import org.joml.Vector3d
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.duck.SwimmingHolder
import org.shipwrights.enderkinesis.physics.ShipGravityHold
import org.shipwrights.enderkinesis.registry.EKEntities
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.util.onServerLevelPostTick
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.util.EntityDraggingInformation
import org.valkyrienskies.mod.common.util.IEntityDraggingInformationProvider

/**
 * Broomstick ships, server side: they fly while they have a lamp and a tail, and never split; a player rides one with a right click or picks it up with a
 * shift right click when nothing else uses the click ([BroomstickClicks]). [BroomstickGuard] keeps their size. Server thread only.
 */
// VS2 marks the attachment API beta; it is the only way to tag and drive a ship.
@OptIn(GameTickOnly::class, VsBeta::class)
object BroomstickShips {

    val S2C_KNOWN: ResourceLocation = EnderkinesisMod.id("broomstick/known_ships")

    private val LOG = LogUtils.getLogger()

    private const val INPUT_DEAD_ZONE = 0.1
    private val SEATS: TagKey<Block> = TagKey.create(Registries.BLOCK, EnderkinesisMod.id("broomstick_seats"))
    /** Blocks with no block entity that have a use of their own, which can also do nothing. */
    private val ACTION: TagKey<Block> = TagKey.create(Registries.BLOCK, EnderkinesisMod.id("broomstick_action"))
    /** Blocks with a block entity but no use of their own. */
    private val NO_ACTION: TagKey<Block> = TagKey.create(Registries.BLOCK, EnderkinesisMod.id("broomstick_no_action"))
    /** An unridden broom settles with its lowest point this high over the ground. */
    private const val HOVER_OVER_GROUND = 1.5
    private const val GROUND_PROBE = 32

    // The broomsticks, by ship id, that all clients have had this session.
    private val known = Long2ObjectOpenHashMap<BroomstickClientInfo>()
    private val seats = Long2ObjectOpenHashMap<BroomstickSeat>()
    // Server thread only: the ground probe's cursor.
    private val probe = BlockPos.MutableBlockPos()

    fun init() {
        onServerLevelPostTick(TickEvent.ServerLevelTick(::tick))
        PlayerEvent.PLAYER_JOIN.register { player ->
            val ships = player.serverLevel().shipObjectWorld.allShips
            known.keys.removeIf { ships.getById(it) == null }
            sendKnown(player, known)
        }
        LifecycleEvent.SERVER_STOPPED.register { _ ->
            known.clear()
            seats.clear()
        }
        BroomstickClicks.init()
        BroomstickViewHold.init()
        BroomstickStorage.init()
        BroomstickRelease.init()
        BroomstickTravel.init()
    }

    /** True when a broomstick ship holds [pos], on either side. The client knows only the ship ids. */
    @JvmStatic
    fun isBroomstick(level: Level, pos: BlockPos): Boolean =
        if (level is ServerLevel) BroomstickGuard.broomstickAt(level, pos) != null
        else level.getShipManagingPos(pos)?.id?.let(BroomstickClientIds::contains) == true

    /** Puts [player] on the broomstick. False when it takes no rider now. */
    fun ride(player: ServerPlayer, level: ServerLevel, ship: LoadedServerShip): Boolean {
        if (player.isPassenger || BroomstickShrink.isShrinking(ship.id) || BroomstickTravel.isTravelling(ship.id)) return false
        val existing = seats.get(ship.id)
        if (existing != null && !existing.isRemoved && existing.passengers.isNotEmpty()) {
            // A Sidecar seat takes a second passenger; a full seat refuses. In a jump the seat is still in the old level.
            if (existing.level() !== level || !player.startRiding(existing)) return false
            level.playSound(null, existing.x, existing.y, existing.z, EKSounds.BROOMSTICK_MOUNT.get(), SoundSource.NEUTRAL, 1f, 1f)
            return true
        }
        val mark = ship.broomstickMark() ?: return false
        val seat = newSeat(level, ship, mark)
        if (!level.addFreshEntity(seat) || !player.startRiding(seat, true)) {
            seat.discard()
            return false
        }
        seats.put(ship.id, seat)
        level.playSound(null, seat.x, seat.y, seat.z, EKSounds.BROOMSTICK_MOUNT.get(), SoundSource.NEUTRAL, 1f, 1f)
        return true
    }

    /** The ridden seat of the broomstick of [shipId], or null. */
    fun riddenSeat(shipId: Long): BroomstickSeat? = seats.get(shipId)?.takeIf { !it.isRemoved && it.isVehicle }

    /** Seats [riders], the pilot first, on [ship] after it came to [level] from another one. With no mount sound. */
    fun seatAfterJump(level: ServerLevel, ship: LoadedServerShip, riders: List<Entity>) {
        val pilot = riders.firstOrNull() ?: return
        val mark = ship.broomstickMark() ?: return
        // The seat point reads only loaded blocks. The ship's chunks bound the loop.
        ship.activeChunksSet.forEach { x, z -> level.getChunk(x, z) }
        val seat = newSeat(level, ship, mark)
        // Until the rider's own chunk tickets work, no client gets a seat in a chunk that is not loaded.
        val chunk = seat.chunkPosition()
        level.chunkSource.addRegionTicket(TicketType.POST_TELEPORT, chunk, 1, pilot.id)
        level.getChunk(chunk.x, chunk.z)
        if (!level.addFreshEntity(seat)) return
        for (rider in riders) {
            if (!rider.startRiding(seat, true)) LOG.warn("[Broomstick] ship={} did not seat {} after a jump", ship.id, rider)
        }
        if (seat.isVehicle) seats.put(ship.id, seat) else seat.discard()
    }

    /** A seat at its place on [ship], not in the world yet. */
    private fun newSeat(level: ServerLevel, ship: LoadedServerShip, mark: BroomstickShip): BroomstickSeat {
        val seat = BroomstickSeat(EKEntities.BROOMSTICK_SEAT.get(), level)
        seat.setLayout(1 + mark.sidecar, tailDirection(mark))
        // Worked out at each mount from the blocks there now, so a changed seat block needs no stored state.
        val anchor = seatPoint(level, mark, Vector3d())
        seat.setAnchor(anchor)
        ship.shipToWorld.transformPosition(anchor)
        seat.setPos(anchor.x, anchor.y, anchor.z)
        return seat
    }

    // A PASS does not tell "no use" from "a use that did nothing here", as a launcher clicked on its side.
    internal fun hasAction(state: BlockState): Boolean =
        state.`is`(ACTION) || (state.hasBlockEntity() && !state.`is`(NO_ACTION))

    /**
     * The seat, in the shipyard, into [out]: the middle of the tops of all blocks in [SEATS], set on the top of the
     * highest block in that column so the rider sits on a real face. With no seat block: the top of the middle column.
     */
    private fun seatPoint(level: ServerLevel, mark: BroomstickShip, out: Vector3d): Vector3d {
        val cursor = BlockPos.MutableBlockPos()
        var count = 0
        var sumX = 0.0
        var sumY = 0.0
        var sumZ = 0.0
        val box = BroomstickGuard.tightBox(level, mark)
        // The limits of the broomstick bound these loops.
        for (x in box.minX..box.maxX) for (y in box.minY..box.maxY) for (z in box.minZ..box.maxZ) {
            val state = level.loadedBlockState(cursor.set(x, y, z))
            if (!state.`is`(SEATS)) continue
            val shape = state.getShape(level, cursor)
            sumX += x + 0.5
            sumY += y + (if (shape.isEmpty) 1.0 else shape.max(Direction.Axis.Y))
            sumZ += z + 0.5
            count++
        }
        if (count == 0) {
            val top = topOfColumn(level, box, (box.minX + box.maxX) / 2, (box.minZ + box.maxZ) / 2, cursor) ?: (box.maxY + 1.0)
            return out.set((box.minX + box.maxX + 1) / 2.0, top, (box.minZ + box.maxZ + 1) / 2.0)
        }
        val cx = sumX / count
        val cz = sumZ / count
        val top = topOfColumn(level, box, Mth.floor(cx), Mth.floor(cz), cursor) ?: (sumY / count)
        return out.set(cx, top, cz)
    }

    /** The top face of the highest block in the column (x, z) of [box], or null when the column is empty. */
    private fun topOfColumn(level: ServerLevel, box: BroomstickBox, x: Int, z: Int, cursor: BlockPos.MutableBlockPos): Double? {
        cursor.set(x, box.maxY, z)
        // The box height bounds the loop.
        while (cursor.y >= box.minY) {
            val state = level.loadedBlockState(cursor)
            val shape = state.getShape(level, cursor)
            if (!state.isAir && !shape.isEmpty) return cursor.y + shape.max(Direction.Axis.Y)
            cursor.move(Direction.DOWN)
        }
        return null
    }

    private fun tailDirection(mark: BroomstickShip): Direction =
        if (mark.alongX) (if (mark.lampAtMin) Direction.EAST else Direction.WEST)
        else (if (mark.lampAtMin) Direction.SOUTH else Direction.NORTH)

    /** The steering rider of the broomstick of [shipId], or null. */
    fun riderOf(shipId: Long): Entity? = seats.get(shipId)?.takeIf { !it.isRemoved }?.firstPassenger

    /** The seat waits in the old level, and its riders do not steer the ship in the new one. */
    internal fun forgetSeat(shipId: Long) {
        seats.remove(shipId)
    }

    /** Takes the riders off the broomstick of [shipId], if it has any. */
    fun releaseRider(shipId: Long) {
        val seat = seats.remove(shipId) ?: return
        seat.ejectPassengers()
        seat.discard()
    }

    private fun tick(level: ServerLevel) {
        val dimension = level.dimensionId
        for (ship in level.shipObjectWorld.loadedShips) {
            if (ship.chunkClaimDimension != dimension) continue
            val mark = ship.broomstickMark() ?: continue
            if (ship.shipAABB == null) {
                // The last block is gone: VS2 deletes the ship after this tick.
                releaseRider(ship.id)
                continue
            }
            // A broomstick is static only while it shrinks and while it is an item.
            if (!ship.isStatic) mark.updateFlies(level)
            val flags = BroomstickClientIds.flagsOf(loves = mark.love > 0, flies = !ship.isStatic && mark.flies)
            if (known.get(ship.id)?.flags != flags) {
                val info = BroomstickClientInfo(flags, mark.limits())
                known.put(ship.id, info)
                val one = Long2ObjectOpenHashMap<BroomstickClientInfo>(1).apply { put(ship.id, info) }
                for (player in level.server.playerList.players) sendKnown(player, one)
            }
            if (BroomstickStorage.isStored(ship)) {
                BroomstickStorage.keepStored(ship)
                continue
            }
            if (ship.isStatic) {
                // Shrinks are not saved, and a broomstick is free to move once it is made.
                if (!BroomstickShrink.isShrinking(ship.id)) BroomstickShrink.finish(level, ship, mark)
                continue
            }
            ship.turnOffLift()
            if (!mark.flies) {
                // With no more holds, ShipGravityHold gives the ship its gravity back.
                ship.getAttachment(BroomstickFlight::class.java)?.letGo()
                continue
            }
            ShipGravityHold.hold(level, ship)
            val flight = ship.getAttachment(BroomstickFlight::class.java)
                ?: BroomstickFlight(mark.alongX, mark.lampAtMin).also { ship.setAttachment(it) }
            flight.tune(mark.goodspeed, mark.agility)
            drive(level, ship, flight, seats.get(ship.id))
        }
        if (!seats.isEmpty()) seats.values.removeIf { it.isRemoved }
    }

    private fun drive(level: ServerLevel, ship: LoadedServerShip, flight: BroomstickFlight, seat: BroomstickSeat?) {
        val rider = seat?.takeIf { !it.isRemoved }?.firstPassenger as? Player
        if (seat == null || rider == null) {
            flight.touch(false, 0.0, 0.0, false, 0.0, 0.0, 1.0)
            if (carriesPlayer(level, ship.id)) return
            val box = ship.worldAABB
            val ground = groundTopUnder(level, (box.minX() + box.maxX()) / 2, box.minY(), (box.minZ() + box.maxZ()) / 2)
            // The target is for the centre of mass: the lowest point goes HOVER_OVER_GROUND over the ground.
            if (!ground.isNaN()) flight.settleTo(ground + HOVER_OVER_GROUND + (ship.transform.positionInWorld.y() - box.minY()))
            return
        }
        // Vanilla sends the rider's keys in ServerboundPlayerInputPacket, and its view in the rotation packets.
        val held = seat.holdsView && rider.isAlive
        val yaw = if (held) seat.heldYaw else rider.getViewYRot(1f)
        val pitch = if (held) seat.heldPitch else rider.getViewXRot(1f)
        val jumping = (rider as SwimmingHolder).`enderkinesis$isJumping`()
        flight.touch(true, deadZone(rider.zza), deadZone(rider.xxa), jumping, headingX(yaw), -Mth.sin(pitch * Mth.DEG_TO_RAD).toDouble(), headingZ(yaw))
    }

    /** True while VS2 drags a player with the ship. [EntityDraggingInformation.lastShipStoodOn] alone outlives that. */
    private fun carriesPlayer(level: ServerLevel, shipId: Long): Boolean {
        val players = level.players()
        for (i in players.indices) {
            val info = (players[i] as IEntityDraggingInformationProvider).draggingInformation
            if (info.lastShipStoodOn == shipId && info.isEntityBeingDraggedByAShip()) return true
        }
        return false
    }

    /**
     * The top of the highest world block with a collision shape under (x, fromY, z), within [GROUND_PROBE] blocks, or NaN.
     * World terrain only: ships, broomsticks among them, do not count as ground. Stops at an unloaded chunk.
     */
    private fun groundTopUnder(level: ServerLevel, x: Double, fromY: Double, z: Double): Double {
        val cursor = probe.set(x, fromY, z)
        // The probe distance bounds the loop.
        repeat(GROUND_PROBE + 1) {
            if (cursor.y < level.minBuildHeight || !level.isLoaded(cursor)) return Double.NaN
            val shape = level.getBlockState(cursor).getCollisionShape(level, cursor)
            if (!shape.isEmpty) {
                val top = cursor.y + shape.max(Direction.Axis.Y)
                if (top <= fromY) return top
            }
            cursor.move(Direction.DOWN)
        }
        return Double.NaN
    }

    private fun deadZone(input: Float): Double =
        if (kotlin.math.abs(input) < INPUT_DEAD_ZONE) 0.0 else input.toDouble().coerceIn(-1.0, 1.0)

    private fun sendKnown(player: ServerPlayer, ships: Long2ObjectOpenHashMap<BroomstickClientInfo>) {
        if (ships.isEmpty()) return
        val buf = FriendlyByteBuf(Unpooled.buffer())
        buf.writeVarInt(ships.size)
        for (entry in ships.long2ObjectEntrySet()) {
            buf.writeLong(entry.longKey)
            entry.value.write(buf)
        }
        NetworkManager.sendToPlayer(player, S2C_KNOWN, buf)
    }
}

/** What a client knows of one broomstick: its [BroomstickClientIds] flags and how big it may get. */
class BroomstickClientInfo(val flags: Byte, val limits: BroomstickLimits) {

    fun write(buf: FriendlyByteBuf) {
        buf.writeByte(flags.toInt())
        buf.writeBoolean(limits.alongX)
        buf.writeInt(limits.first)
        buf.writeInt(limits.last)
        buf.writeVarInt(limits.maxWidth)
    }

    companion object {
        fun read(buf: FriendlyByteBuf) =
            BroomstickClientInfo(buf.readByte(), BroomstickLimits(buf.readBoolean(), buf.readInt(), buf.readInt(), buf.readVarInt()))
    }
}

/** The broomsticks the server has told this client of, by ship id. Client thread only. */
object BroomstickClientIds {
    private const val LOVES = 1
    private const val FLIES = 2

    private val ids = Long2ObjectOpenHashMap<BroomstickClientInfo>()

    internal fun flagsOf(loves: Boolean, flies: Boolean): Byte =
        ((if (loves) LOVES else 0) or (if (flies) FLIES else 0)).toByte()

    fun contains(id: Long): Boolean = ids.containsKey(id)

    /** Love of the Mother. */
    fun loves(id: Long): Boolean = has(id, LOVES)

    /** False while the ritual shrinks the ship, while the broomstick is an item, and while it has no lamp or no tail. */
    fun flies(id: Long): Boolean = has(id, FLIES)

    fun limits(id: Long): BroomstickLimits? = ids.get(id)?.limits

    private fun has(id: Long, flag: Int): Boolean = ids.get(id)?.let { it.flags.toInt() and flag != 0 } == true

    /** Reads the S2C_KNOWN packet body. */
    fun read(buf: FriendlyByteBuf): Long2ObjectOpenHashMap<BroomstickClientInfo> {
        val count = buf.readVarInt()
        require(count in 0..MAX_PER_PACKET) { "broomstick id count $count" }
        val out = Long2ObjectOpenHashMap<BroomstickClientInfo>(count)
        repeat(count) { out.put(buf.readLong(), BroomstickClientInfo.read(buf)) }
        return out
    }

    fun add(values: Long2ObjectOpenHashMap<BroomstickClientInfo>) {
        ids.putAll(values)
    }

    fun clear() = ids.clear()

    private const val MAX_PER_PACKET = 1 shl 16
}
