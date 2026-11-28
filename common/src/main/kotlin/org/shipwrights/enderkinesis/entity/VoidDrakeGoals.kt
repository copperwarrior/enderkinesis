@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import java.util.EnumSet
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.Mth
import net.minecraft.world.entity.ai.goal.Goal
import net.minecraft.world.entity.ai.goal.LookAtPlayerGoal
import net.minecraft.world.entity.ai.goal.WaterAvoidingRandomStrollGoal
import net.minecraft.world.entity.player.Player
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.barnacle.YgannBarnacleGeometry
import org.shipwrights.enderkinesis.barnacle.YgannBarnacleLimbNetwork
import org.shipwrights.enderkinesis.blockentity.YgannBarnacleBlockEntity
import org.shipwrights.enderkinesis.dimension.YgannAbyss
import org.shipwrights.enderkinesis.util.blockLoaded
import org.shipwrights.enderkinesis.util.colliderClip
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.getShipsIntersecting
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.toWorldCoordinates

/** World point of the first collider within [depth] blocks below, or null. The clip sees ship decks too. */
internal fun VoidDrakeEntity.groundBelow(depth: Int): Vec3? {
    // From inside the body: feet that sank into a moving deck would start the ray inside it, and that ray misses.
    val from = position().add(0.0, GROUND_CLIP_LIFT, 0.0)
    val to = position().add(0.0, -depth.toDouble(), 0.0)
    if (!level().blockLoaded(BlockPos.containing(to))) return null
    val hit = level().clip(colliderClip(from, to, this))
    return if (hit.type == HitResult.Type.BLOCK) hit.location else null
}

private const val GROUND_CLIP_LIFT = 0.5

/**
 * Sits a tamed drake told to sit once it stands; the only owner of the sitting pose. Vanilla SitWhenOrderedToGoal checks
 * onGround only, which flickers for a drake on a moving VS deck; a deck right under the feet counts here too.
 */
internal class VoidDrakeSitGoal(private val drake: VoidDrakeEntity) : Goal() {
    init {
        flags = EnumSet.of(Flag.JUMP, Flag.MOVE)
    }

    override fun canUse(): Boolean =
        drake.isTame && drake.isOrderedToSit && !drake.isInWaterOrBubble && !drake.sitReturn.hasSeat &&
            // A flyer needs real contact: a deck below in passing must not stop its flight to the nearest ship seat.
            (drake.onGround() || (!drake.isFlying && drake.groundBelow(1) != null))

    override fun canContinueToUse(): Boolean = drake.isOrderedToSit && !drake.isFlying

    override fun start() {
        // A flyer that already touches ground or deck has nothing to land on: it only changes mode.
        if (drake.isFlying) drake.setFlying(false)
        drake.navigation.stop()
        drake.setInSittingPose(true)
        drake.resumeReturnBreath()
    }

    override fun stop() {
        drake.setInSittingPose(false)
    }
}

/**
 * Flying tamed drake comes down. Told to sit in the air, it flies to the nearest standable ship cell and lands there;
 * with no ship near, or beside a standing owner, it drops onto the ground or deck below.
 */
internal class VoidDrakeTamedLandGoal(private val drake: VoidDrakeEntity) : Goal() {
    private val spot = ShipPoint()
    private val up = Vector3d()
    private val local = Vector3d()
    private val cursor = BlockPos.MutableBlockPos()
    private val cell = BlockPos.MutableBlockPos()
    private val feet = BlockPos.MutableBlockPos()
    private var onShip = false
    private var searching = false
    private val search = VoidDrakeLandSearch()
    private var landY = 0.0
    private var ticks = 0
    private var retargets = 0
    private var nextCheck = 0
    private val approach = VoidDrakeApproach()
    private val waypoint = Vector3d()
    private val rejects = VoidDrakeSeatRejects()
    // Stuck check: where the drake was at the start of this window.
    private val windowStart = Vector3d()
    private var windowTicks = 0

    init {
        flags = EnumSet.of(Flag.MOVE)
    }

    override fun canUse(): Boolean {
        if (!drake.isTame || !drake.isFlying || drake.action != VoidDrakeAction.NONE) return false
        // A new sit order may try every seat again.
        if (!drake.isOrderedToSit) rejects.clear()
        // Not tickCount % N: Mob runs canUse only on ticks where server tick + id is even, so a modulo gate can never match.
        if (drake.tickCount < nextCheck) return false
        nextCheck = drake.tickCount + CHECK_PERIOD
        val level = drake.level() as? ServerLevel ?: return false
        if (drake.isOrderedToSit && findShipSeat(level)) {
            onShip = true
            return true
        }
        onShip = false
        searching = false
        val ground = drake.groundBelow(PROBE)
        if (ground == null) {
            // Told to sit over the void with no deck near: look farther, over whole hulls, until something is found.
            if (!drake.isOrderedToSit) return false
            searching = true
            search.reset()
            search.rejects = rejects
            return true
        }
        landY = ground.y
        if (drake.isOrderedToSit) return true
        // Only once the gap flight reached a standing owner at the same height, and not straight after take-off:
        // landing short of the owner restarts the follow goal's failed walk, and the drake hops between the modes.
        val owner = drake.owner ?: return false
        if (drake.patrolShip() != null) return false
        return drake.modeAge >= MIN_FLIGHT_TICKS && owner.onGround() && owner.distanceToSqr(drake) < OWNER_NEAR * OWNER_NEAR &&
            Math.abs(owner.y - landY) < SAME_LEVEL
    }

