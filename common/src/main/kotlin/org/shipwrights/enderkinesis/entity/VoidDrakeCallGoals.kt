@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import java.util.EnumSet
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.util.Mth
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.ai.goal.Goal
import net.minecraft.world.entity.player.Player
import net.minecraft.world.phys.HitResult
import org.joml.Vector3d
import org.shipwrights.enderkinesis.registry.EKItems
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.util.colliderClip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

internal fun Player.holdsAcuul(): Boolean {
    val acuul = EKItems.YGANN_ACUUL.get()
    return mainHandItem.`is`(acuul) || offhandItem.`is`(acuul)
}

/**
 * Nothing to land on within [VOID_PROBE] blocks below, and not in creative flight, on elytra, riding or swimming. The
 * clip sees ship decks too. Whether the player falls is [VoidDrakeFallWatch]'s part.
 */
internal fun Player.overVoid(): Boolean {
    if (!freeFalling()) return false
    // From inside the body: feet that sank into a moving deck would start the ray inside it, and that ray misses.
    val from = position().add(0.0, CLIP_LIFT, 0.0)
    val hit = level().clip(colliderClip(from, from.add(0.0, -VOID_PROBE, 0.0), this))
    return hit.type == HitResult.Type.MISS
}

/** Not in creative flight, on elytra, riding, on the ground or swimming. */
internal fun Player.freeFalling(): Boolean =
    !(isSpectator || abilities.flying || isFallFlying || isPassenger || onGround() || isInWater || isInLava)

/** No sit order, command, breath or bite: the drake is free to be drawn to a player. */
private fun VoidDrakeEntity.freeToCome(): Boolean =
    !isOrderedToSit && commanderId == null && !isAiming && !action.isBite && action != VoidDrakeAction.BREATH

/**
 * Comes to [target] and keeps [keep] blocks off it: a flyer to a point beside its chest, a walker by path. Returns
 * whether it is there.
 */
private fun VoidDrakeEntity.comeTo(target: Entity, keep: Double, speed: Double): Boolean {
    val dx = x - target.x
    val dz = z - target.z
    val flat = Math.sqrt(dx * dx + dz * dz)
    if (flat <= keep + ARRIVE_SLACK && Math.abs(y - target.y) < keep + ARRIVE_SLACK) {
        navigation.stop()
        return true
    }
    if (isFlying) {
        val ux = if (flat > 1.0e-3) dx / flat else 1.0
        val uz = if (flat > 1.0e-3) dz / flat else 0.0
        moveControl.setWantedPosition(target.x + ux * keep, target.y + target.bbHeight * HOVER_SHARE, target.z + uz * keep, speed)
    } else if (navigation.isDone || tickCount % REPATH_TICKS == 0) {
        navigation.moveTo(target, speed)
    }
    return false
}

/** Like vanilla TemptGoal: a player within [RANGE] holding Ygann'acuul draws wild and free tamed drakes, who stay close and look at it. */
internal class VoidDrakeTemptGoal(private val drake: VoidDrakeEntity) : Goal() {
    private var player: Player? = null

    init {
        flags = EnumSet.of(Flag.MOVE, Flag.LOOK)
    }

    override fun canUse(): Boolean {
        if (!drake.freeToCome()) return false
        player = nearestHolder()
        return player != null
    }

    private fun nearestHolder(): Player? {
        var best: Player? = null
        var bestSq = RANGE * RANGE
        // One pass over the level's players: their count bounds it.
        for (p in drake.level().players()) {
            if (p.isSpectator || !p.isAlive || !p.holdsAcuul()) continue
            val d = drake.distanceToSqr(p)
            if (d < bestSq) {
                bestSq = d
                best = p
            }
        }
        return best
    }

    override fun canContinueToUse(): Boolean {
        val p = player ?: return false
        return drake.freeToCome() && p.isAlive && !p.isSpectator && p.holdsAcuul() && drake.distanceToSqr(p) < LEAVE * LEAVE
    }

