@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import java.util.EnumSet
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.Mth
import net.minecraft.world.entity.ai.goal.Goal
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.util.blockLoaded
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.toWorldCoordinates

/** The seat (in its own frame) and breath target of a seated drake that a rescue or a lost support took away. */
internal class VoidDrakeSitReturn {
    var hasSeat = false
        private set
    var shipId = VoidDrakeLandSearch.NO_SHIP
        private set
    /** The feet cell: shipyard on a deck, else world. */
    val cell = BlockPos.MutableBlockPos()
    /** World yaw, or the yaw from the ship's heading on a deck. */
    var yaw = 0f
        private set
    var fellBack = false
    var breathFace: Direction = Direction.UP
        private set
    private var breathPos: BlockPos? = null
    private val scratch = Vector3d()

    fun remember(drake: VoidDrakeEntity, breath: BlockPos?, face: Direction) {
        val ship = drake.deckShipUnder()
        scratch.set(drake.x, drake.y, drake.z)
        ship?.transform?.worldToShip?.transformPosition(scratch)
        // Feet that sank a little into a deck, or stand on a slab, still name the cell they stand in.
        cell.set(Mth.floor(scratch.x), Mth.floor(scratch.y + HALF), Mth.floor(scratch.z))
        shipId = ship?.id ?: VoidDrakeLandSearch.NO_SHIP
        yaw = drake.yBodyRot - (ship?.let { heading(it) } ?: 0f)
        hasSeat = true
        fellBack = false
        breathPos = breath?.immutable()
        breathFace = face
    }

    fun heading(ship: Ship): Float = ship.transform.shipToWorldRotation.headingDeg(scratch)

    fun moveSeat(to: BlockPos) {
        cell.set(to)
        fellBack = true
    }

    /** The seat is reached or lost; a kept breath target still resumes when the drake sits. */
    fun dropSeat() {
        hasSeat = false
    }

    fun clear() {
        hasSeat = false
        breathPos = null
    }

    fun takeBreath(): BlockPos? = breathPos.also { breathPos = null }
}

/**
 * A seated drake that a rescue or a lost support took away walks or flies back to its seat, through the ship transform
 * on a deck, and lands there.
 * A blocked seat moves once to the nearest safe cell; a lost seat ends the return, and the normal sit rules land it.
 */
internal class VoidDrakeSitReturnGoal(private val drake: VoidDrakeEntity) : Goal() {
    // Goals are built in the Mob constructor, before the drake's own fields exist.
    private val seat: VoidDrakeSitReturn get() = drake.sitReturn
    private val world = Vector3d()
    private val cursor = BlockPos.MutableBlockPos()
    private val found = BlockPos.MutableBlockPos()
    private val approach = VoidDrakeApproach()
    private val waypoint = Vector3d()
    private val windowStart = Vector3d()
    private var windowTicks = 0
    private var repath = 0

    init {
        flags = EnumSet.of(Flag.MOVE)
    }

    override fun canUse(): Boolean =
        seat.hasSeat && drake.isTame && drake.isOrderedToSit && drake.action == VoidDrakeAction.NONE && !drake.isVehicle &&
            drake.level() is ServerLevel

    override fun canContinueToUse(): Boolean = canUse()

    override fun start() {
        windowTicks = 0
        repath = 0
        windowStart.set(drake.x, drake.y, drake.z)
        approach.setBox(drake.bbWidth * HALF, drake.bbHeight.toDouble())
    }

    override fun stop() {
        drake.navigation.stop()
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        val level = drake.level() as ServerLevel
        val ship = if (seat.shipId == VoidDrakeLandSearch.NO_SHIP) null else level.shipObjectWorld.loadedShips.getById(seat.shipId)
        if (seat.shipId != VoidDrakeLandSearch.NO_SHIP && ship == null) {
            giveUp()
            return
        }
        world.set(seat.cell.x + HALF, seat.cell.y.toDouble(), seat.cell.z + HALF)
        ship?.transform?.shipToWorld?.transformPosition(world)
        val dx = world.x - drake.x
        val dz = world.z - drake.z
        val dy = drake.y - world.y
        if (dx * dx + dz * dz < TOUCH_RADIUS * TOUCH_RADIUS && dy in -TOUCH_BELOW..TOUCH_HEIGHT) {
            arrive(level, ship)
            return
        }
        if (stuck()) {
            fallBack(level)
            return
        }
        if (!drake.isFlying && walk(level)) return
        if (!drake.isFlying) drake.takeOff()
        approach.waypoint(level, drake, world.x, world.y + HOVER, world.z, CRUISE_ABOVE, waypoint)
        drake.moveControl.setWantedPosition(waypoint.x, waypoint.y, waypoint.z, 1.0)
    }

    /** A walker keeps walking while a path ends at the seat; the path mixin of VS maps a shipyard seat into its frame. */
    private fun walk(level: ServerLevel): Boolean {
        if (--repath > 0 && !drake.navigation.isDone) return true
        repath = REPATH_TICKS
        val path = drake.navigation.createPath(seat.cell, 0) ?: return false
        val end = path.endNode ?: return false
        val endWorld = level.toWorldCoordinates(Vec3(end.x + HALF, end.y.toDouble(), end.z + HALF))
        if (endWorld.distanceToSqr(world.x, world.y, world.z) > WALK_END * WALK_END) return false
        return drake.navigation.moveTo(path, WALK_SPEED)
    }

    private fun arrive(level: ServerLevel, ship: Ship?) {
        if (!level.standable(seat.cell, cursor)) {
            fallBack(level)
            return
        }
        if (drake.isFlying) drake.setFlying(false)
        drake.navigation.stop()
        val yaw = seat.yaw + (ship?.let { seat.heading(it) } ?: 0f)
        drake.yRot = yaw
        drake.yBodyRot = yaw
        drake.yHeadRot = yaw
        seat.dropSeat()
    }

    /** The nearest safe cell around the seat, in the seat's frame; tried once, then the normal sit rules take over. */
    private fun fallBack(level: ServerLevel) {
        val c = seat.cell
        if (seat.fellBack || !level.blockLoaded(c) ||
            !level.nearestStandable(c.x + HALF, c.y.toDouble(), c.z + HALF, FALLBACK_RADIUS, c.y + FALLBACK_RISE,
                c.y - FALLBACK_RISE, cursor, found)
        ) {
            giveUp()
            return
        }
        seat.moveSeat(found)
        windowTicks = 0
        windowStart.set(drake.x, drake.y, drake.z)
    }

    private fun giveUp() {
        seat.dropSeat()
    }

    /** True once per [STUCK_WINDOW] ticks in which the drake moved less than [STUCK_MOVE] blocks. */
    private fun stuck(): Boolean {
        if (++windowTicks < STUCK_WINDOW) return false
        val moved = windowStart.distance(drake.x, drake.y, drake.z)
        windowStart.set(drake.x, drake.y, drake.z)
        windowTicks = 0
        return moved < STUCK_MOVE
    }

    private companion object {
        const val TOUCH_RADIUS = 0.8
        const val TOUCH_HEIGHT = 2.2
        const val TOUCH_BELOW = 0.6
        const val HOVER = 1.0
        const val CRUISE_ABOVE = 3.0
        const val FALLBACK_RADIUS = 4
        const val FALLBACK_RISE = 3
        const val STUCK_WINDOW = 40
        const val STUCK_MOVE = 1.0
        const val REPATH_TICKS = 10
        const val WALK_SPEED = 1.0
        const val WALK_END = 1.5
    }
}

private const val HALF = 0.5