    /**
     * The best standable top cell on any upright loaded ship within [SEAT_SEARCH]: nearest by world distance, a rise
     * over the drake counting [RISE_COST] times, and never a seat it already failed to reach.
     */
    private fun findShipSeat(level: ServerLevel): Boolean {
        var best = SEAT_SEARCH * SEAT_SEARCH
        var shipsSeen = 0
        for (ship in level.getShipsIntersecting(drake.boundingBox.inflate(SEAT_SEARCH))) {
            if (++shipsSeen > MAX_SHIPS) break
            ship.transform.shipToWorldRotation.transform(up.set(0.0, 1.0, 0.0))
            val box = ship.shipAABB ?: continue
            if (up.y < MIN_UPRIGHT) continue
            ship.transform.worldToShip.transformPosition(local.set(drake.x, drake.y, drake.z))
            // The nearest columns lie around the drake's point clamped into the ship box.
            val bx = Math.floor(local.x.coerceIn(box.minX().toDouble(), box.maxX() - 1.0)).toInt()
            val bz = Math.floor(local.z.coerceIn(box.minZ().toDouble(), box.maxZ() - 1.0)).toInt()
            val top = box.maxY() - 1
            val bottom = Math.max(box.minY(), top - MAX_SCAN)
            for (dx in -SEAT_COLUMNS..SEAT_COLUMNS) for (dz in -SEAT_COLUMNS..SEAT_COLUMNS) {
                val feetY = level.topFeetY(bx + dx, bz + dz, top, bottom, cursor)
                if (feetY == Int.MIN_VALUE || rejects.contains(ship.id, bx + dx, feetY, bz + dz)) continue
                ship.transform.shipToWorld.transformPosition(up.set(bx + dx + HALF, feetY.toDouble(), bz + dz + HALF))
                val rise = Math.max(0.0, up.y - drake.y)
                val d = up.distanceSquared(drake.x, drake.y, drake.z) + (RISE_COST * RISE_COST - 1.0) * rise * rise
                if (d >= best) continue
                best = d
                spot.shipId = ship.id
                spot.local.set(bx + dx + HALF, feetY.toDouble(), bz + dz + HALF)
            }
        }
        return best < SEAT_SEARCH * SEAT_SEARCH
    }

    override fun start() {
        ticks = 0
        retargets = 0
        approach.setBox(drake.bbWidth * HALF, drake.bbHeight.toDouble())
        windowStart.set(drake.x, drake.y, drake.z)
        windowTicks = 0
    }

    override fun canContinueToUse(): Boolean =
        drake.isFlying && (ticks < MAX_TICKS || (searching && drake.isOrderedToSit))

    override fun stop() {
        // Out of time short of the seat: the next try picks another one.
        if (onShip && drake.isFlying && ticks >= MAX_TICKS && retargets <= MAX_RETARGETS) {
            rejects.add(spot.shipId, Mth.floor(spot.local.x), Mth.floor(spot.local.y), Mth.floor(spot.local.z))
        }
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        ticks++
        if ((onShip || searching) && stuck()) {
            reject()
            return
        }
        if (searching) {
            tickSearch()
            return
        }
        if (onShip) {
            tickShipSeat()
            return
        }
        if (drake.y - landY < TOUCH_DOWN) {
            drake.setFlying(false)
            return
        }
        drake.moveControl.setWantedPosition(drake.x, landY, drake.z, DESCEND_SPEED)
    }

    private fun tickShipSeat() {
        val level = drake.level() as ServerLevel
        if (spot.resolve(level) == null) {
            retarget(level)
            return
        }
        val w = spot.world
        val dx = w.x - drake.x
        val dz = w.z - drake.z
        val dy = drake.y - w.y
        if (dx * dx + dz * dz < TOUCH_RADIUS * TOUCH_RADIUS && dy in 0.0..TOUCH_HEIGHT) {
            feet.set(spot.local.x, spot.local.y, spot.local.z)
            // VS carries the seated drake with the ship from here; a blocked seat sends it to the next nearest.
            if (level.standable(feet, cursor)) drake.setFlying(false) else reject()
            return
        }
        // From above: a seat over the drake or past a hull is reached by a climb, never through the hull.
        approach.waypoint(level, drake, w.x, w.y + HOVER, w.z, CRUISE_ABOVE, waypoint)
        drake.moveControl.setWantedPosition(waypoint.x, waypoint.y, waypoint.z, 1.0)
    }

    private fun tickSearch() {
        val level = drake.level() as ServerLevel
        val land = search.step(level, drake) ?: return
        val dx = land.x - drake.x
        val dz = land.z - drake.z
        val dy = drake.y - land.y
        if (dx * dx + dz * dz < TOUCH_RADIUS * TOUCH_RADIUS && dy in -TOUCH_RADIUS..TOUCH_HEIGHT) {
            drake.setFlying(false)
            return
        }
        approach.waypoint(level, drake, land.x, land.y + HOVER, land.z, CRUISE_ABOVE, waypoint)
        drake.moveControl.setWantedPosition(waypoint.x, waypoint.y, waypoint.z, 1.0)
    }

    /** True once per [STUCK_WINDOW] ticks in which the drake moved less than [STUCK_MOVE] blocks. */
    private fun stuck(): Boolean {
        if (++windowTicks < STUCK_WINDOW) return false
        val moved = windowStart.distance(drake.x, drake.y, drake.z)
        windowStart.set(drake.x, drake.y, drake.z)
        windowTicks = 0
        return moved < STUCK_MOVE
    }

    /** The seat or land point was not reached: it is never picked again for this sit order, and the next one is. */
    private fun reject() {
        val level = drake.level() as ServerLevel
        if (searching) {
            val p = search.targetLocal
            rejects.add(search.targetShip, Mth.floor(p.x()), Mth.floor(p.y()), Mth.floor(p.z()))
            search.reset()
            return
        }
        rejects.add(spot.shipId, Mth.floor(spot.local.x), Mth.floor(spot.local.y), Mth.floor(spot.local.z))
        retarget(level)
    }