    override fun stop() {
        player = null
        drake.navigation.stop()
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        val p = player ?: return
        drake.lookControl.setLookAt(p, LOOK_TURN, drake.maxHeadXRot.toFloat())
        drake.comeTo(p, KEEP, SPEED)
    }

    private companion object {
        const val RANGE = 16.0
        const val LEAVE = RANGE + 4.0
        const val KEEP = 2.5
        const val SPEED = 1.0
    }
}

/** The owner holds Ygann'acuul: every free owned drake in the level flies to them from any distance and hovers beside them. */
internal class VoidDrakeOwnerCallGoal(private val drake: VoidDrakeEntity) : Goal() {
    init {
        flags = EnumSet.of(Flag.MOVE, Flag.LOOK)
    }

    private fun callingOwner(): Player? {
        if (!drake.isTame || !drake.freeToCome()) return null
        val owner = drake.owner as? Player ?: return null
        return if (owner.level() === drake.level() && owner.isAlive && !owner.isSpectator && owner.holdsAcuul()) owner else null
    }

    override fun canUse(): Boolean = callingOwner() != null

    override fun canContinueToUse(): Boolean = callingOwner() != null

    override fun start() {
        if (!drake.isFlying) drake.takeOff()
        drake.playSound(EKSounds.VOID_DRAKE_BARK.get(), 1f, drake.voicePitch)
    }

    override fun stop() {
        drake.navigation.stop()
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        val owner = callingOwner() ?: return
        drake.lookControl.setLookAt(owner, LOOK_TURN, drake.maxHeadXRot.toFloat())
        drake.comeTo(owner, KEEP, SPEED)
    }

    private companion object {
        const val KEEP = 2.0
        const val SPEED = 1.4
    }
}

/**
 * The owner falls with no ground below: owned drakes, seated ones too, dive faster than the fall; the first to reach the
 * owner carries them (the owner rides it) to the nearest land, a world surface or a ship deck, and sets them down. With
 * no land in reach it hovers with them and searches again. A seated drake sits again where it lands, as its order holds.
 * It flies like an animal: it reacts after a moment, turns and speeds up within an acceleration limit, comes up under
 * and behind the owner, and matches their fall before it takes them.
 */
internal class VoidDrakeRescueGoal(private val drake: VoidDrakeEntity) : Goal() {
    private var owner: Player? = null
    private var carrying = false
    private var ticks = 0
    private var matchTicks = 0
    private val search = VoidDrakeLandSearch()
    private val velocity = Vector3d()
    private val ownerVelocity = Vector3d()
    private val ownerLast = Vector3d()
    private val fallWatch = VoidDrakeFallWatch()
    private var ownerShip = VoidDrakeLandSearch.NO_SHIP
    private var nextDeckCheck = 0
    private val guidePoint = Vector3d()
    private val want = Vector3d()
    private val approach = VoidDrakeApproach()
    private val waypoint = Vector3d()
    private val turnAxis = Vector3d()
    // After the catch the drake brakes with the rider under its own steering, then flies on at its regular speed.
    private var braking = false
    // Whether the goal steers (true) or the move control flies (false) on the way back.
    private var steering = false
    private val shipVelocity = Vector3d()
    private val contact = Vector3d()
    private val cursor = BlockPos.MutableBlockPos()
    private val rejects = VoidDrakeSeatRejects()
    // Progress on the current land point: its ship and cell, ticks on it, and the stuck window.
    private var trackShip = VoidDrakeLandSearch.NO_SHIP
    private var trackCell = Long.MIN_VALUE
    private var targetTicks = 0
    private var windowTicks = 0
    private val windowStart = Vector3d()
    private val impact = FallImpact()
    private val pursuit = Vector3d()
    private val bypass = VoidDrakeObstacleBypass()
    private val urgencyModel = RescueUrgency(REACT_TICKS, DIVE_ACCEL, DRAKE_DIVE_MAX)
    // Only rises within one rescue, so the flight never slackens mid-dive.
    private var urgency = 0.0
    private var floorUrge = 0.0
    private var dived = false

