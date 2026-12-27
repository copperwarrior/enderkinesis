package org.shipwrights.enderkinesis.broomstick

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.LifecycleEvent
import dev.architectury.event.events.common.PlayerEvent
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.Pose
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.dimension.SselithChatTeleport
import org.shipwrights.enderkinesis.dimension.SselithParallel
import org.shipwrights.enderkinesis.dimension.SselithRepertory
import org.shipwrights.enderkinesis.dimension.Sureibjin
import org.shipwrights.enderkinesis.dimension.WeheloPocket
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.teleport.DimensionJumps
import org.shipwrights.enderkinesis.teleport.SafeTeleporter
import org.shipwrights.enderkinesis.teleport.carryShipyardEntities
import org.shipwrights.enderkinesis.teleport.relightShip
import org.shipwrights.enderkinesis.teleport.shipyardEntityIds
import org.shipwrights.enderkinesis.util.modelY
import org.shipwrights.enderkinesis.util.onServerPostTick
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.impl.game.ShipTeleportDataImpl
import org.valkyrienskies.core.internal.VsiTerrainTransferException
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld
import java.util.UUID

/**
 * A pilot who changes dimension takes the broomstick along, or gets it as an item when it cannot come. Every teleport
 * takes the pilot off the seat first, so the seat reports who leaves, and the end of the tick shows where they went:
 * by then the caller has done all its own moves and inventory changes. A pilot whom Wik'Lak saves from death always
 * gets it as an item. Server thread only.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
internal object BroomstickTravel {

    private val LOG = LogUtils.getLogger()

    /** The dream keeps nothing from outside, and a pocket's walls do not hold a ship in. */
    private val NO_SHIPS = setOf(Sureibjin.LEVEL_KEY, WeheloPocket.LEVEL_KEY)
    /** VS2 loads the ship in a tick or two. After this many the broomstick becomes an item as soon as it is loaded. */
    private const val LOAD_CAP_TICKS = 200

    /** Someone who left a seat this tick, and the places at that moment. */
    private class Departure(
        val rider: Entity, val pilot: Boolean, val seat: BroomstickSeat, val level: ServerLevel,
        val shipId: Long?, val feet: Vec3, val shipAt: Vector3d,
    ) {
        val at: Vec3 = seat.position()
        val travelled: Boolean get() = !rider.isRemoved && rider.level() !== level
        /** Wik'Lak moved the rider out of a dying body. */
        var saved = false
        val fate: BroomstickFate get() = broomstickFate(pilot && rider is ServerPlayer, travelled, saved)
    }

    /** A broomstick that goes to its saved pilot as an item. The id finds the player again after a new login or a respawn. */
    private class Salvage(val pilot: UUID, val shipId: Long, val fellIn: ServerLevel, val fell: Vec3)

    private class Trip(
        val pilot: ServerPlayer, val shipId: Long, val from: ServerLevel, val to: ServerLevel, val seat: BroomstickSeat,
        /** Riders who left the seat for the same level in the same tick. */
        val companions: List<Entity>,
        /** From the pilot's feet to the ship's position. */
        val offset: Vector3d,
        /** The riders' boxes, from the pilot's feet. */
        val riderBoxes: List<AABB>,
    ) {
        var ticks = 0
    }

    private val departures = ArrayList<Departure>()
    private val trips = ArrayList<Trip>()
    private val salvages = ArrayList<Salvage>()

    fun init() {
        onServerPostTick { server ->
            arriveAll()
            settleDepartures()
            salvages.removeIf { salvage(server, it) }
        }
        // Vanilla's changeDimension leaves the player on the vehicle of the old level.
        PlayerEvent.CHANGE_DIMENSION.register { player, _, _ ->
            if ((player.vehicle as? BroomstickSeat)?.level()?.let { it !== player.level() } == true) player.removeVehicle()
        }
        LifecycleEvent.SERVER_STOPPED.register { _ ->
            departures.clear()
            trips.clear()
            salvages.clear()
        }
    }

    /**
     * Wik'Lak calls this before it moves the dying [player] to another body. It takes them off what they ride, and a
     * broomstick they steer, or that still follows them through a portal, becomes their item.
     */
    fun leaveDyingBody(player: ServerPlayer) {
        val before = departures.size
        player.stopRiding()
        for ((i, d) in departures.withIndex()) if (d.rider === player && (i >= before || d.travelled)) d.saved = true
        trips.removeIf { trip ->
            (trip.pilot === player).also {
                if (!it) return@also
                trip.seat.endJumpHold()
                salvages.add(Salvage(player.uuid, trip.shipId, player.serverLevel(), player.position()))
            }
        }
    }

    /** The seat calls this for each rider that leaves it, except while a ship jump holds the seat. */
    fun onLeave(seat: BroomstickSeat, level: ServerLevel, rider: Entity, pilot: Boolean) {
        val ship = level.getShipManagingPos(seat.anchorBlock)
        val feet = if (rider.level() === level) rider.position() else seat.pilotFeet()
        val shipAt = ship?.transform?.positionInWorld?.let { Vector3d(it) } ?: Vector3d()
        departures.add(Departure(rider, pilot, seat, level, ship?.id, feet, shipAt))
    }

    fun isTravelling(shipId: Long): Boolean = trips.any { it.shipId == shipId } || salvages.any { it.shipId == shipId }

    private fun settleDepartures() {
        if (departures.isEmpty()) return
        val left = ArrayList(departures)
        departures.clear()
        val pilots = leavingPilots(left, { it.shipId }, { it.fate })
        val silent = HashSet<Departure>()
        for (pilot in pilots) {
            if (pilot.saved) {
                silent.add(pilot)
                salvages.add(Salvage(pilot.rider.uuid, checkNotNull(pilot.shipId), pilot.level, pilot.feet))
                continue
            }
            val to = pilot.rider.level()
            val companions = left.filter { it !== pilot && it.shipId == pilot.shipId && it.travelled && !it.saved && it.rider.level() === to }
            silent.add(pilot)
            silent.addAll(companions)
            begin(tripOf(pilot, companions))
        }
        for (d in left) if (d !in silent) {
            d.level.playSound(null, d.at.x, d.at.y, d.at.z, EKSounds.BROOMSTICK_DISMOUNT.get(), SoundSource.NEUTRAL, 1f, 1f)
        }
    }

    /** True when it is done. False while VS2 still loads the ship after a trip. */
    private fun salvage(server: MinecraftServer, s: Salvage): Boolean {
        val world = s.fellIn.shipObjectWorld
        val ship = world.loadedShips.getById(s.shipId) ?: return world.allShips.getById(s.shipId) == null
        if (BroomstickStorage.isStored(ship)) return true
        // An astrolabe can have moved the ship since the pilot left it.
        val level = server.allLevels.firstOrNull { it.dimensionId == ship.chunkClaimDimension } ?: return true
        // The respawn copy does not take the inventory of a dead player.
        val pilot = server.playerList.getPlayer(s.pilot)?.takeIf { it.isAlive }
        if (!BroomstickStorage.pickUpAfterDeath(pilot, level, ship, s.fellIn, s.fell)) LOG.error("[Broomstick] ship={} did not become an item", ship.id)
        return true
    }

    private fun tripOf(d: Departure, companions: List<Departure>): Trip {
        val pilot = d.rider as ServerPlayer
        val back = d.feet.reverse()
        val boxes = listOf(pilot.getDimensions(Pose.STANDING).makeBoundingBox(Vec3.ZERO)) +
            companions.map { it.rider.getDimensions(Pose.STANDING).makeBoundingBox(it.feet.add(back)) } +
            d.seat.passengers.map { it.boundingBox.move(back) }
        return Trip(
            pilot, checkNotNull(d.shipId), d.level, pilot.serverLevel(), d.seat, companions.map { it.rider },
            Vector3d(d.shipAt).sub(d.feet.x, d.feet.y, d.feet.z), boxes,
        )
    }

    private fun begin(trip: Trip) {
        val ship = trip.from.shipObjectWorld.loadedShips.getById(trip.shipId)
        if (ship == null || ship.chunkClaimDimension != trip.from.dimensionId || BroomstickStorage.isStored(ship)) {
            trip.seat.endJumpHold()
            return
        }
        trip.seat.holdForJump()
        BroomstickShips.forgetSeat(trip.shipId)
        val at = arrivalOf(trip, ship)
        if (at != null && move(trip, ship, at)) trips.add(trip) else becomeItem(trip, trip.from, ship)
    }

    /** Where the ship goes in the target, or null when it cannot go there. */
    private fun arrivalOf(trip: Trip, ship: LoadedServerShip): Vector3d? {
        if (trip.to.dimension() in NO_SHIPS) return null
        val group = DimensionJumps.jumpGroup(trip.from, ship.id)
        if (DimensionJumps.worldHeld(trip.from, group) || !DimensionJumps.fits(trip.to, group)) return null
        val feet = trip.pilot.position()
        val now = ship.transform.positionInWorld
        val target = Vector3d(feet.x, feet.y, feet.z).add(trip.offset)
        val ships = trip.from.shipObjectWorld.allShips
        val boxes = group.toList().mapNotNull { ships.getById(it)?.worldAABB }.map {
            AABB(it.minX(), it.minY(), it.minZ(), it.maxX(), it.maxY(), it.maxZ())
                .move(target.x - now.x(), target.y - now.y(), target.z - now.z())
        } + trip.riderBoxes.map { it.move(feet) }
        val shift = BroomstickPlace.find(trip.to, trip.pilot, boxes) ?: return null
        return target.add(shift.x, shift.y, shift.z)
    }

    /** False when VS2 did not move the ship. */
    private fun move(trip: Trip, ship: LoadedServerShip, at: Vector3d): Boolean {
        val world = trip.from.shipObjectWorld
        val id = ship.id
        val yard = ship.shipAABB?.let { shipyardEntityIds(trip.from, it, emptySet()) }.orEmpty().map { it to id }
        val modelYBefore = mapOf(id to ship.modelY)
        val data = ShipTeleportDataImpl(at, ship.transform.shipToWorldRotation, Vector3d(), Vector3d(), trip.to.dimensionId, null)
        try {
            world.teleportShipOrThrow(ship, data)
        } catch (e: VsiTerrainTransferException) {
            LOG.warn("[Broomstick] ship={} could not follow its pilot to {}", id, trip.to.dimensionId, e)
            return false
        }
        if (world.allShips.getById(id)?.chunkClaimDimension != trip.to.dimensionId) return false
        carryShipyardEntities(trip.from, trip.to, yard, modelYBefore)
        return true
    }

    private fun arriveAll() {
        if (trips.isEmpty()) return
        // An arrival can start the next trip of the same broomstick.
        val waiting = ArrayList(trips)
        trips.clear()
        for (trip in waiting) {
            val world = trip.to.shipObjectWorld
            val ship = world.loadedShips.getById(trip.shipId)
            if (ship != null) {
                arrive(trip, ship)
            } else if (world.allShips.getById(trip.shipId) == null) {
                trip.seat.endJumpHold()
            } else {
                if (++trip.ticks == LOAD_CAP_TICKS) LOG.warn("[Broomstick] ship={} is not loaded in {}", trip.shipId, trip.to.dimensionId)
                trips.add(trip)
            }
        }
    }

    private fun arrive(trip: Trip, ship: LoadedServerShip) {
        if (trip.from.dimensionType().hasSkyLight() != trip.to.dimensionType().hasSkyLight()) relightShip(trip.to, ship)
        val pilot = trip.pilot
        when {
            // A logout or a death: the broomstick stays where it is, as when that happens in flight.
            pilot.isRemoved || BroomstickStorage.isStored(ship) -> trip.seat.endJumpHold()
            pilot.level() !== trip.to -> begin(
                Trip(pilot, trip.shipId, trip.to, pilot.serverLevel(), trip.seat, trip.companions, trip.offset, trip.riderBoxes),
            )
            trip.ticks >= LOAD_CAP_TICKS -> becomeItem(trip, trip.to, ship)
            else -> {
                val riders = listOf(pilot) + trip.companions + bringSeated(trip)
                BroomstickShips.seatAfterJump(trip.to, ship, riders.filter { !it.isRemoved && it.level() === trip.to && !it.isPassenger })
                trip.seat.endJumpHold()
            }
        }
    }

    private fun becomeItem(trip: Trip, level: ServerLevel, ship: LoadedServerShip) {
        bringSeated(trip)
        trip.seat.endJumpHold()
        if (!BroomstickStorage.pickUp(trip.pilot, level, ship)) LOG.error("[Broomstick] ship={} did not become an item", ship.id)
    }

    /** Brings the riders who still wait on the seat to the pilot, and gives them as they are in the new level. */
    private fun bringSeated(trip: Trip): List<Entity> {
        val pilot = trip.pilot
        val to = pilot.serverLevel()
        return trip.seat.passengers.mapNotNull { rider ->
            // The way back out of Sselith needs this, and only the pilot said the words.
            if (rider is ServerPlayer && to.dimension() == SselithRepertory.LEVEL_KEY) SselithChatTeleport.saveReturnPoint(rider)
            val moved = SafeTeleporter.teleportToEntity(rider, to, pilot.x, pilot.y, pilot.z)
            if (moved is ServerPlayer && to.dimension() == SselithRepertory.LEVEL_KEY) SselithParallel.set(moved, SselithParallel.get(pilot))
            moved
        }
    }
}

internal enum class BroomstickFate { STAY, FOLLOW, ITEM }

/** What a broomstick does when someone leaves it. [saved] is for a rider whom Wik'Lak moved out of a dying body. */
internal fun broomstickFate(pilot: Boolean, travelled: Boolean, saved: Boolean): BroomstickFate = when {
    !pilot -> BroomstickFate.STAY
    saved -> BroomstickFate.ITEM
    travelled -> BroomstickFate.FOLLOW
    else -> BroomstickFate.STAY
}

/**
 * Of those who [left] a seat this tick, the ones a broomstick goes to: at most one for each ship. When the pilot leaves
 * first, the next rider is a pilot for a moment, so the first one counts.
 */
internal fun <T> leavingPilots(left: List<T>, shipId: (T) -> Long?, fate: (T) -> BroomstickFate): List<T> =
    left.filter { shipId(it) != null && fate(it) != BroomstickFate.STAY }.distinctBy(shipId)