    private fun retarget(level: ServerLevel) {
        if (++retargets > MAX_RETARGETS || !findShipSeat(level)) {
            ticks = MAX_TICKS
            return
        }
    }

    private companion object {
        const val OWNER_NEAR = 4.0
        const val SAME_LEVEL = 3.0
        const val MIN_FLIGHT_TICKS = 40L
        const val CHECK_PERIOD = 10
        const val PROBE = 24
        const val MAX_TICKS = 400
        const val TOUCH_DOWN = 1.2
        const val DESCEND_SPEED = 0.8
        const val SEAT_SEARCH = 24.0
        const val SEAT_COLUMNS = 4
        const val MAX_SHIPS = 6
        const val MAX_SCAN = 48
        const val MAX_RETARGETS = 4
        const val MIN_UPRIGHT = 0.85
        const val TOUCH_RADIUS = 0.8
        const val TOUCH_HEIGHT = 2.2
        const val HOVER = 1.0
        const val HALF = 0.5
        const val CRUISE_ABOVE = 3.0
        /** A seat this much over the drake counts this many times its rise, so seats at or below come first. */
        const val RISE_COST = 2.0
        const val STUCK_WINDOW = 40
        const val STUCK_MOVE = 1.0
    }
}

/** Wolf-like follow: walks (onto decks too, as VS paths across frames), flies over gaps, teleports when far. */
internal class VoidDrakeFollowOwnerGoal(private val drake: VoidDrakeEntity) : Goal() {
    private var repath = 0
    private var pathedX = 0.0
    private var pathedY = 0.0
    private var pathedZ = 0.0
    private val arrival = VoidDrakeArrival()

    init {
        flags = EnumSet.of(Flag.MOVE, Flag.LOOK)
    }

    private fun ownerDistSqr(): Double = drake.owner?.distanceToSqr(drake) ?: 0.0

    override fun canUse(): Boolean {
        val owner = drake.owner ?: return false
        if (!drake.isTame || drake.isOrderedToSit || owner.isSpectator || !owner.isAlive) return false
        if (patrolling()) return false
        return drake.action == VoidDrakeAction.NONE && ownerDistSqr() > START * START
    }

    override fun canContinueToUse(): Boolean =
        !drake.isOrderedToSit && drake.owner?.isAlive == true && ownerDistSqr() > STOP * STOP && !patrolling()

    /** Around the owner's ship the patrol goal keeps the drake; follow only when it is outside that space. */
    private fun patrolling(): Boolean = drake.patrolShip()?.let { drake.nearPatrolShip(it) } ?: false

    override fun start() {
        repath = 0
    }

    override fun stop() {
        drake.navigation.stop()
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        val owner = drake.owner ?: return
        drake.lookControl.setLookAt(owner, LOOK_TURN, drake.maxHeadXRot.toFloat())
        if (ownerDistSqr() > TELEPORT * TELEPORT) {
            teleportNear()
            return
        }
        if (drake.isFlying) {
            drake.moveControl.setWantedPosition(owner.x, owner.y + 1.0, owner.z, 1.0)
            return
        }
        if (--repath > 0) return
        repath = REPATH_TICKS
        // A new path restarts the walk at its first node, which stutters; keep the current one while the owner stays put.
        if (!drake.navigation.isDone && owner.distanceToSqr(pathedX, pathedY, pathedZ) < REPATH_MOVE * REPATH_MOVE) return
        pathedX = owner.x; pathedY = owner.y; pathedZ = owner.z
        val path = drake.navigation.createPath(owner, 0)
        // Fly only over a real gap: a walk that ends near the owner still walks, though canReach() is false for it.
        // A path on a ship has shipyard nodes, so the end goes back to world space first.
        val end = path?.endNode
        val endWorld = end?.let { drake.level().toWorldCoordinates(Vec3(it.x + HALF, it.y.toDouble(), it.z + HALF)) }
        val gap = endWorld == null || owner.distanceToSqr(endWorld) > GAP * GAP
        // Take off only after a while on the ground; a fresh landing first walks what path it has.
        if (gap && drake.modeAge >= MIN_GROUND_TICKS) {
            drake.setFlying(true)
        } else if (path != null) {
            drake.navigation.moveTo(path, WALK_SPEED)
        }
    }

    private fun teleportNear() {
        val owner = drake.owner ?: return
        val level = drake.level() as? ServerLevel ?: return
        if (!arrival.find(level, owner, drake.random)) return
        drake.moveTo(arrival.pos.x, arrival.pos.y, arrival.pos.z, drake.yRot, drake.xRot)
        drake.setFlying(arrival.flying)
    }

    companion object {
        const val START = 8.0
        private const val STOP = 2.5
        private const val TELEPORT = 16.0
        private const val REPATH_TICKS = 10
        private const val WALK_SPEED = 1.0
        private const val LOOK_TURN = 10f
        private const val GAP = 3.0
        private const val HALF = 0.5
        private const val MIN_GROUND_TICKS = 40L
        private const val REPATH_MOVE = 1.5
    }
}

/** Walks about. On a deck the target is a deck cell in the shipyard, which VS's path mixin maps into the drake's frame. */
internal class VoidDrakeStrollGoal(private val drake: VoidDrakeEntity) : WaterAvoidingRandomStrollGoal(drake, STROLL_SPEED) {
    private val local = Vector3d()
    private val cursor = BlockPos.MutableBlockPos()
    private val cell = BlockPos.MutableBlockPos()

    override fun canUse(): Boolean =
        !drake.isFlying && !drake.isInSittingPose && drake.action == VoidDrakeAction.NONE && super.canUse()

    override fun canContinueToUse(): Boolean = !drake.isFlying && super.canContinueToUse()