    init {
        flags = EnumSet.of(Flag.MOVE, Flag.LOOK)
    }

    override fun canUse(): Boolean {
        if (!drake.isTame || drake.isVehicle) return false
        val o = drake.owner as? Player ?: return false
        if (o.level() !== drake.level() || !o.isAlive) return false
        // Sampled at every check, so the watch sees the whole drop; the clip re-runs each check too, once past the hull.
        if (!fallWatch.sample(drake.level().gameTime, o.y)) {
            // The ship the owner last stood on is where the rescue looks for land first.
            // Throttled: a VS-aware clip on every check of every tame drake; a deck that lags a little is fine.
            if (o.onGround() && drake.tickCount >= nextDeckCheck) {
                nextDeckCheck = drake.tickCount + DECK_CHECK_TICKS
                o.deckShipUnder()?.let { ownerShip = it.id }
            }
            return false
        }
        // Over the void as before, or any fall whose landing kills.
        if (!o.overVoid() && !(o.freeFalling() && impact.probe(o).deadly(o, fallWatch.rate))) return false
        owner = o
        return true
    }

    override fun canContinueToUse(): Boolean {
        val o = owner ?: return false
        if (!o.isAlive || o.level() !== drake.level()) return false
        // Another drake caught them first, or they landed: the dive ends.
        return if (carrying) o.vehicle === drake else ticks < MAX_DIVE_TICKS && o.vehicle == null && !o.onGround()
    }

    override fun start() {
        ticks = 0
        matchTicks = 0
        carrying = false
        urgency = 0.0
        floorUrge = 0.0
        dived = false
        approach.setBox(drake.bbWidth * HALF, drake.bbHeight.toDouble())
        search.reset()
        search.preferredShip = ownerShip
        search.rejects = rejects
        rejects.clear()
        val o = owner
        drake.dropTasksForRescue()
        if (!drake.isFlying) drake.takeOff()
        drake.setRushing(true)
        drake.playSound(EKSounds.VOID_DRAKE_BARK.get(), 1f, drake.voicePitch)
        // A notify sound plays at the owner, so they hear the drake come from any distance.
        (o as? ServerPlayer)?.playNotifySound(EKSounds.VOID_DRAKE_RESCUE_CALL.get(), drake.soundSource, 1f, 1f)
        val m = drake.deltaMovement
        velocity.set(m.x, m.y, m.z)
        ownerVelocity.set(0.0, fallWatch.rate, 0.0)
        if (o != null) ownerLast.set(o.x, o.y, o.z)
    }

    override fun stop() {
        val o = owner
        // Ending in the air (the owner died, left or the drake was told off): never keep a passenger past the rescue.
        if (o != null && o.vehicle === drake && !drake.onGround()) o.stopRiding()
        owner = null
        carrying = false
        drake.setRushing(false)
    }

    override fun requiresUpdateEveryTick(): Boolean = true

    override fun tick() {
        val o = owner ?: return
        ticks++
        sampleOwnerVelocity(o)
        if (carrying) carry(o) else dive(o)
    }

    /**
     * The owner's motion between this goal's ticks, eased. A server player's deltaMovement does not follow its packets,
     * and its own xo/yo/zo depend on whether the level ticked it before the drake; this sample point does not.
     */
    private fun sampleOwnerVelocity(o: Player) {
        ownerVelocity.mul(1.0 - OWNER_VELOCITY_EASE)
            .add((o.x - ownerLast.x) * OWNER_VELOCITY_EASE, (o.y - ownerLast.y) * OWNER_VELOCITY_EASE, (o.z - ownerLast.z) * OWNER_VELOCITY_EASE)
        ownerLast.set(o.x, o.y, o.z)
    }

    /**
     * Reacts, then chases a point below and behind the falling owner at their own speed plus a share of the gap; there
     * it matches their fall and rises into the seat. The chase speed cap is above terminal fall speed.
     */
    private fun dive(o: Player) {
        drake.lookControl.setLookAt(o, LOOK_TURN, drake.maxHeadXRot.toFloat())
        drake.leakRush(drake.level() as ServerLevel)
        val seatY = o.y - drake.passengersRidingOffset - o.myRidingOffset
        updateUrgency(o, seatY)
        val u = Math.max(urgency, floorUrge)
        val accelScale = urgencyModel.accel(u) / DIVE_ACCEL
        val top = urgencyModel.maxSpeed(u)
        val turn = TURN_RATE * urgencyModel.turnScale(u)
        if (ticks <= urgencyModel.reactTicks(u)) {
            steer(want.zero(), REACT_ACCEL * accelScale, top, turn)
            // An owner who falls through the drake while it still reacts is taken, not passed.
            if (sweptMeet(o, seatY) && o.startRiding(drake, true)) caught(o)
            return
        }
        if (!dived) {
            dived = true
            drake.startDive()
        }
        val flat = Math.sqrt(ownerVelocity.x * ownerVelocity.x + ownerVelocity.z * ownerVelocity.z)
        val back = if (flat > 1.0e-3) BEHIND / flat else 0.0
        val near = matchTicks > 0
        // Chase a point under and behind; once level with it, close on the seat itself.
        val tx = o.x - (if (near) 0.0 else ownerVelocity.x * back)
        val ty = seatY - (if (near) 0.0 else BELOW)
        val tz = o.z - (if (near) 0.0 else ownerVelocity.z * back)
        bypass.bypass(drake.level() as ServerLevel, drake, approach, tx, ty, tz, o)
        val gx = tx - drake.x
        val gy = ty - drake.y
        val gz = tz - drake.z
        // Close in, the drake may turn and brake harder, so one that comes from below or across swings onto the owner.
        val free = proximityFreedom(Math.sqrt(gx * gx + gy * gy + gz * gz))
        val blend = Math.max(u, free)
        val gain = (if (near) MATCH_GAIN else CHASE_GAIN) * urgencyModel.gainScale(u)
        val accel = (if (near) MATCH_ACCEL else DIVE_ACCEL) * accelScale * (1.0 + free * (PROXIMITY_ACCEL_SCALE - 1.0))
        want.set(gx, gy, gz)
        // Brake-limited pursuit with a lead on the fall, blended in by urgency and nearness so long falls fly as before.
        if (blend > 0.0) pursuitVelocity(want, ownerVelocity, accel, top, pursuit)
        want.mul(gain).add(ownerVelocity)
        if (blend > 0.0) want.lerp(pursuit, blend)
        steer(want, accel, top, turn + (PROXIMITY_TURN - turn) * free)
        if (tryCatch(o, seatY, gx * gx + gy * gy + gz * gz, near, u)) caught(o)
    }

    /**
     * Whether the owner is taken this tick: matched at the seat, close after a while, or met by the drake's path within
     * [CATCH_LATE] in this tick's relative motion, so a fast pass cannot step over the seat between two ticks.
     */
    private fun tryCatch(o: Player, seatY: Double, gapSq: Double, near: Boolean, u: Double): Boolean {
        val slipSq = velocity.distanceSquared(ownerVelocity)
        val swept = sweptMeet(o, seatY)
        if (!near && !swept) {
            if (gapSq < MATCH_DIST * MATCH_DIST && slipSq < MATCH_SPEED * MATCH_SPEED) matchTicks = 1
            return false
        }
        if (near) matchTicks++
        val seated = gapSq < CATCH_DIST * CATCH_DIST && slipSq < MATCH_SPEED * MATCH_SPEED
        val late = near && matchTicks > Math.round(MATCH_TIMEOUT * (1.0 - u)) && gapSq < CATCH_LATE * CATCH_LATE
        return (seated || late || swept) && o.startRiding(drake, true)
    }