    override fun getPosition(): Vec3? {
        val ship = drake.deckShipUnder() ?: return super.getPosition()
        val level = drake.level() as? ServerLevel ?: return null
        ship.transform.worldToShip.transformPosition(local.set(drake.x, drake.y, drake.z))
        if (!level.randomStandable(local.x, local.y, local.z, DECK_RADIUS, DECK_RISE, drake.random, DECK_TRIES, cursor, cell)) {
            return null
        }
        return Vec3(cell.x + HALF, cell.y.toDouble(), cell.z + HALF)
    }

    private companion object {
        const val STROLL_SPEED = 0.7
        const val DECK_RADIUS = 8
        const val DECK_RISE = 3
        const val DECK_TRIES = 10
        const val HALF = 0.5
    }
}

/** Free flight through open air, never toward the void floor; in Ygann the legs are long. */
internal class VoidDrakeFlyWanderGoal(private val drake: VoidDrakeEntity) : Goal() {
    private val target = Vector3d()
    private var ticks = 0
    private var maxTicks = SHORT_MAX_TICKS

    init {
        flags = EnumSet.of(Flag.MOVE)
    }

    override fun canUse(): Boolean {
        if (!drake.isFlying || drake.isTame || drake.action != VoidDrakeAction.NONE) return false
        if (drake.random.nextInt(CHANCE) != 0) return false
        return pickTarget()
    }

    private fun pickTarget(): Boolean {
        val level = drake.level()
        val long = level.dimension() == YgannAbyss.LEVEL_KEY
        val floor = level.minBuildHeight + MIN_ABOVE_FLOOR
        val ceiling = level.maxBuildHeight - MIN_BELOW_TOP
        repeat(TRIES) {
            val angle = drake.random.nextDouble() * 2 * Math.PI
            val dist = if (long) LONG_MIN + drake.random.nextDouble() * (LONG_MAX - LONG_MIN) else drake.random.nextDouble() * RANGE
            val rise = if (long) LONG_RISE else RISE
            val tx = drake.x + Math.cos(angle) * dist
            val tz = drake.z + Math.sin(angle) * dist
            val ty = (drake.y + (drake.random.nextDouble() * 2 - 1) * rise).coerceIn(floor.toDouble(), ceiling.toDouble())
            if (!clearLine(tx, ty, tz, if (long) LONG_SEGMENTS else 1)) return@repeat
            target.set(tx, ty, tz)
            maxTicks = if (long) LONG_MAX_TICKS else SHORT_MAX_TICKS
            return true
        }
        return false
    }

    /** The line to the target in [segments] bounded clips, each end in a loaded chunk, so a long leg is open all along. */
    private fun clearLine(tx: Double, ty: Double, tz: Double, segments: Int): Boolean {
        val level = drake.level()
        var from = drake.position()
        for (i in 1..segments) {
            val f = i.toDouble() / segments
            val to = Vec3(drake.x + (tx - drake.x) * f, drake.y + (ty - drake.y) * f, drake.z + (tz - drake.z) * f)
            if (!level.blockLoaded(BlockPos.containing(to))) return false
            if (level.clip(colliderClip(from, to, drake)).type != HitResult.Type.MISS) return false
            from = to
        }
        return true
    }

    override fun start() {
        ticks = 0
    }

    override fun canContinueToUse(): Boolean =
        drake.isFlying && drake.action == VoidDrakeAction.NONE && ticks < maxTicks &&
            drake.distanceToSqr(target.x, target.y, target.z) > ARRIVED * ARRIVED

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        ticks++
        // FlyingMoveControl drops the wanted position each tick it acts on it.
        drake.moveControl.setWantedPosition(target.x, target.y, target.z, 1.0)
    }

    private companion object {
        const val CHANCE = 20
        const val TRIES = 5
        const val RANGE = 16.0
        const val RISE = 6.0
        const val LONG_MIN = 48.0
        const val LONG_MAX = 96.0
        const val LONG_RISE = 16.0
        const val LONG_SEGMENTS = 6
        const val MIN_ABOVE_FLOOR = 24
        const val MIN_BELOW_TOP = 8
        const val SHORT_MAX_TICKS = 200
        const val LONG_MAX_TICKS = 800
        const val ARRIVED = 1.5
    }
}

/** A ship near the drake: its id and a point in its shipyard, read back to world space each tick as the ship moves. */
internal class ShipPoint {
    var shipId = 0L
    val local = Vector3d()
    val world = Vector3d()

    fun resolve(level: ServerLevel): Ship? {
        val ship = level.shipObjectWorld.loadedShips.getById(shipId) ?: return null
        ship.transform.shipToWorld.transformPosition(local, world)
        return ship
    }
}

/** Untamed flyer: lands on the top deck of a nearby level ship, stays a while, then takes off again. */
internal class VoidDrakeLandOnShipGoal(private val drake: VoidDrakeEntity) : Goal() {
    private val spot = ShipPoint()
    private val up = Vector3d()
    private var ticks = 0

    init {
        flags = EnumSet.of(Flag.MOVE)
    }

    override fun canUse(): Boolean {
        val level = drake.level() as? ServerLevel ?: return false
        if (drake.isTame || !drake.isFlying || drake.action != VoidDrakeAction.NONE) return false
        if (level.gameTime < drake.nextLandTick || drake.random.nextInt(CHANCE) != 0) return false
        return findSpot(level)
    }

    private fun findSpot(level: ServerLevel): Boolean {
        var shipsSeen = 0
        for (ship in level.getShipsIntersecting(drake.boundingBox.inflate(SEARCH))) {
            if (++shipsSeen > MAX_SHIPS) return false
            ship.transform.shipToWorldRotation.transform(up.set(0.0, 1.0, 0.0))
            if (up.y < MIN_UPRIGHT) continue
            if (findDeck(level, ship)) return true
        }
        return false
    }

    private fun findDeck(level: ServerLevel, ship: Ship): Boolean {
        val box = ship.shipAABB ?: return false
        val cursor = BlockPos.MutableBlockPos()
        repeat(COLUMN_TRIES) {
            val x = box.minX() + drake.random.nextInt(Math.max(1, box.maxX() - box.minX()))
            val z = box.minZ() + drake.random.nextInt(Math.max(1, box.maxZ() - box.minZ()))
            val top = box.maxY() - 1
            val feet = level.topFeetY(x, z, top, Math.max(box.minY(), top - MAX_SCAN), cursor)
            if (feet == Int.MIN_VALUE) return@repeat
            spot.shipId = ship.id
            spot.local.set(x + 0.5, feet.toDouble(), z + 0.5)
            return true
        }
        return false
    }

    override fun start() {
        ticks = 0
    }

    override fun canContinueToUse(): Boolean = drake.isFlying && ticks < MAX_TICKS

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        ticks++
        val level = drake.level() as ServerLevel
        if (spot.resolve(level) == null) {
            ticks = MAX_TICKS
            return
        }
        val w = spot.world
        val dx = w.x - drake.x
        val dz = w.z - drake.z
        val dy = drake.y - w.y
        if (dx * dx + dz * dz < TOUCH_RADIUS * TOUCH_RADIUS && dy in 0.0..TOUCH_HEIGHT) {
            // VS carries a grounded entity with the deck from here.
            drake.setFlying(false)
            drake.landedUntil = level.gameTime + STAY_MIN + drake.random.nextInt(STAY_SPREAD)
            return
        }
        drake.moveControl.setWantedPosition(w.x, w.y + HOVER, w.z, 1.0)
    }

    private companion object {
        const val CHANCE = 200
        const val SEARCH = 32.0
        const val MAX_SHIPS = 6
        const val MIN_UPRIGHT = 0.85
        const val COLUMN_TRIES = 8
        const val MAX_SCAN = 48
        const val MAX_TICKS = 600
        const val TOUCH_RADIUS = 0.8
        const val TOUCH_HEIGHT = 2.2
        const val HOVER = 1.0
        const val STAY_MIN = 400L
        const val STAY_SPREAD = 800
    }
}

/** Untamed drake: finds a barnacle limb on a nearby ship, bites its tip off through the barnacle's own cut path. */
internal class VoidDrakeEatBarnacleGoal(private val drake: VoidDrakeEntity) : Goal() {
    private val tip = ShipPoint()
    private var barnacle: BlockPos = BlockPos.ZERO
    private var liveBarnacle: YgannBarnacleBlockEntity? = null
    private var limbId = 0
    /** Plane-pixel arc along the limb where the bite lands: any revealed segment, not only the tip. */
    private var biteArc = 0.0
    private var ticks = 0
    private var bit = false
    private var landedBite = false
    private var repath = 0
    private val reveals = DoubleArray(YgannBarnacleGeometry.MAX_TENTACLES)
    private val sample = Vector3d()
    private val normal = Vector3d()
    private val candidate = Vector3d()
    private var liveShip: Ship? = null
    private var clip = VoidDrakeAction.FLYING_BITE_LEFT
    /** Body point minus segment, ship axes: the plan's hover offset. */
    private val hoverLocal = Vector3d()
    private var yawLocal = 0f
    private var side = 0.0
    private val hover = Vector3d()
    private var hoverYaw = 0f
    private val move = Vector3d()
    private val integral = Vector3d()
    private val askedMove = Vector3d()
    private val gotMove = Vector3d()
    private val lastPos = Vector3d()
    private var locked = false
    private var lockTicks = 0
    private val restAim = VoidDrakeAimAngles()
    private val scratch = Vector3d()
    private val standLocal = Vector3d()
    private val cursor = BlockPos.MutableBlockPos()
    private val stand = BlockPos.MutableBlockPos()

    init {
        // No LOOK: the bite aim's hold goal takes it during the bite, and that must not stop this goal.
        flags = EnumSet.of(Flag.MOVE)
    }

    override fun canUse(): Boolean {
        val level = drake.level() as? ServerLevel ?: return false
        if (drake.action != VoidDrakeAction.NONE || level.gameTime < drake.nextMealTick) return false
        if (drake.isTame && !tamedIsFree()) return false
        if (drake.random.nextInt(CHANCE) != 0) return false
        // A tamed drake that patrols its owner's ship hunts around that ship; elsewhere it eats only within reach.
        val range = if (!drake.isTame || drake.patrolShip() != null) SEARCH else TAMED_REACH
        return findLimb(level, range)
    }

    /** A tamed drake snacks only with no task: not sitting, commanded or breathing, and not following a far owner. */
    private fun tamedIsFree(): Boolean {
        val owner = drake.owner ?: return false
        if (drake.isOrderedToSit || drake.isInSittingPose || drake.commanderId != null || drake.isAiming) return false
        return drake.patrolShip() != null ||
            owner.distanceToSqr(drake) <= VoidDrakeFollowOwnerGoal.START * VoidDrakeFollowOwnerGoal.START
    }

    private fun findLimb(level: ServerLevel, range: Double): Boolean {
        var best = range * range
        var found = false
        var ships = 0
        var chunks = 0
        for (ship in level.getShipsIntersecting(drake.boundingBox.inflate(range))) {
            if (++ships > MAX_SHIPS) break
            val box = ship.shipAABB ?: continue
            for (cx in (box.minX() shr 4)..(box.maxX() shr 4)) for (cz in (box.minZ() shr 4)..(box.maxZ() shr 4)) {
                if (++chunks > MAX_CHUNKS) return found
                val chunk = level.chunkSource.getChunkNow(cx, cz) ?: continue
                for (be in chunk.blockEntities.values) {
                    if (be !is YgannBarnacleBlockEntity) continue
                    val d = nearestLimb(level, ship, be, best)
                    if (d < best) {
                        best = d
                        found = true
                    }
                }
            }
        }
        return found
    }