    /** Whether this tick's relative motion brings the drake within [CATCH_LATE] of the seat, slow enough to take them. */
    private fun sweptMeet(o: Player, seatY: Double): Boolean {
        if (velocity.distanceSquared(ownerVelocity) >= SWEEP_SLIP * SWEEP_SLIP) return false
        val meet = closestApproach(
            drake.x - o.x, drake.y - seatY, drake.z - o.z,
            velocity.x - ownerVelocity.x, velocity.y - ownerVelocity.y, velocity.z - ownerVelocity.z,
        ) < CATCH_LATE
        return meet
    }

    private fun caught(o: Player) {
        o.resetFallDistance()
        carrying = true
        braking = true
        steering = true
        trackShip = VoidDrakeLandSearch.NO_SHIP
        trackCell = Long.MIN_VALUE
        drake.setRushing(false)
        drake.playSound(EKSounds.VOID_DRAKE_RESCUE_CATCH.get(), 1f, 1f)
        // The drake and its rider move as one box over the drake's feet.
        val stack = Math.max(drake.bbHeight.toDouble(), drake.passengersRidingOffset + o.myRidingOffset + o.bbHeight)
        approach.setBox(Math.max(drake.bbWidth, o.bbWidth) * HALF, stack)
        search.reset()
        search.preferredShip = ownerShip
        search.headroom = Math.ceil(stack).toInt()
    }

    /**
     * Searches a little each tick. Climbs until the way to a point over the land is clear, crosses at that height at the
     * regular flight speed, then comes straight down onto the top surface and sets the owner down. Near the land it
     * steers with the land's own velocity, so a moving deck does not leave it hovering behind the spot.
     */
    private fun carry(o: Player) {
        o.resetFallDistance()
        val level = drake.level() as ServerLevel
        if (dropOnContact(level, o)) return
        val land = search.step(level, drake)
        if (land == null) {
            // Nothing found yet: head for the ship the owner fell from, or hold while the search widens.
            shipVelocity.zero()
            val guide = search.guide(level, guidePoint)
            if (guide == null) {
                flyTo(drake.x, drake.y, drake.z, false)
            } else {
                approach.waypoint(level, drake, guide.x, guide.y, guide.z, 0.0, waypoint)
                flyTo(waypoint.x, waypoint.y, waypoint.z, false)
            }
            return
        }
        if (newTarget()) restartProgress()
        if (stalled()) {
            rejectTarget()
            return
        }
        val dx = land.x - drake.x
        val dz = land.z - drake.z
        approach.waypoint(level, drake, land.x, land.y, land.z, CRUISE_ABOVE, waypoint)
        val near = dx * dx + dz * dz < FINAL_RANGE * FINAL_RANGE
        if (near) landVelocity(level, land) else shipVelocity.zero()
        flyTo(waypoint.x, waypoint.y, waypoint.z, near)
        if (dx * dx + dz * dz < LAND_SLACK * LAND_SLACK && Math.abs(drake.y - land.y) < LAND_SLACK) dropOff(o)
    }