    /**
     * Takes the limb segment of [be] nearest the drake when nearer than [best]; returns its squared distance. Each
     * revealed limb is sampled every [SEGMENT_STEP_PX] from its root to one bite short of its tip.
     */
    private fun nearestLimb(level: ServerLevel, ship: Ship, be: YgannBarnacleBlockEntity, best: Double): Double {
        val paths = be.serverPaths(level, be.blockPos)
        be.limbReveals(paths, level.gameTime, 0f, reveals)
        var bestHere = best
        for (i in paths.indices) {
            if (reveals[i] < MIN_LIMB_PX) continue
            var arc = BITE_PX
            while (arc < reveals[i]) {
                YgannBarnacleGeometry.sampleAt(paths[i].points, arc, sample, normal)
                candidate.set(be.blockPos.x + sample.x, be.blockPos.y + sample.y, be.blockPos.z + sample.z)
                ship.transform.shipToWorld.transformPosition(candidate)
                val d = candidate.distanceSquared(drake.x, drake.y, drake.z)
                if (d < bestHere) {
                    bestHere = d
                    tip.shipId = ship.id
                    barnacle = be.blockPos.immutable()
                    limbId = paths[i].id
                    biteArc = arc
                }
                arc += SEGMENT_STEP_PX
            }
        }
        return bestHere
    }

    /**
     * Updates the tip and [liveBarnacle] from the live limb; returns the limb's path index, or -1 when it is gone. The
     * tip is lifted off the hull to the drawn tube's centre.
     */
    private fun refreshTip(level: ServerLevel): Int {
        val ship = level.shipObjectWorld.loadedShips.getById(tip.shipId) ?: return GONE
        if (!level.blockLoaded(barnacle)) return GONE
        val be = level.getBlockEntity(barnacle) as? YgannBarnacleBlockEntity ?: return GONE
        val paths = be.serverPaths(level, barnacle)
        val index = paths.indexOfFirst { it.id == limbId }
        if (index < 0) return GONE
        be.limbReveals(paths, level.gameTime, 0f, reveals)
        if (reveals[index] < MIN_LIMB_PX) return GONE
        // A limb that was cut or shrank short of the chosen segment is bitten one bite short of its new tip.
        biteArc = Math.min(biteArc, reveals[index] - BITE_PX / 2)
        YgannBarnacleGeometry.sampleAt(paths[index].points, biteArc, sample, normal)
        if (normal.lengthSquared() > MIN_NORMAL_SQ) normal.normalize() else normal.zero()
        val lift = YgannBarnacleGeometry.tubeRadiusPx(biteArc, reveals[index], paths[index].originArc) / PX_PER_BLOCK
        tip.local.set(barnacle.x + sample.x, barnacle.y + sample.y, barnacle.z + sample.z).fma(lift, normal)
        ship.transform.shipToWorld.transformPosition(tip.local, tip.world)
        liveBarnacle = be
        liveShip = ship
        return index
    }

    override fun start() {
        ticks = 0
        bit = false
        landedBite = false
        repath = 0
        locked = false
        lockTicks = 0
        integral.zero()
        side = 0.0
    }

    // A sit order ends the meal at once, so the sit and land goals get the drake.
    override fun canContinueToUse(): Boolean =
        ticks < MAX_TICKS && !(bit && drake.action == VoidDrakeAction.NONE) &&
            (!drake.isTame || (drake.commanderId == null && !drake.isOrderedToSit))

    override fun stop() {
        drake.endBiteAim()
        // A sit order ends the meal in the selector tick that starts the sit goal, which sets the pose again at once.
        if (landedBite) drake.setInSittingPose(false)
        drake.navigation.stop()
        liveShip = null
        liveBarnacle = null
        drake.nextMealTick = drake.level().gameTime + MEAL_GAP_MIN + drake.random.nextInt(MEAL_GAP_SPREAD)
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        ticks++
        val level = drake.level() as ServerLevel
        val action = drake.action
        if (action.isBite) {
            // The drake keeps its place and yaw in the ship frame through the whole clip, the snap included.
            if (refreshTip(level) != GONE) {
                drake.setBiteTarget(barnacle, tip.local)
                hold()
            }
            if (drake.actionAge == action.snapTick) snap(level)
            return
        }
        if (bit) return
        if (refreshTip(level) == GONE) {
            ticks = MAX_TICKS
            return
        }
        val ship = liveShip ?: return
        // The clip must match the flight state; a drake that landed or took off plans again.
        if (locked && (clip.base == VoidDrakeAction.Base.FLYING) != drake.isFlying) locked = false
        if (!locked) {
            plan(ship)
            resolveHover(ship)
            val near = if (drake.isFlying) closeEnough(LOCK_DIST)
                else closeEnough(GROUND_SETTLE_DIST) || (drake.navigation.isDone && closeEnough(LOCK_DIST))
            if (!near) {
                drake.lookControl.setLookAt(tip.world.x, tip.world.y, tip.world.z)
                approach()
                return
            }
            locked = true
            lockTicks = 0
            integral.zero()
            askedMove.zero()
            lastPos.set(drake.x, drake.y, drake.z)
            drake.navigation.stop()
            // A walker cannot step to a point between cells; it sits where it stands and the aim covers the rest.
            if (!drake.isFlying) {
                hold()
                startBite()
                return
            }
        }
        hold()
        if (closeEnough(SETTLE_DIST) || ++lockTicks > MAX_ADJUST_TICKS) startBite()
    }