    /**
     * Toward the point. While [braking] (after the catch) or [near] the land, the goal steers, with the land's velocity
     * fed forward; at other times the move control flies at the regular speed from the velocity the drake has.
     */
    private fun flyTo(ax: Double, ay: Double, az: Double, near: Boolean) {
        // The rider moves with the drake; the final approach to the land never teleports.
        if (!near) bypass.bypass(drake.level() as ServerLevel, drake, approach, ax, ay, az, null)
        if (!braking && !near) {
            steering = false
            drake.moveControl.setWantedPosition(ax, ay, az, 1.0)
            return
        }
        if (!steering) {
            // Take over from the move control: its old target must not pull for one more tick.
            velocity.set(drake.deltaMovement.x, drake.deltaMovement.y, drake.deltaMovement.z)
            drake.moveControl.setWantedPosition(drake.x, drake.y, drake.z, 0.0)
            steering = true
        }
        want.set(ax - drake.x, ay - drake.y, az - drake.z)
        val len = want.length()
        if (len > MIN_DIR) want.mul(Math.min(HANDOFF_SPEED, len * ARRIVE_GAIN) / len)
        want.add(shipVelocity)
        steer(want, BRAKE_ACCEL, HANDOFF_SPEED + shipVelocity.length())
        if (braking && velocity.distance(shipVelocity) <= HANDOFF_SPEED) braking = false
    }

    /** Sets [shipVelocity] to the land point's velocity in blocks a tick: v + w x r of its ship, or zero on the world. */
    private fun landVelocity(level: ServerLevel, land: Vector3d) {
        val ship = if (search.targetShip == VoidDrakeLandSearch.NO_SHIP) null
            else level.shipObjectWorld.loadedShips.getById(search.targetShip)
        if (ship == null) {
            shipVelocity.zero()
            return
        }
        pointVelocity(ship.velocity, ship.angularVelocity, ship.transform.positionInWorld, land, shipVelocity)
            .mul(METRES_PER_SEC_TO_BLOCKS_PER_TICK)
    }

    /** Touching ground or a deck with the owner aboard on a safe spot: the drop-off is right here. */
    private fun dropOnContact(level: ServerLevel, o: Player): Boolean {
        if (!drake.onGround()) return false
        val ship = drake.deckShipUnder()
        if (ship != null) ship.transform.worldToShip.transformPosition(contact.set(drake.x, drake.y, drake.z))
        else contact.set(drake.x, drake.y, drake.z)
        val x = Mth.floor(contact.x)
        val z = Mth.floor(contact.z)
        var feet = Mth.floor(contact.y + FEET_EPSILON)
        // On a slab or other part block the feet are inside its cell; the cell to judge is the one over it.
        if (!level.getBlockState(cursor.set(x, feet, z)).getCollisionShape(level, cursor).isEmpty) feet++
        if (!level.clearAbove(x, feet, z, 2, cursor) || !level.safeFeet(x, feet, z, cursor)) return false
        dropOff(o)
        return true
    }

    private fun dropOff(o: Player) {
        drake.setFlying(false)
        o.stopRiding()
        o.resetFallDistance()
        carrying = false
        ticks = MAX_DIVE_TICKS
    }

    /** Whether the search's land point is not the one the progress check follows; it then follows the new one. */
    private fun newTarget(): Boolean {
        val p = search.targetLocal
        val cell = BlockPos.asLong(Mth.floor(p.x()), Mth.floor(p.y()), Mth.floor(p.z()))
        if (search.targetShip == trackShip && cell == trackCell) return false
        trackShip = search.targetShip
        trackCell = cell
        return true
    }

    private fun restartProgress() {
        targetTicks = 0
        windowTicks = 0
        windowStart.set(drake.x, drake.y, drake.z)
    }

    /** Out of time for this land point, or under [STUCK_MOVE] blocks moved in the last [STUCK_WINDOW] ticks. */
    private fun stalled(): Boolean {
        if (++targetTicks >= TARGET_MAX_TICKS) return true
        if (++windowTicks < STUCK_WINDOW) return false
        val moved = windowStart.distance(drake.x, drake.y, drake.z)
        windowStart.set(drake.x, drake.y, drake.z)
        windowTicks = 0
        return moved < STUCK_MOVE
    }

    /** The land point is not reached: it is never picked again in this rescue, and the search looks again. */
    private fun rejectTarget() {
        val p = search.targetLocal
        rejects.add(search.targetShip, Mth.floor(p.x()), Mth.floor(p.y()), Mth.floor(p.z()))
        val keep = search.preferredShip
        search.reset()
        search.preferredShip = keep
        trackShip = VoidDrakeLandSearch.NO_SHIP
        trackCell = Long.MIN_VALUE
    }

    /** Time to the owner's impact against the estimated catch; raises the urgency when the base profile is too late. */
    private fun updateUrgency(o: Player, seatY: Double) {
        impact.probe(o)
        val m = urgencyModel
        val deadly = impact.deadly(o, ownerVelocity.y)
        m.impactTicks = if (deadly) ticksToDrop(o.y - impact.y, ownerVelocity.y, MAX_IMPACT_TICKS) else Int.MAX_VALUE
        m.gap.set(o.x - drake.x, seatY - BELOW - drake.y, o.z - drake.z)
        m.ownerVelocity.set(ownerVelocity)
        val len = m.gap.length()
        m.closing = if (len > MIN_DIR) Math.max(0.0, velocity.dot(m.gap) / len) else 0.0
        m.elapsed = ticks
        val next = Math.max(urgency, m.choose())
        urgency = next
        floorUrge = if (deadly) floorUrgency(o.y - impact.y) else 0.0
    }

    /**
     * Moves the velocity toward [goal] by at most [accel] blocks a tick each tick, and turns its heading at most
     * [TURN_RATE] a tick, so the path bends in curves. It never speeds past [maxSpeed], but a faster velocity only slows
     * at [accel]: a hard cut would stop the drake at once. The body turns toward the flight a limited step each tick.
     * The goal keeps its own velocity, as the air drag would eat a set one.
     */
    private fun steer(goal: Vector3d, accel: Double, maxSpeed: Double, turnRate: Double = TURN_RATE) {
        val before = velocity.length()
        var wantSpeed = goal.length()
        if (wantSpeed > maxSpeed) {
            goal.mul(maxSpeed / wantSpeed)
            wantSpeed = maxSpeed
        }
        if (before > TURN_MIN_SPEED && wantSpeed > TURN_MIN_SPEED && velocity.angle(goal) > turnRate) {
            turnAxis.set(velocity).cross(goal)
            // Straight back: any axis across the flight turns it.
            if (turnAxis.lengthSquared() < MIN_DIR) turnAxis.set(-velocity.z, 0.0, velocity.x)
            if (turnAxis.lengthSquared() < MIN_DIR) turnAxis.set(1.0, 0.0, 0.0)
            turnAxis.normalize()
            goal.set(velocity).rotateAxis(turnRate, turnAxis.x, turnAxis.y, turnAxis.z).normalize(wantSpeed)
        }
        goal.sub(velocity)
        val dv = goal.length()
        if (dv > accel) goal.mul(accel / dv)
        velocity.add(goal)
        val speed = velocity.length()
        val limit = Math.max(maxSpeed, before)
        if (speed > limit) velocity.mul(limit / speed)
        drake.setDeltaMovement(velocity.x, velocity.y, velocity.z)
        if (velocity.x * velocity.x + velocity.z * velocity.z > FACE_SPEED * FACE_SPEED) {
            val heading = Math.toDegrees(VoidDrakeAim.heading(velocity.x, velocity.z)).toFloat()
            drake.yRot = Mth.approachDegrees(drake.yRot, heading, TURN_DEG)
            drake.yBodyRot = drake.yRot
        }
    }