    /**
     * Picks the bite by the segment's side, its body yaw, and the hover point: where the body must be for the clip's own
     * snout at the snap tick to land on the segment. Both are kept in the ship frame, so they turn and move with the ship.
     */
    private fun plan(ship: Ship) {
        val t = tip.world
        val dx = t.x - drake.x
        val dz = t.z - drake.z
        // The side is picked once: on the way in the drake faces the segment, and a fresh pick would flip between sides.
        if (side == 0.0) side = if (VoidDrakeAim.leftOffset(drake.yBodyRot, dx, dz) >= 0.0) 1.0 else -1.0
        clip = VoidDrakeAim.pickBite(side, drake.isFlying)
        val yaw = biteYaw(side, dx, dz)
        drake.aim.snoutWorld(clip.leakClip, clip.snapTick.toDouble(), 0.0, 0.0, 0.0, yaw, restAim, hoverLocal)
        val rotation = ship.transform.shipToWorldRotation
        rotation.transformInverse(hoverLocal.negate())
        // Off the hull along the segment's normal: VS pushes a body that touches it; the neck reach covers the gap.
        hoverLocal.fma(HULL_STANDOFF, normal)
        yawLocal = yaw - rotation.headingDeg(scratch)
    }

    /** [hover] and [hoverYaw] for this tick, from the ship's current transform. */
    private fun resolveHover(ship: Ship) {
        val rotation = ship.transform.shipToWorldRotation
        rotation.shipOffsetToWorld(tip.world, hoverLocal, hover)
        hoverYaw = Mth.wrapDegrees(yawLocal + rotation.headingDeg(scratch))
    }

    /** Flying: within [dist] of the hover point. On a deck the body cannot rise to it, so only the level distance counts. */
    private fun closeEnough(dist: Double): Boolean {
        val dx = hover.x - drake.x
        val dz = hover.z - drake.z
        val dy = if (drake.isFlying) hover.y - drake.y else 0.0
        return dx * dx + dy * dy + dz * dz < dist * dist
    }

    /**
     * Keeps the hover point and the bite yaw as the ship moves and turns. A flyer sets its own velocity, as the move
     * control would face the drake along its path: the hover point's own velocity from VS (v + ω × r, what the ship
     * does this tick), a share of the gap, and a small integral of the gap for what the feed-forward misses.
     * On a deck VS carries the sitting drake, so only the yaw is set.
     */
    private fun hold() {
        val ship = liveShip ?: return
        resolveHover(ship)
        drake.yRot = hoverYaw
        drake.yBodyRot = hoverYaw
        drake.yHeadRot = hoverYaw
        if (!drake.isFlying) return
        gotMove.set(drake.x - lastPos.x, drake.y - lastPos.y, drake.z - lastPos.z)
        pointVelocity(ship.velocity, ship.angularVelocity, ship.transform.positionInWorld, hover, move)
            .mul(METRES_PER_SEC_TO_BLOCKS_PER_TICK)
        val gx = hover.x - drake.x
        val gy = hover.y - drake.y
        val gz = hover.z - drake.z
        // No wind-up while something blocks the last move: the integral would only press the drake into it.
        if (askedMove.distance(gotMove) < BLOCKED_MOVE) integral.add(gx * TRACK_INTEGRAL, gy * TRACK_INTEGRAL, gz * TRACK_INTEGRAL)
        val wind = integral.length()
        if (wind > MAX_INTEGRAL) integral.mul(MAX_INTEGRAL / wind)
        move.add(gx * TRACK_GAIN + integral.x, gy * TRACK_GAIN + integral.y, gz * TRACK_GAIN + integral.z)
        val speed = move.length()
        if (speed > MAX_TRACK_SPEED) move.mul(MAX_TRACK_SPEED / speed)
        drake.setDeltaMovement(move.x, move.y, move.z)
        askedMove.set(move)
        lastPos.set(drake.x, drake.y, drake.z)
    }

    /** Body yaw for a bite: past the segment, so it sits off to the side that the clip turns to; yaw grows to the right. */
    private fun biteYaw(side: Double, dx: Double, dz: Double): Float =
        Math.toDegrees(VoidDrakeAim.heading(dx, dz)).toFloat() + (if (side >= 0.0) 1f else -1f) * SIDE_TURN_DEG

    private fun approach() {
        if (drake.isFlying) {
            drake.moveControl.setWantedPosition(hover.x, hover.y, hover.z, 1.0)
        } else if (--repath <= 0) {
            repath = REPATH_TICKS
            // Stand on the nearest deck cell to the hover point; the shipyard target goes to VS's frame-aware pathing.
            val level = drake.level() as ServerLevel
            val l = standLocal.set(tip.local).add(hoverLocal)
            if (level.nearestStandable(l.x, l.y, l.z, STAND_COLUMNS, Math.floor(l.y).toInt() + STAND_RISE,
                    Math.floor(l.y).toInt() - STAND_RISE, cursor, stand)
            ) {
                drake.navigation.moveTo(stand.x + 0.5, stand.y.toDouble(), stand.z + 0.5, 1.0)
            } else {
                ticks = MAX_TICKS
            }
        }
    }

    private fun startBite() {
        drake.navigation.stop()
        if (!drake.isFlying) {
            drake.setInSittingPose(true)
            landedBite = true
        }
        drake.play(clip)
        drake.setBiteTarget(barnacle, tip.local)
        bit = true
    }

    private fun snap(level: ServerLevel) {
        val index = refreshTip(level)
        val be = liveBarnacle ?: return
        if (index == GONE) return
        val arc = Math.min(biteArc, reveals[index] - BITE_PX / 2)
        val point = Vec3(tip.world.x, tip.world.y, tip.world.z)
        if (YgannBarnacleLimbNetwork.cut(level, be, index, arc, point)) drake.heal(MEAL_HEAL)
    }

    private companion object {
        const val CHANCE = 20
        const val GONE = -1
        const val SEGMENT_STEP_PX = 16.0
        const val SEARCH = 24.0
        /** Tamed drakes take no long trips for food. */
        const val TAMED_REACH = 4.0
        const val MAX_SHIPS = 8
        const val MAX_CHUNKS = 64
        /** One bite takes this much limb (plane pixels). */
        const val BITE_PX = 8.0
        const val MIN_LIMB_PX = BITE_PX * 2
        const val MAX_TICKS = 400
        const val PX_PER_BLOCK = 16.0
        const val MIN_NORMAL_SQ = 1.0e-9
        const val REPATH_TICKS = 10
        const val STAND_COLUMNS = 2
        const val STAND_RISE = 2
        const val SIDE_TURN_DEG = 25f
        /** Within this of the hover point (blocks) the plan locks and the drake holds it itself. */
        const val LOCK_DIST = 1.5
        /** Within this of the hover point (blocks) the bite starts; the aim covers the rest. */
        const val SETTLE_DIST = 0.15
        /** A walker this close to the hover point (level distance, blocks) bites without waiting for its path to end. */
        const val GROUND_SETTLE_DIST = 0.6
        const val MAX_ADJUST_TICKS = 40
        /** Share of the hover gap closed each tick, on top of the hover point's own motion. */
        const val TRACK_GAIN = 0.4
        /** Blocks a tick: above any ship the drake can follow, below a jump through a hull. */
        const val MAX_TRACK_SPEED = 1.5
        /** Share of the gap added to the integral each tick, and its cap (blocks a tick). */
        const val TRACK_INTEGRAL = 0.05
        const val MAX_INTEGRAL = 0.3
        /** Last move off from the asked one by more than this (blocks): something pushed or stopped the drake. */
        const val BLOCKED_MOVE = 0.1
        /** Hover point off the hull along the segment normal (blocks). */
        const val HULL_STANDOFF = 0.5
        const val METRES_PER_SEC_TO_BLOCKS_PER_TICK = 1.0 / 20.0
        const val MEAL_HEAL = 2f
        const val MEAL_GAP_MIN = 300L
        const val MEAL_GAP_SPREAD = 500
    }
}

/** Stares at players. Each new look picks, at even odds, head-on (the fake eyes) or jaw underside on (the real eyes). */
internal class VoidDrakeLookGoal(private val drake: VoidDrakeEntity, range: Float) :
    LookAtPlayerGoal(drake, Player::class.java, range) {

    override fun canUse(): Boolean = !drake.ownsHead && super.canUse()

    override fun canContinueToUse(): Boolean = !drake.ownsHead && super.canContinueToUse()

    override fun start() {
        super.start()
        drake.startLook(lookAt, drake.random.nextBoolean())
    }

    override fun stop() {
        super.stop()
        drake.stopLook()
    }
}

/**
 * While a breath run is active the aim alone owns the head: this goal holds the LOOK flag above the look goals, so they
 * stop, and pins the head yaw to the body, so the body control never turns the body after the head.
 */
internal class VoidDrakeHoldAimGoal(private val drake: VoidDrakeEntity) : Goal() {
    init {
        flags = EnumSet.of(Flag.LOOK)
    }

    override fun canUse(): Boolean = drake.ownsHead

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        drake.yHeadRot = drake.yBodyRot
    }
}

/**
 * A free tamed drake whose owner rides a ship flies about that ship, inside its box grown by [PATROL_MARGIN], so the eat
 * goal finds the barnacles on it. It flies back when it strays out; the follow goal takes over when the owner leaves.
 */
internal class VoidDrakePatrolShipGoal(private val drake: VoidDrakeEntity) : Goal() {
    private val target = Vector3d()
    private var ticks = 0

    init {
        flags = EnumSet.of(Flag.MOVE)
    }

    override fun canUse(): Boolean {
        if (drake.action != VoidDrakeAction.NONE) return false
        val ship = drake.patrolShip() ?: return false
        // Straying out sends it back at once; inside it picks a new leg now and then.
        if (drake.nearPatrolShip(ship) && drake.random.nextInt(CHANCE) != 0) return false
        return pickTarget(ship)
    }

    private fun pickTarget(ship: Ship): Boolean {
        val box = ship.worldAABB
        val level = drake.level()
        repeat(TRIES) {
            val tx = box.minX() - PATROL_MARGIN + drake.random.nextDouble() * (box.maxX() - box.minX() + 2 * PATROL_MARGIN)
            val ty = box.minY() + drake.random.nextDouble() * (box.maxY() - box.minY() + PATROL_MARGIN)
            val tz = box.minZ() - PATROL_MARGIN + drake.random.nextDouble() * (box.maxZ() - box.minZ() + 2 * PATROL_MARGIN)
            val to = Vec3(tx, ty, tz)
            if (!level.blockLoaded(BlockPos.containing(to))) return@repeat
            // The VS-aware clip also stops at the hull, so the legs stay in open air around it.
            if (level.clip(colliderClip(drake.position(), to, drake)).type != HitResult.Type.MISS) return@repeat
            target.set(tx, ty, tz)
            return true
        }
        return false
    }

    override fun start() {
        ticks = 0
        if (!drake.isFlying) drake.takeOff()
    }

    override fun canContinueToUse(): Boolean =
        drake.patrolShip() != null && drake.isFlying && drake.action == VoidDrakeAction.NONE && ticks < MAX_TICKS &&
            drake.distanceToSqr(target.x, target.y, target.z) > ARRIVED * ARRIVED

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        ticks++
        drake.moveControl.setWantedPosition(target.x, target.y, target.z, 1.0)
    }

    private companion object {
        const val CHANCE = 40
        const val TRIES = 6
        const val MAX_TICKS = 300
        const val ARRIVED = 1.5
    }
}