    private companion object {
        const val MAX_DIVE_TICKS = 400
        const val MAX_IMPACT_TICKS = 400
        const val DECK_CHECK_TICKS = 10
        /** Ticks before the dive: the drake notices the fall. */
        const val REACT_TICKS = 8
        /** Share of each new owner motion sample: packets can land two in one tick and none in the next. */
        const val OWNER_VELOCITY_EASE = 0.5
        const val REACT_ACCEL = 0.1
        /** Velocity change a tick while chasing; about 15 ticks from rest to full dive. */
        const val DIVE_ACCEL = 0.35
        const val CHASE_GAIN = 0.25
        /** The chase point: this far under the seat and behind along the owner's level motion. */
        const val BELOW = 2.0
        const val BEHIND = 1.0
        const val MATCH_DIST = 1.5
        const val MATCH_SPEED = 0.6
        const val MATCH_GAIN = 0.3
        const val MATCH_ACCEL = 0.25
        const val CATCH_DIST = 0.6
        const val MATCH_TIMEOUT = 30
        const val CATCH_LATE = 1.5
        /** Relative speed, blocks a tick, under which a pass through the seat takes the owner. */
        const val SWEEP_SLIP = 2.5
        /** Blocks a tick: under this after the catch, the move control flies on at the regular speed. */
        const val HANDOFF_SPEED = 0.5
        /** Radians a tick: the most the flight heading turns, about 10 degrees. */
        const val TURN_RATE = 0.175
        const val TURN_MIN_SPEED = 0.05
        /** Velocity change a tick with the owner aboard: brakes out of a full fall in about 20 ticks. */
        const val BRAKE_ACCEL = 0.2
        const val ARRIVE_GAIN = 0.3
        const val CRUISE_ABOVE = 3.0
        /** Blocks level from the land within which the goal steers with the land's velocity. */
        const val FINAL_RANGE = 4.0
        const val TARGET_MAX_TICKS = 400
        const val STUCK_WINDOW = 40
        const val STUCK_MOVE = 1.0
        const val FEET_EPSILON = 0.05
        const val METRES_PER_SEC_TO_BLOCKS_PER_TICK = 1.0 / 20.0
        const val MIN_DIR = 1.0e-6
        const val HALF = 0.5
        const val LAND_SLACK = 0.6
        const val FACE_SPEED = 0.05
        const val TURN_DEG = 15f
    }
}

/**
 * Whether a player falls, from their height sampled at the drake's goal checks: two samples in a row that dropped faster
 * than [FALL_RATE] blocks a tick. A server player's deltaMovement does not follow its packets, its y - yo is 0 when the
 * level ticked it before the drake, and a creative player's fall distance cannot be trusted; its height can.
 */
internal class VoidDrakeFallWatch {
    private var lastTick = NO_TICK
    private var lastY = 0.0
    private var drops = 0
    /** Blocks a tick at the last sample, down negative. */
    var rate = 0.0
        private set

    /** Feeds height [y] at game time [tick]; true while the player falls. */
    fun sample(tick: Long, y: Double): Boolean {
        val gap = tick - lastTick
        rate = if (gap > 0L) (y - lastY) / gap else 0.0
        // A gap or a jump faster than any fall (a teleport, a login, a ship carrying the player away) starts again.
        drops = if (lastTick == NO_TICK || gap <= 0L || gap > MAX_GAP || rate < -MAX_FALL_RATE) 0
            else if (rate < -FALL_RATE) drops + 1 else 0
        lastTick = tick
        lastY = y
        return drops >= FALL_SAMPLES
    }

    private companion object {
        const val NO_TICK = Long.MIN_VALUE
        /** Faster than a jump ever comes down before it lands (0.41 b/t at most). */
        const val FALL_RATE = 0.4
        const val FALL_SAMPLES = 2
        /** Terminal fall speed is 3.92 blocks a tick. */
        const val MAX_FALL_RATE = 4.5
        const val MAX_GAP = 4L
    }
}

/** Rescue dive speed cap, blocks a tick: above terminal fall speed (about 3.9). */
internal const val DRAKE_DIVE_MAX = 5.0
private const val VOID_PROBE = 24.0
private const val CLIP_LIFT = 0.5
private const val ARRIVE_SLACK = 0.5
private const val HOVER_SHARE = 0.5
private const val REPATH_TICKS = 10
private const val LOOK_TURN = 10f
