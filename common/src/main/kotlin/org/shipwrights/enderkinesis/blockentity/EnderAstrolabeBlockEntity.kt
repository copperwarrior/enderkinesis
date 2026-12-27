package org.shipwrights.enderkinesis.blockentity

import com.mojang.logging.LogUtils
import net.minecraft.core.BlockPos
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientGamePacketListener
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket
import net.minecraft.server.TickTask
import net.minecraft.network.chat.Component
import net.minecraft.resources.ResourceKey
import net.minecraft.resources.ResourceLocation
import net.minecraft.server.level.ServerLevel
import net.minecraft.util.RandomSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level as MCLevel
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.sounds.SoundSource
import org.shipwrights.enderkinesis.registry.EKSounds
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.block.EnderAstrolabeBlock
import org.shipwrights.enderkinesis.broomstick.BroomstickSeat
import org.shipwrights.enderkinesis.broomstick.BroomstickShips
import org.shipwrights.enderkinesis.dimension.AlmanacData
import org.shipwrights.enderkinesis.entity.ConstriliarMoveLog
import kotlin.math.sqrt
import org.shipwrights.enderkinesis.dimension.DimensionFilter
import org.shipwrights.enderkinesis.dimension.DimensionNames
import org.shipwrights.enderkinesis.registry.EKBlockEntities
import org.shipwrights.enderkinesis.registry.EKParticles
import org.shipwrights.enderkinesis.teleport.DimensionJumps
import org.shipwrights.enderkinesis.teleport.WidenedJumpGroup
import org.shipwrights.enderkinesis.teleport.carryShipyardEntities
import org.shipwrights.enderkinesis.teleport.relightShip
import org.shipwrights.enderkinesis.teleport.shipyardEntityIds
import org.shipwrights.enderkinesis.teleport.widenedJumpGroup
import org.shipwrights.enderkinesis.teleport.SafeTeleporter
import org.shipwrights.enderkinesis.physics.CrepusculiteLatticeForceInducer
import net.minecraft.server.level.ServerPlayer
import org.shipwrights.enderkinesis.util.Sga
import org.shipwrights.enderkinesis.util.modelY
import org.shipwrights.enderkinesis.util.riddenShip
import org.shipwrights.enderkinesis.util.shipyardShiftSince
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.ships.ServerShip
import org.valkyrienskies.core.api.world.ServerShipWorld
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.getLoadedShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.util.IEntityDraggingInformationProvider
import org.valkyrienskies.mod.common.vsCore
import org.valkyrienskies.core.api.util.GameTickOnly

@OptIn(GameTickOnly::class)
class EnderAstrolabeBlockEntity(pos: BlockPos, state: BlockState) :
    BlockEntity(EKBlockEntities.ENDER_ASTROLABE.get(), pos, state), Commandable {

    /** Staff left-click "Aim To" with an Almanac of Everywhere in the OTHER
     *  hand: cycle the destination through the almanac's stored entries —
     *  the same flow as right-clicking the astrolabe with the almanac, made
     *  remote. No almanac in the off-hand = no-op. */
    override fun executeAimCommand(
        player: net.minecraft.world.entity.player.Player,
        hostShip: org.valkyrienskies.core.api.ships.Ship?,
        contextStack: net.minecraft.world.item.ItemStack,
    ) {
        if (contextStack.item !is org.shipwrights.enderkinesis.item.AlmanacOfEverywhereItem) return
        cycleDestination(player, contextStack)
    }

    override fun executeStaffCommand(
        player: net.minecraft.world.entity.player.Player,
        hostShip: org.valkyrienskies.core.api.ships.Ship?,
        contextStack: net.minecraft.world.item.ItemStack,
    ) {
        toggleJump(player.level(), blockPos)
    }

    private var destination: ResourceLocation? = null

    /** Re-entrancy guard: a second jump must not start while a ship teleport relocates terrain. */
    private var jumping = false

    // Each successful [cycleDestination] picks a new random yaw (full 360°) for the body group,
    // a random pitch in [-4°, +15°] for the pitch_rot group, and a random roll (full 360°) for
    // the center group. The renderer interpolates from `*AtStart` toward `*Target` over
    // [ANIMATION_DURATION_TICKS] using an ease-out curve. Keeping both endpoints + the start
    // tick is enough for the client to render at any partial-tick; the server captures
    // `*AtStart` from the *previous* animation's current displayed value at the moment a new
    // one begins, so chaining tune events flows smoothly instead of snapping.
    private var yawAtStart: Float = 0f
    private var pitchAtStart: Float = 0f
    private var rollAtStart: Float = 0f
    private var yawTarget: Float = 0f
    private var pitchTarget: Float = 0f
    private var rollTarget: Float = 0f
    private var animationStartTick: Long = Long.MIN_VALUE

    // A right-click [toggleJump] does not teleport immediately. Instead [triggerJump] stamps
    // [chargeStartTick] and [chargeDurationTicks] and lets [serverTick] periodically scan for
    // an open landing slot in the destination — distributing the search across the charge
    // window. If any check finds one it's stored in [acceptedLandingPos]; the teleport at the
    // end of charge uses that pre-validated spot. If no check finds one by charge end, we
    // transition into a fail-out phase ([failOutStartTick] / [failOutDurationTicks]) that
    // eases the spin rate linearly back to 0 instead of teleporting.
    private var chargeStartTick: Long = -1L
    private var chargeDurationTicks: Long = 0L
    private var nextLandingCheckTick: Long = 0L
    private var acceptedLandingPos: Vec3? = null
    private var failOutStartTick: Long = -1L
    private var failOutDurationTicks: Long = 0L

    /** Game time of the tune puff. -1 when no puff is pending. */
    private var tunePuffTick: Long = -1L

    /** Charge ticks completed when the player cancelled. -1 when the fail-out is not a cancel. */
    private var cancelElapsedTicks: Long = -1L

    /** Crew/passengers are picked up within this radius of the astrolabe. */
    private val passengerBox: AABB get() = AABB(blockPos).inflate(8.0, 4.0, 8.0)

    /** Yaw to draw at game time [time] (game ticks + partialTick). Ease-out cubic from the
     *  pre-tune snapshot to the random target. Called from the BE renderer every frame. */
    fun displayYaw(time: Double): Float {
        if (animationStartTick == Long.MIN_VALUE) return yawTarget
        val elapsed = time - animationStartTick.toDouble()
        val t = (elapsed / ANIMATION_DURATION_TICKS).coerceIn(0.0, 1.0).toFloat()
        return lerpAngleRad(yawAtStart, yawTarget, easeOutCubic(t))
    }

    /** Pitch to draw at game time [time]. Same easing as [displayYaw]. */
    fun displayPitch(time: Double): Float {
        if (animationStartTick == Long.MIN_VALUE) return pitchTarget
        val elapsed = time - animationStartTick.toDouble()
        val t = (elapsed / ANIMATION_DURATION_TICKS).coerceIn(0.0, 1.0).toFloat()
        return lerpAngleRad(pitchAtStart, pitchTarget, easeOutCubic(t))
    }

    /** Roll for the centre group (spyglasses + globe) at game time [time]. Three overlays
     *  composed onto the underlying tune-animation roll:
     *  - **Charging** ([chargeStartTick] set): integrated spin from [chargeSpinRadians].
     *    Rate ramps `MIN → MAX` over the charge window.
     *  - **Failing out** ([failOutStartTick] set): the *completed* charge angle
     *    ([chargeAngleAtCompletion]) plus an integrated ease-down ([failOutEaseAngle]) that
     *    decays rate from MAX back to 0 across [FAIL_COAST_TICKS], then clicks back. Position keeps
     *    integrating (the centre group keeps turning, just slower and slower) until the
     *    rate reaches 0.
     *  - **Idle**: just the base. */
    fun displayRoll(time: Double): Float {
        val base = if (animationStartTick == Long.MIN_VALUE) {
            rollTarget
        } else {
            val elapsed = time - animationStartTick.toDouble()
            val t = (elapsed / ANIMATION_DURATION_TICKS).coerceIn(0.0, 1.0).toFloat()
            rollAtStart + (rollTarget - rollAtStart) * easeOutCubic(t)
        }
        if (chargeStartTick != -1L) return base + chargeSpinRadians(time)
        if (failOutStartTick != -1L) {
            if (cancelElapsedTicks != -1L) return base + chargeSpinAt(cancelElapsedTicks.toFloat()) + cancelOutAngle(time)
            return base + chargeAngleAtCompletion() + failOutEaseAngle(time)
        }
        return base
    }

    /** Integrated spin angle (radians) accumulated since charge began. Instantaneous
     *  rate ramps **exponentially** from [SPIN_RATE_RAD_PER_TICK_MIN] at `elapsed = 0` to
     *  [SPIN_RATE_RAD_PER_TICK_MAX] at `elapsed = duration`:
     *      `rate(t) = MIN · e^(k·t)`,  with  `k = ln(MAX/MIN) / duration`.
     *  Integrating: `angle(t) = (MIN / k) · (e^(k·t) − 1)`. The slow start + sharp final
     *  acceleration is the "winding up" feel — the centre group barely moves for most of
     *  the charge then whips around right before teleport fires. */
    private fun chargeSpinRadians(time: Double): Float {
        if (chargeDurationTicks <= 0L) return 0f
        val elapsed = (time - chargeStartTick.toDouble()).coerceAtLeast(0.0).toFloat()
        return chargeSpinAt(elapsed)
    }

    private fun chargeSpinAt(elapsedTicks: Float): Float {
        if (chargeDurationTicks <= 0L) return 0f
        // Clamp to duration so we don't overshoot past charge end (in case the BE ticker
        // takes one extra tick to fire the actual teleport).
        val clamped = elapsedTicks.coerceAtMost(chargeDurationTicks.toFloat())
        val kPerTick = SPIN_LN_RATIO / chargeDurationTicks.toFloat()
        return SPIN_RATE_RAD_PER_TICK_MIN / kPerTick *
            (Math.exp((kPerTick * clamped).toDouble()).toFloat() - 1f)
    }

    /** Cancel overlay: the spin coasts on from its rate at the cancel, then clicks back.
     *  The click-back starts at the click in `cancel.ogg` (0.25 s). */
    private fun cancelOutAngle(time: Double): Float {
        if (chargeDurationTicks <= 0L) return 0f
        val elapsed = (time - failOutStartTick.toDouble()).coerceAtLeast(0.0).toFloat()
        val kPerTick = SPIN_LN_RATIO / chargeDurationTicks.toFloat()
        val rate = SPIN_RATE_RAD_PER_TICK_MIN * Math.exp((kPerTick * cancelElapsedTicks).toDouble()).toFloat()
        // u·(2 − u) starts at `rate` when the coast angle is rate · T / 2.
        val coast = (rate * CANCEL_COAST_TICKS / 2f).coerceAtLeast(CANCEL_MIN_COAST_RAD)
        val u = (elapsed / CANCEL_COAST_TICKS).coerceAtMost(1f)
        return coast * u * (2f - u) - clickBack((elapsed - CANCEL_COAST_TICKS) / CANCEL_CLICK_TICKS)
    }

    /** Total spin angle the charge accumulated by the time it ran out, evaluated
     *  symbolically. Setting `t = duration` in the exponential integral gives
     *  `(MIN / k) · (MAX/MIN − 1) = (MAX − MIN) / k`, which simplifies to
     *  `(MAX − MIN) · duration / ln(MAX/MIN)`. Used during fail-out so the centre group
     *  picks up from where charge left it, not from the un-charged base. */
    private fun chargeAngleAtCompletion(): Float {
        if (chargeDurationTicks <= 0L) return 0f
        val durationF = chargeDurationTicks.toFloat()
        return (SPIN_RATE_RAD_PER_TICK_MAX - SPIN_RATE_RAD_PER_TICK_MIN) * durationF / SPIN_LN_RATIO
    }

    /** Fail-out overlay. The rate decays linearly from [SPIN_RATE_RAD_PER_TICK_MAX] (where
     *  charge ended) to 0 across [FAIL_COAST_TICKS]: `angle(t) = MAX · t · (1 − t / (2 · T))`.
     *  Then the group clicks back, at the clunk in `fail.ogg` (1.0 s). */
    private fun failOutEaseAngle(time: Double): Float {
        if (failOutDurationTicks <= 0L) return 0f
        val elapsed = (time - failOutStartTick.toDouble()).coerceAtLeast(0.0).toFloat()
        val clamped = elapsed.coerceAtMost(FAIL_COAST_TICKS)
        val coast = SPIN_RATE_RAD_PER_TICK_MAX * clamped * (1f - clamped / (2f * FAIL_COAST_TICKS))
        return coast - clickBack((elapsed - FAIL_COAST_TICKS) / FAIL_CLICK_TICKS)
    }

    private fun clickBack(fraction: Float): Float {
        val f = fraction.coerceIn(0f, 1f)
        return CLICK_BACK_RAD * f * (2f - f)
    }

    fun cycleDestination(player: Player, almanac: ItemStack) {
        val next = AlmanacData.cycle(almanac)
        if (next == null) {
            player.displayClientMessage(
                Component.translatable("message.enderkinesis.astrolabe.no_destinations"), true
            )
            return
        }
        destination = next
        beginTuneAnimation()
        (level as? ServerLevel)?.let {
            it.playSound(null, blockPos, EKSounds.ENDER_ASTROLABE_TUNE.get(), SoundSource.BLOCKS, 1.0f, 1.0f)
            tunePuffTick = it.gameTime + TUNE_PUFF_DELAY_TICKS
        }
        setChanged()
        // Friendly dimension name (fancy translation, else bare path), galactic-alphabet font.
        player.displayClientMessage(Sga.obfuscate(DimensionNames.display(next)), true)
    }

    /** Snap the current animation state to where it's displayed right now (the new "atStart"),
     *  pick a fresh random trio of targets, and stamp the animation start tick. Broadcasts the
     *  change to the client via [setChanged] + a block update so the renderer picks it up.
     *
     *  Yaw/pitch use short-arc lerping (the displayed angle is the orientation we want to
     *  end at, regardless of how we got there). Roll is treated differently — it's a *spin
     *  amount*, not an orientation — so the new target is `rollAtStart + delta` where the
     *  delta is uniform on `[0, 2π)`. The renderer sweeps through that full delta linearly,
     *  giving up to 360° of visible spin per tune. We normalise `rollAtStart` modulo 2π
     *  before adding the delta so the absolute stored values stay bounded across many tunes
     *  (otherwise float precision degrades after enough cycles). */
    private fun beginTuneAnimation() {
        val lvl = level ?: return
        val now = lvl.gameTime.toDouble()
        yawAtStart = displayYaw(now)
        pitchAtStart = displayPitch(now)
        rollAtStart = normalizeAngleRad(displayRoll(now))
        val rng: RandomSource = lvl.random
        yawTarget = (rng.nextDouble() * 2.0 * Math.PI).toFloat()
        // [-4°, +15°] uniform — keeps the rings nearly level with a slight upward bias.
        val pitchDeg = -4.0 + rng.nextDouble() * 19.0
        pitchTarget = Math.toRadians(pitchDeg).toFloat()
        // Cumulative 360° spin: target is current + a random delta on [0, 2π). The render
        // lerp is linear (NOT short-arc) so the spyglass / globe physically sweeps the full
        // delta on-screen instead of taking the short way home.
        val rollDelta = (rng.nextDouble() * 2.0 * Math.PI).toFloat()
        rollTarget = rollAtStart + rollDelta
        animationStartTick = lvl.gameTime
        // Force client sync. BE updates are sent on the next chunk tick.
        lvl.sendBlockUpdated(blockPos, blockState, blockState, 3)
    }

    /** Right-click and Staff of Command entry point. Starts the charge, or cancels a charge in progress with the
     *  silent fail-out animation. */
    fun toggleJump(level: MCLevel, pos: BlockPos) {
        if (level !is ServerLevel) return
        if (chargeStartTick != -1L) {
            startFailOut(level, null, "toggled off during charge")
        } else {
            triggerJump(level, pos)
        }
    }

    /** Fraction (0..1) of the charge window at game time [time]. Null when there is no charge. */
    fun chargeProgress(time: Double): Float? {
        if (chargeStartTick == -1L || chargeDurationTicks <= 0L) return null
        return ((time - chargeStartTick) / chargeDurationTicks).coerceIn(0.0, 1.0).toFloat()
    }

    override fun setLevel(level: MCLevel) {
        super.setLevel(level)
        if (level.isClientSide) EnderAstrolabeClientRegistry.register(level, this)
    }

    override fun setRemoved() {
        level?.let { if (it.isClientSide) EnderAstrolabeClientRegistry.unregister(it, this) }
        super.setRemoved()
    }

    /** CHARGING mirrors the charge state. Only this block entity writes it. */
    private fun setCharging(level: ServerLevel, charging: Boolean) {
        val state = blockState
        if (state.getValue(EnderAstrolabeBlock.CHARGING) != charging) {
            level.setBlock(blockPos, state.setValue(EnderAstrolabeBlock.CHARGING, charging), 3)
        }
    }

    /**
     * Starts a *charge window* whose length scales with the ship's
     * AABB radius (1 s per block of bounding-sphere radius). The real teleport fires
     * later, from [serverTick], once `level.gameTime − chargeStartTick ≥ chargeDurationTicks`.
     *
     *  We can't use `server.tell(TickTask(targetTick, …))` for the delay: vanilla's
     *  `MinecraftServer.shouldRun(TickTask)` returns true whenever `haveTime()` is true
     *  (which is most of every tick), so the task fires on the *same* tick it was queued
     *  on — `TickTask.tick` is only used for priority/throttling, not actual delay. The
     *  geode-assembly code "works" with TickTask because it retries until the chunk is
     *  loaded; we need a deterministic time-based delay, hence the BE ticker.
     *
     *  Re-entrancy: triggers during charge, fail-out, or the teleport itself are ignored.
     */
    private fun triggerJump(level: ServerLevel, pos: BlockPos) {
        if (jumping || chargeStartTick != -1L || failOutStartTick != -1L) return
        val ship = level.getLoadedShipManagingPos(pos) as? LoadedServerShip
        val group = ship?.let { level.widenedJumpGroup(it.id) }
        val target = destination?.let { level.server.getLevel(ResourceKey.create(Registries.DIMENSION, it)) }
        val refusal = ship?.let { jumpRefusal(level, group, target) }
        if (refusal != null) {
            announce(level, refusal)
            level.playSound(null, blockPos, EKSounds.ENDER_ASTROLABE_FAIL.get(), SoundSource.BLOCKS, 1.0f, 1.0f)
            return
        }
        val radius = when {
            ship == null -> 0.0
            else -> group?.let { groupRadius(level, it.members) } ?: computeShipRadius(ship)
        }
        // 1 s per block of group radius, with a floor so even tiny ships visibly charge.
        val durationTicks = (radius * 20.0).toLong().coerceAtLeast(MIN_CHARGE_TICKS)

        chargeStartTick = level.gameTime
        chargeDurationTicks = durationTicks
        acceptedLandingPos = null
        nextLandingCheckTick = 0L          // first check fires on the very first serverTick
        setCharging(level, true)
        setChanged()
        level.sendBlockUpdated(blockPos, blockState, blockState, 3)

        level.playSound(
            null, blockPos,
            EKSounds.ENDER_ASTROLABE_CHARGE_START.get(), SoundSource.BLOCKS,
            1.0f, 1.0f,
        )

    }

    /** Per-tick check from the block's `BlockEntityTicker`. Drives the charge → teleport
     *  pipeline and the fail-out ease-down. Branches:
     *   - **Charging**: every `chargeDurationTicks / LANDING_CHECKS_PER_CHARGE` ticks try
     *     a landing attempt; lock in the first success. At charge end, teleport if locked
     *     in, otherwise start fail-out.
     *   - **Failing out**: wait for the ease-down to finish, then bake the final centre-
     *     group angle into the persistent roll state and return to idle. */
    fun serverTick(level: ServerLevel, pos: BlockPos) {
        if (tunePuffTick != -1L && level.gameTime >= tunePuffTick) {
            tunePuffTick = -1L
            emitTunePuff(level, pos)
        }
        if (jumping) return
        if (chargeStartTick != -1L) chargingTick(level, pos)
        else if (failOutStartTick != -1L) failOutTick(level)
    }

    /** Puff from random points in the collision shape. Each box gets a share by its volume. */
    private fun emitTunePuff(level: ServerLevel, pos: BlockPos) {
        val boxes = blockState.getCollisionShape(level, pos).toAabbs()
        val totalVolume = boxes.sumOf { it.xsize * it.ysize * it.zsize }
        if (totalVolume <= 0.0) return
        // On a ship, [pos] is a shipyard position.
        val shipToWorld = level.getLoadedShipManagingPos(pos)?.transform?.shipToWorld
        val rng = level.random
        val point = Vector3d()
        for (box in boxes) {
            val share = box.xsize * box.ysize * box.zsize / totalVolume
            val count = Math.round(TUNE_PUFF_COUNT * share).toInt().coerceAtLeast(1)
            repeat(count) {
                point.set(
                    pos.x + box.minX + rng.nextDouble() * box.xsize,
                    pos.y + box.minY + rng.nextDouble() * box.ysize,
                    pos.z + box.minZ + rng.nextDouble() * box.zsize,
                )
                shipToWorld?.transformPosition(point)
                level.sendParticles(
                    ParticleTypes.REVERSE_PORTAL, point.x, point.y, point.z, 1, 0.0, 0.0, 0.0, TUNE_PUFF_SPEED,
                )
            }
        }
    }

    private fun chargingTick(level: ServerLevel, pos: BlockPos) {
        val now = level.gameTime
        val elapsed = now - chargeStartTick

        // Periodic open-space check, distributed across the charge window. Stops trying
        // once a landing is locked in.
        if (acceptedLandingPos == null && elapsed >= nextLandingCheckTick) {
            attemptLandingCheck(level, pos)
            val interval = (chargeDurationTicks / LANDING_CHECKS_PER_CHARGE).coerceAtLeast(1L)
            nextLandingCheckTick = elapsed + interval
        }

        if (elapsed >= chargeDurationTicks) {
            if (acceptedLandingPos != null || level.getLoadedShipManagingPos(pos) == null) {
                // Either we have a confirmed ship-landing slot, or this is a no-ship
                // (player) teleport whose landing logic is handled inside doJump. Proceed.
                executeJumpAfterCharge(level, pos)
            } else {
                startFailOut(level, "message.enderkinesis.astrolabe.no_safe_landing", "no landing found across all attempts")
            }
        }
    }

    private fun failOutTick(level: ServerLevel) {
        val now = level.gameTime
        if (now - failOutStartTick < failOutDurationTicks) return
        // Ease-out finished. Bake the final displayed roll into the persistent animation
        // state so [displayRoll] returns the same value once we clear the fail-out flag.
        val finalDisplayed = displayRoll(now.toDouble())
        rollAtStart = finalDisplayed
        rollTarget = finalDisplayed
        animationStartTick = Long.MIN_VALUE
        failOutStartTick = -1L
        failOutDurationTicks = 0L
        cancelElapsedTicks = -1L
        chargeDurationTicks = 0L
        setChanged()
        level.sendBlockUpdated(blockPos, blockState, blockState, 3)
    }

    /** Try a single open-space scan against the (ship-mounted) destination landing. On
     *  success, stores the result in [acceptedLandingPos] for the eventual teleport.
     *  No-op for world-frame astrolabes — those resolve their landing inside `doJump`. */
    private fun attemptLandingCheck(level: ServerLevel, pos: BlockPos) {
        val dest = destination ?: return
        if (!DimensionFilter.isAllowed(dest)) return
        val targetKey = ResourceKey.create(Registries.DIMENSION, dest)
        val target = level.server.getLevel(targetKey) ?: return
        if (target.dimension() == level.dimension()) return
        val ship = level.getLoadedShipManagingPos(pos) as? LoadedServerShip ?: return
        val group = level.widenedJumpGroup(ship.id) ?: return
        val box = worldBox(allShipsOf(level, group.members)) ?: return
        val minX = box.minX; val minY = box.minY; val minZ = box.minZ
        val maxX = box.maxX; val maxY = box.maxY; val maxZ = box.maxZ
        val scale = level.dimensionType().coordinateScale() / target.dimensionType().coordinateScale()
        val approxX = Math.floor((minX + maxX) * 0.5 * scale).toInt()
        val approxZ = Math.floor((minZ + maxZ) * 0.5 * scale).toInt()
        val sizeX = maxX - minX
        val sizeY = maxY - minY
        val sizeZ = maxZ - minZ
        val landing = SafeTeleporter.findShipLanding(target, approxX, approxZ, sizeX, sizeY, sizeZ, minY)
        if (landing != null) acceptedLandingPos = landing
    }

    /** Transition into the ease-out phase. The centre-group spin keeps integrating
     *  downward from the peak rate ([displayRoll]'s fail-out branch) until it reaches 0,
     *  at which point [failOutTick] bakes the position and returns to idle. Pass null for
     *  [messageKey] to fail out silently (no chat announcement). */
    private fun startFailOut(level: ServerLevel, messageKey: String?, logReason: String) {
        failOutStartTick = level.gameTime
        // A null message is the player cancel.
        if (messageKey == null) {
            cancelElapsedTicks = (level.gameTime - chargeStartTick).coerceIn(0L, chargeDurationTicks)
            failOutDurationTicks = CANCEL_OUT_DURATION_TICKS
        } else {
            cancelElapsedTicks = -1L
            failOutDurationTicks = FAIL_OUT_DURATION_TICKS
        }
        // Important: KEEP chargeDurationTicks so chargeAngleAtCompletion() still has a
        // valid duration to compute the spin angle accumulated by the end of charge. We
        // just stop being "charging" by clearing chargeStartTick.
        chargeStartTick = -1L
        nextLandingCheckTick = 0L
        setCharging(level, false)
        setChanged()
        level.sendBlockUpdated(blockPos, blockState, blockState, 3)
        if (messageKey != null) announce(level, Component.translatable(messageKey))
        val sound = if (messageKey == null) EKSounds.ENDER_ASTROLABE_CANCEL else EKSounds.ENDER_ASTROLABE_FAIL
        level.playSound(null, blockPos, sound.get(), SoundSource.BLOCKS, 1.0f, 1.0f)
    }

    /** Charge window has finished — bake the accumulated spin into the persistent roll
     *  state (so the displayed roll doesn't snap back when we clear charge fields), clear
     *  the charge fields, run the real teleport, and broadcast the new state.
     *
     *  Note: [doJump] picks up [acceptedLandingPos] if set, so a confirmed landing from
     *  one of the distributed checks is what actually gets used for the ship teleport. */
    private fun executeJumpAfterCharge(level: ServerLevel, pos: BlockPos) {
        if (chargeStartTick == -1L) return                  // canceled / never armed
        // Freeze the displayed roll where it currently is. Setting `animationStartTick =
        // MIN_VALUE` makes [displayRoll]'s base path return `rollTarget`; we set both
        // start and target to the displayed value so there's no further animation step.
        val now = level.gameTime.toDouble()
        val finalDisplayed = displayRoll(now)
        rollAtStart = finalDisplayed
        rollTarget = finalDisplayed
        animationStartTick = Long.MIN_VALUE
        chargeStartTick = -1L
        chargeDurationTicks = 0L
        nextLandingCheckTick = 0L
        setCharging(level, false)
        setChanged()
        level.sendBlockUpdated(blockPos, blockState, blockState, 3)

        if (jumping) return
        jumping = true
        try {
            doJump(level, pos)
        } finally {
            jumping = false
            acceptedLandingPos = null               // clear regardless of teleport outcome
        }
    }

    /** Bounding-sphere radius of the ship's *local* AABB in blocks — used to size the
     *  charge window. Half the diagonal of `ship.shipAABB`, which lives in the ship's
     *  body frame and is therefore invariant under rotation. (The earlier version used
     *  the world AABB of the rotated OBB, which made the charge time wobble with the
     *  ship's yaw — a 10×3×10 ship rotated 45° around Y grows its world AABB to about
     *  14×3×14 and would have charged ~40 % longer just because of orientation.) */
    private fun computeShipRadius(ship: ServerShip): Double {
        val sb = ship.shipAABB ?: return 0.0
        val dx = (sb.maxX() - sb.minX()).toDouble()
        val dy = (sb.maxY() - sb.minY()).toDouble()
        val dz = (sb.maxZ() - sb.minZ()).toDouble()
        return sqrt(dx * dx + dy * dy + dz * dz) / 2.0
    }

    /** Yaw-invariant radius of [members]: far reach of each member's bounding sphere from the mean centre. */
    private fun groupRadius(level: ServerLevel, members: LongArray): Double? {
        val ships = allShipsOf(level, members).filter { it.shipAABB != null }
        if (ships.isEmpty()) return null
        val centres = ships.map { shipWorldCentre(it) }
        val mean = Vector3d()
        for (c in centres) mean.add(c)
        mean.div(centres.size.toDouble())
        var radius = 0.0
        for (i in ships.indices) radius = maxOf(radius, centres[i].distance(mean) + computeShipRadius(ships[i]))
        return radius
    }

    private fun shipWorldCentre(ship: ServerShip): Vector3d {
        val sb = checkNotNull(ship.shipAABB)
        return ship.transform.shipToWorld.transformPosition(
            Vector3d(
                (sb.minX() + sb.maxX()) / 2.0,
                (sb.minY() + sb.maxY()) / 2.0,
                (sb.minZ() + sb.maxZ()) / 2.0,
            ),
        )
    }

    /** The message that refuses a jump of [group] to [target], or null when it may jump. A null group is over the cap. */
    private fun jumpRefusal(level: ServerLevel, group: WidenedJumpGroup?, target: ServerLevel?): Component? {
        if (group == null || DimensionJumps.worldHeld(level, group.members)) return Component.translatable("message.enderkinesis.astrolabe.held")
        if (target != null && !DimensionJumps.fits(target, group.members)) return Component.translatable("message.enderkinesis.astrolabe.too_tall")
        return null
    }

    private fun loadedShipsOf(level: ServerLevel, group: LongArray): List<LoadedServerShip> {
        val ships = level.shipObjectWorld.loadedShips
        val out = ArrayList<LoadedServerShip>(group.size)
        for (id in group) ships.getById(id)?.let(out::add)
        return out
    }

    private fun allShipsOf(level: ServerLevel, group: LongArray): List<ServerShip> {
        val ships = level.shipObjectWorld.allShips
        val out = ArrayList<ServerShip>(group.size)
        for (id in group) ships.getById(id)?.let(out::add)
        return out
    }

    /** The world box over the oriented ship boxes of [ships]; null when no ship has a box. */
    private fun worldBox(ships: List<ServerShip>): AABB? {
        var minX = Double.MAX_VALUE; var minY = Double.MAX_VALUE; var minZ = Double.MAX_VALUE
        var maxX = -Double.MAX_VALUE; var maxY = -Double.MAX_VALUE; var maxZ = -Double.MAX_VALUE
        val corner = Vector3d()
        var any = false
        for (member in ships) {
            val sb = member.shipAABB ?: continue
            any = true
            val s2w = member.transform.shipToWorld
            for (cxI in intArrayOf(sb.minX(), sb.maxX())) {
                for (cyI in intArrayOf(sb.minY(), sb.maxY())) {
                    for (czI in intArrayOf(sb.minZ(), sb.maxZ())) {
                        corner.set(cxI.toDouble(), cyI.toDouble(), czI.toDouble())
                        s2w.transformPosition(corner)
                        if (corner.x < minX) minX = corner.x; if (corner.x > maxX) maxX = corner.x
                        if (corner.y < minY) minY = corner.y; if (corner.y > maxY) maxY = corner.y
                        if (corner.z < minZ) minZ = corner.z; if (corner.z > maxZ) maxZ = corner.z
                    }
                }
            }
        }
        return if (any) AABB(minX, minY, minZ, maxX, maxY, maxZ) else null
    }

    /**
     * Adds the riders of [ship] that [into] does not hold yet: entities VS2 drags with it, entities on its seats, and
     * entities inside its box. On a scaled-down ship a seated rider can be several ship blocks out of the box.
     */
    private fun collectRiders(level: ServerLevel, ship: LoadedServerShip, into: MutableMap<Entity, LoadedServerShip>) {
        val sb = ship.shipAABB ?: return
        val box = worldBox(listOf(ship)) ?: return
        val region = box.inflate(RIDER_QUERY_INFLATE_BLOCKS)
        val shipId = ship.id
        val worldToShip = ship.transform.worldToShip
        val local = Vector3d()
        for (e in level.getEntitiesOfClass(Entity::class.java, region) { c ->
            if (c.riddenShip()?.id == shipId) return@getEntitiesOfClass true
            // A broomstick's riders go only with the broomstick, and its seat is made again at the other side.
            if (c.rootVehicle is BroomstickSeat) return@getEntitiesOfClass false
            val info = (c as? IEntityDraggingInformationProvider)?.draggingInformation
            val dragged = info != null && info.lastShipStoodOn == shipId && info.isEntityBeingDraggedByAShip()
            dragged || run {
                val p = c.position()
                worldToShip.transformPosition(local.set(p.x, p.y, p.z))
                local.x in sb.minX().toDouble()..sb.maxX().toDouble() &&
                    local.y in sb.minY().toDouble()..sb.maxY().toDouble() &&
                    local.z in sb.minZ().toDouble()..sb.maxZ().toDouble()
            }
        }) into.putIfAbsent(e, ship)
    }

    private fun doJump(level: ServerLevel, pos: BlockPos) {
        val dest = destination
        if (dest == null || !DimensionFilter.isAllowed(dest)) {
            announce(level, Component.translatable("message.enderkinesis.astrolabe.no_destinations"))
            return
        }
        val targetKey = ResourceKey.create(Registries.DIMENSION, dest)
        val target = level.server.getLevel(targetKey)
        if (target == null) {
            announce(level, Component.translatable("message.enderkinesis.astrolabe.unknown_dimension"))
            return
        }
        if (target.dimension() == level.dimension()) {
            // No point teleporting into the dimension we're already in.
            announce(level, Component.translatable("message.enderkinesis.astrolabe.same_dimension"))
            return
        }

        // Cross-dimension scale ratio (e.g. Nether is 1/8 of the Overworld in X/Z).
        val scale = level.dimensionType().coordinateScale() / target.dimensionType().coordinateScale()

        // `pos` is used only to identify which ship the astrolabe sits on — never for the
        // destination. The jump is ship world centre → scaled ship world centre.
        val ship = level.getLoadedShipManagingPos(pos) as? LoadedServerShip
        if (ship == null) {
            // Not on a ship — `pos` is a real world position; fall back to player teleport.
            val approxX = Math.floor(pos.x * scale).toInt()
            val approxZ = Math.floor(pos.z * scale).toInt()
            if (Math.abs(approxX) > MAX_WORLD_COORD || Math.abs(approxZ) > MAX_WORLD_COORD) {
                announce(level, Component.translatable("message.enderkinesis.astrolabe.out_of_bounds"))
                return
            }
            val spot = SafeTeleporter.findSafeSpot(target, approxX, approxZ)
            if (spot == null) {
                announce(level, Component.translatable("message.enderkinesis.astrolabe.no_safe_landing"))
                return
            }
            val passengers = level.getEntitiesOfClass(Player::class.java, passengerBox)
            for (p in passengers) SafeTeleporter.teleport(p, target, spot)
            return
        }

        // A ship-mounted astrolabe's `pos` is a shipyard coordinate; scaling it would aim the jump into the
        // shipyard band (VS2 ship-lookup recursion). The jump scales the group's real world box instead.
        val sb = ship.shipAABB ?: return
        val widened = level.widenedJumpGroup(ship.id)
        jumpRefusal(level, widened, target)?.let {
            announce(level, it)
            return
        }
        val group = widened ?: return
        val groupShips = loadedShipsOf(level, group.members)
        val box = worldBox(allShipsOf(level, group.members)) ?: return
        val minX = box.minX; val minY = box.minY; val minZ = box.minZ
        val maxX = box.maxX; val maxY = box.maxY; val maxZ = box.maxZ

        // World-bound safety. Vanilla MC chokes on chunk generation past ±MAX_WORLD_COORD;
        // `WorldGenRegion.getChunk` throws `RuntimeException("We are asking a region for a
        // chunk out of bound")` and the server dies. The cross-dim scale multiplier is the
        // amplifier — Nether→Overworld is ×8, so a ship at Nether x = 4 M lands at OW
        // x = 32 M and from there every subsequent teleport stays past the limit. Refuse
        // the jump if either the source ship's centre or the scaled destination centre is
        // past the safe bound; the player gets an in-bounds message and the ship stays put.
        val srcCenterX = (minX + maxX) * 0.5
        val srcCenterZ = (minZ + maxZ) * 0.5
        val dstCenterX = srcCenterX * scale
        val dstCenterZ = srcCenterZ * scale
        if (Math.abs(srcCenterX) > MAX_WORLD_COORD || Math.abs(srcCenterZ) > MAX_WORLD_COORD ||
            Math.abs(dstCenterX) > MAX_WORLD_COORD || Math.abs(dstCenterZ) > MAX_WORLD_COORD) {
            announce(level, Component.translatable("message.enderkinesis.astrolabe.out_of_bounds"))
            return
        }

        val shipId = ship.id
        // Each jumping ship carries its own riders; an entity goes with the first ship that holds it.
        val riderShips = LinkedHashMap<Entity, LoadedServerShip>()
        for (member in groupShips) collectRiders(level, member, riderShips)
        val riders = riderShips.keys.map { it to it.position() }

        // Riding-tree snapshot — for every captured rider that's currently a passenger of
        // another entity, record the (passenger-UUID, vehicle-UUID) link. UUIDs survive
        // [Entity.changeDimension] (vanilla's [Entity.restoreFrom] saves & re-loads the
        // entity NBT, which includes the UUID), so after all teleports complete we can
        // resolve both endpoints via [ServerLevel.getEntity] in the destination dim and
        // re-establish the ride. Without this, cross-dim teleport drops every riding
        // relationship — vanilla's [Entity.changeDimension] unmounts on the way out.
        val ridingLinks: List<Pair<java.util.UUID, java.util.UUID>> =
            riderShips.keys.mapNotNull { e ->
                e.vehicle?.let { v -> e.uuid to v.uuid }
            }

        // FREEZE — pin every captured rider in place between the pre-teleport snapshot
        // and the post-teleport unfreeze (after the destination ship is fully loaded).
        // We zero their server-side `deltaMovement` and flip on `noGravity`; the listener
        // below re-applies both each tick so any in-flight physics impulse gets clobbered
        // before it can move the entity. Per-entity original `noGravity` state is saved
        // so we can restore exactly what was there (some entities — armor stands, item
        // frames — legitimately spawn with gravity off and shouldn't be re-gravitied on
        // our way out).
        // Original-noGravity capture goes through the shared refcounted map so two
        // jumps that overlap on the same entity don't double-record `original = true`
        // (the second jump's read would see the first jump's already-applied
        // `noGravity = true`). Refcount goes up here; unfreezeAll decrements and only
        // restores when it hits 0.
        for ((entity, _) in riders) {
            recordOriginalAndIncrement(entity)
            frozenEntities[entity.uuid] = entity
            entity.isNoGravity = true
            entity.deltaMovement = Vec3.ZERO
        }

        // Scale the ship's current world centre into the target dimension.
        val approxX = Math.floor((minX + maxX) * 0.5 * scale).toInt()
        val approxZ = Math.floor((minZ + maxZ) * 0.5 * scale).toInt()

        // Prefer the landing we already validated during the charge phase via
        // [attemptLandingCheck]. Fall back to a fresh OBB scan if for whatever reason
        // executeJumpAfterCharge ran without one (defensive — the chargingTick guard
        // shouldn't let that happen for ship-mounted astrolabes).
        val landing = acceptedLandingPos ?: SafeTeleporter.findShipLanding(
            target, approxX, approxZ, maxX - minX, maxY - minY, maxZ - minZ, minY,
        )
        if (landing == null) {
            for ((entity, _) in riders) releaseFreeze(entity.uuid, entity)
            announce(level, Component.translatable("message.enderkinesis.astrolabe.no_safe_landing"))
            return
        }

        // Move the ship so its world AABB centre lands on the OBB-scanned spot. `newPos` is the
        // ship's new positionInWorld (VS2's createNewShipTransform sets position = newPos, keeping
        // positionInShip); under unchanged rotation that pivot and the AABB centre differ by a
        // constant, so translating positionInWorld by this delta lands the AABB centre on target.
        val curCenter = Vec3((minX + maxX) * 0.5, (minY + maxY) * 0.5, (minZ + maxZ) * 0.5)
        val delta = landing.subtract(curCenter)
        // ASTRO-DEBUG: strip
        if (ConstriliarMoveLog.ENABLED) {
            LOG.info("[ASTRO-DEBUG] capture shipPos={} aabbCentre={} landing={} delta={}",
                ship.transform.positionInWorld, curCenter, landing, delta)
        }


        // Per-tick wait-and-unfreeze loop. We can't use `vsCore.afterShipTeleportEvent` +
        // `TickTask(now+1)` like before, because that fires before the ship's chunks have
        // re-loaded in the destination — and we need the destination ship fully loaded
        // before we move entities into it (otherwise they spawn into not-yet-loaded chunks
        // and get into limbo). Instead, register a [TickEvent.SERVER_POST] listener that:
        //
        //   1. Each tick, re-applies the freeze (`deltaMovement = 0`, `noGravity = true`)
        //      to every captured rider — physics impulses that fire between ticks get
        //      clobbered before they can move anything.
        //   2. Each tick, checks `target.shipObjectWorld.loadedShips.getById(shipId)`.
        //      VS2 removes the ship from `loadedShips` on cross-dim teleport and re-adds
        //      it once the destination chunks have loaded; treating non-null as "ready"
        //      gives a deterministic "ship is fully loaded" gate without polling chunk
        //      state directly.
        //   3. Once ready (or after [POST_TELEPORT_TIMEOUT_TICKS] as a safety net), executes
        //      the rider teleport + remount + particle burst, restores each entity's
        //      original `noGravity` state, and unregisters the listener.
        //
        //  The listener captures everything it needs via closure (riders, ridingLinks,
        //  frozenStates, delta, shipId, dimension keys, createdAtTick); no BE-side state
        //  is required. The unregister-self trick uses an [AtomicReference] holder so the
        //  lambda can refer to itself at unregister-time.
        val capturedRiders = riders.map { (e, p) ->
            val carrier = riderShips.getValue(e)
            val worldToShip = carrier.transform.worldToShip
            RiderCapture(
                e.uuid, p, carrier.id,
                worldToShip.transformPosition(Vector3d(p.x, p.y, p.z)),
                worldToShip.transformDirection(yawFacing(e.yRot)),
                e.yRot,
            )
        }
        val groupShipIds = groupShips.map { it.id }
        // Each ship's shipyard place and lattice water line before the jump; see [CrepusculiteLatticeForceInducer.carryAcrossJump].
        val inShipBefore = groupShips.associate { it.id to Vector3d(it.transform.positionInShip) }
        val modelYBefore = groupShips.associate { it.id to it.modelY }
        val waterLineBefore = groupShips.mapNotNull { s ->
            s.getAttachment(CrepusculiteLatticeForceInducer::class.java)?.let { s.id to it.waterLineY }
        }.toMap()
        val inducersCarried = java.util.concurrent.atomic.AtomicBoolean(false)
        val sourceDimKey = level.dimension()
        val targetDimKey = target.dimension()
        val createdAtTick = level.gameTime
        val listenerRef = java.util.concurrent.atomic.AtomicReference<
            dev.architectury.event.events.common.TickEvent.Server?>(null)
        // Idempotent unfreeze. Decrements the shared refcount for every captured rider
        // exactly once across this jump's lifetime; the [unfrozenOnce] flag guards against
        // the catch block firing after the normal flow already unfroze (which would
        // otherwise double-decrement and prematurely restore an entity that another jump
        // still has frozen). Looks up entities in both dims because a rider can be in
        // either (mid-teleport, partially-completed teleport, etc.).
        val heldSeats = LinkedHashMap<Long, BroomstickSeat>()
        val unfrozenOnce = java.util.concurrent.atomic.AtomicBoolean(false)
        val unfreezeAll: (ServerLevel?, ServerLevel?) -> Unit = { src, dst ->
            if (unfrozenOnce.compareAndSet(false, true)) {
                for ((uuid, _) in capturedRiders) {
                    releaseFreeze(uuid, dst?.getEntity(uuid) ?: src?.getEntity(uuid))
                }
                for (seat in heldSeats.values) seat.endJumpHold()
            }
        }
        // Defer the unregister to a server task so it runs *outside* the SERVER_POST
        // listener-iteration. Calling `TickEvent.SERVER_POST.unregister(it)` directly from
        // inside the listener body mutates the backing ArrayList while the event dispatcher
        // is iterating it → `ConcurrentModificationException` on the next listener's
        // `iter.next()`. `MinecraftServer.tell(TickTask)` queues the runnable on the server's
        // task queue, which is drained between tick phases (before SERVER_POST iteration of
        // the *next* tick), so the unregister lands at a safe point.
        //
        // The local `flagged` AtomicBoolean prevents double-queuing the unregister task in
        // the rare case both the normal flow and the catch block fire `unregisterSelf` on
        // the same listener invocation.
        val unregisterFlagged = java.util.concurrent.atomic.AtomicBoolean(false)
        val unregisterSelf: (net.minecraft.server.MinecraftServer) -> Unit = { srv ->
            if (unregisterFlagged.compareAndSet(false, true)) {
                listenerRef.get()?.let { l ->
                    srv.tell(net.minecraft.server.TickTask(srv.tickCount + 1) {
                        dev.architectury.event.events.common.TickEvent.SERVER_POST.unregister(l)
                    })
                }
            }
        }

        val listener = dev.architectury.event.events.common.TickEvent.Server { srv ->
            // The deferred unregister lets one more tick run; skip it or the re-freeze sticks.
            if (unfrozenOnce.get()) {
                unregisterSelf(srv)
                return@Server
            }
            val sourceLvl = srv.getLevel(sourceDimKey)
            val targetLvl = srv.getLevel(targetDimKey)
            if (sourceLvl == null || targetLvl == null) {
                // Either dim went away while we were waiting (shouldn't normally happen, but
                // a defensive listener that just unregisters here would *leak* every frozen
                // rider's noGravity = true). Unfreeze on whichever level is still live before
                // dropping out — better to over-restore than to leave the player floating.
                unfreezeAll(sourceLvl, targetLvl)
                unregisterSelf(srv)
                return@Server
            }
            try {

            // Re-apply the freeze each tick. The captured rider might be in either dim
            // depending on whether the ship has finished teleporting yet — look in both.
            for ((uuid, _) in capturedRiders) {
                val entity = frozenEntities[uuid]?.takeIf { !it.isRemoved }
                    ?: sourceLvl.getEntity(uuid) ?: targetLvl.getEntity(uuid) ?: continue
                entity.deltaMovement = Vec3.ZERO
                if (!entity.isNoGravity) entity.isNoGravity = true
            }

            // [createdAtTick] is [Level.gameTime] (the world's persisted clock, a Long that
            // can run into the millions on long-played worlds); [srv.tickCount] is the
            // server's *uptime* counter, reset to 0 each launch. Subtracting one from the
            // other gives a wildly-negative bogus elapsed (~-561 717t on the observed
            // teleport) that breaks both the diagnostic log *and* the timeout safety net —
            // `negative < POST_TELEPORT_TIMEOUT_TICKS` is always true, so a wait that
            // genuinely needed to time out would have spun forever. Read both endpoints
            // from `gameTime` so they're on the same clock.
            val elapsed = (sourceLvl.gameTime - createdAtTick).toInt()
            val targetShips = targetLvl.shipObjectWorld.loadedShips
            val targetShip = targetShips.getById(shipId)
            if (groupShipIds.any { targetShips.getById(it) == null } && elapsed < POST_TELEPORT_TIMEOUT_TICKS) {
                // Ship hasn't finished loading in destination yet — keep waiting.
                return@Server
            }

            // Locate the (now-loaded) ship for logging + the particle burst.
            val landedShipForFx = targetShip as? LoadedServerShip

            if (inducersCarried.compareAndSet(false, true)) {
                for (id in groupShipIds) {
                    val landed = targetShips.getById(id) as? LoadedServerShip ?: continue
                    val inducer = landed.getAttachment(CrepusculiteLatticeForceInducer::class.java) ?: continue
                    // A lattice that already ticked in the target rebuilt its own inducer: leave it.
                    if (inducer.waterLineY != waterLineBefore[id]) continue
                    val before = inShipBefore[id] ?: continue
                    val now = landed.transform.positionInShip
                    inducer.carryAcrossJump(
                        delta.y,
                        Math.round(now.x() - before.x).toInt(), Math.round(now.y() - before.y).toInt(), Math.round(now.z() - before.z).toInt(),
                    )
                }
            }

            // Read before the teleport, which takes each rider off its seat.
            val seated = heldSeats.mapValues { (_, seat) -> seat.passengers.map { it.uuid } }

            // The ship keeps moving while the target loads it, so place riders from ship space, not oldPos + delta.
            for (rider in capturedRiders) {
                val entity = frozenEntities[rider.uuid]?.takeIf { !it.isRemoved }
                    ?: sourceLvl.getEntity(rider.uuid) ?: targetLvl.getEntity(rider.uuid) ?: continue
                val carrier = targetShips.getById(rider.shipId)
                if (carrier == null) {
                    val old = rider.worldPos
                    SafeTeleporter.teleportToEntity(entity, targetLvl, old.x + delta.x, old.y + delta.y, old.z + delta.z)
                        ?.let { frozenEntities.replace(rider.uuid, it) }
                    continue
                }
                val toWorld = carrier.transform.shipToWorld
                val shiftY = carrier.shipyardShiftSince(modelYBefore.getValue(rider.shipId))
                val at = toWorld.transformPosition(Vector3d(rider.shipPos).add(0.0, shiftY.toDouble(), 0.0))
                val facing = toWorld.transformDirection(Vector3d(rider.shipFacing))
                // A player keeps the look it has now (its client turned on while it waited), turned with the ship.
                val shipTurn = facingYaw(facing)?.let { net.minecraft.util.Mth.wrapDegrees(it - rider.worldYaw) } ?: 0f
                // A broomstick turns to its pilot's look, so the look must not turn with it.
                val keepsLook = seated.values.any { rider.uuid in it }
                val yaw = if (keepsLook) entity.yRot else if (entity is ServerPlayer) entity.yRot + shipTurn else facingYaw(facing) ?: entity.yRot
                SafeTeleporter.teleportToEntity(entity, targetLvl, at.x, at.y, at.z, yaw)
                    ?.let { frozenEntities.replace(rider.uuid, it) }
                // ASTRO-DEBUG: strip
                if (ConstriliarMoveLog.ENABLED) {
                    val oldStyle = rider.worldPos.add(delta)
                    LOG.info("[ASTRO-DEBUG] place rider={} tick+{} shipPos={} oldStyle={} shipSpace={} dist={}",
                        entity.name.string, elapsed, targetShip?.transform?.positionInWorld, oldStyle, at,
                        oldStyle.distanceTo(Vec3(at.x, at.y, at.z)))
                }
            }

            // The ship's sections carry the old level's sky light (none from the End or the Nether): light them again.
            if (sourceLvl.dimensionType().hasSkyLight() != targetLvl.dimensionType().hasSkyLight()) {
                for (id in groupShipIds) (targetShips.getById(id) as? LoadedServerShip)?.let { relightShip(targetLvl, it) }
            }

            // Step 2: re-establish riding via UUID lookup. UUIDs are preserved across
            // [Entity.changeDimension], so this works for both same-dim and cross-dim.
            var remountedCount = 0
            for ((passengerUUID, vehicleUUID) in ridingLinks) {
                val passenger = targetLvl.getEntity(passengerUUID) ?: continue
                val vehicle = targetLvl.getEntity(vehicleUUID) ?: continue
                if (passenger.startRiding(vehicle, true)) remountedCount++
            }

            for ((id, uuids) in seated) {
                val landed = targetShips.getById(id) as? LoadedServerShip ?: continue
                val seatRiders = uuids.mapNotNull { uuid ->
                    frozenEntities[uuid]?.takeIf { !it.isRemoved && it.level() === targetLvl } ?: targetLvl.getEntity(uuid)
                }
                BroomstickShips.seatAfterJump(targetLvl, landed, seatRiders)
            }

            // Step 3: unfreeze — restore each entity's original `noGravity` state. Look in
            // BOTH dims (not just target), because Step 1's teleportTo can silently fail or
            // partially complete and leave the entity in source — if we only checked target
            // those entities would stay floating forever, which is exactly the
            // "I can't go down" bug.
            unfreezeAll(sourceLvl, targetLvl)

            // Step 4: destination-side particle burst (now that the ship is in the dest
            // dim's loadedShips and we have a current OBB to sample from).
            if (landedShipForFx != null) emitOBBTeleportParticles(targetLvl, landedShipForFx)


            unregisterSelf(srv)
            } catch (t: Throwable) {
                // Anything between the ship-loaded gate and unfreeze (logging, particles,
                // VS2 lookups) that throws would otherwise leave riders stuck at
                // noGravity = true. Catch, force-unfreeze, log, and unregister.
                LOG.error("[EK astrolabe] post-teleport listener threw — force-unfreezing " +
                    "{} riders to avoid stranding them", riders.size, t)
                unfreezeAll(sourceLvl, targetLvl)
                unregisterSelf(srv)
            }
        }
        listenerRef.set(listener)
        dev.architectury.event.events.common.TickEvent.SERVER_POST.register(listener)

        // Source-side puff before the ship actually leaves: scatter portal particles across
        // the ship's OBB and play the enderman-teleport sound at its centre, so observers
        // on the departing side see *where* it left from. The destination half fires from
        // the afterShipTeleport listener above.
        emitOBBTeleportParticles(level, ship)

        // Teleport the ship itself (keeping its orientation).
        val newPos = Vector3d(ship.transform.positionInWorld)
            .add(delta.x, delta.y, delta.z)
        val data = vsCore.newShipTeleportData(
            newPos = newPos,
            newRot = ship.transform.shipToWorldRotation,
            newDimension = target.dimensionId,
        )
        val riderSet = riderShips.keys
        val yardEntities = groupShips.flatMap { member ->
            member.shipAABB?.let { shipyardEntityIds(level, it, riderSet) }.orEmpty().map { it to member.id }
        }
        // VS moves only the joint group of the ship it teleports; each chain-linked joint group gets the same shift.
        val extraJumps = group.roots.drop(1).mapNotNull { id ->
            val root = level.shipObjectWorld.loadedShips.getById(id) ?: return@mapNotNull null
            val rootPos = Vector3d(root.transform.positionInWorld).add(delta.x, delta.y, delta.z)
            root to vsCore.newShipTeleportData(newPos = rootPos, newRot = root.transform.shipToWorldRotation, newDimension = target.dimensionId)
        }
        val shipWorld = level.shipObjectWorld as ServerShipWorld
        DimensionJumps.jumpTogether(group.members) {
            vsCore.teleportShip(shipWorld, ship, data)
            for ((root, rootData) in extraJumps) vsCore.teleportShip(shipWorld, root, rootData)
        }
        val allShips = level.shipObjectWorld.allShips
        if (allShips.getById(shipId)?.chunkClaimDimension != target.dimensionId) {
            // VS2 only logs a move that it could not make. Nothing moved, so the riders stay too.
            LOG.warn("[EK astrolabe] VS2 did not move ship {} to {}", shipId, target.dimensionId)
            unfreezeAll(level, target)
            unregisterSelf(level.server)
            return
        }
        // The riders wait on their seat, or it would drop them at its next tick, as its ship is gone from this level.
        for (id in groupShipIds) {
            val seat = BroomstickShips.riddenSeat(id) ?: continue
            seat.holdForJump()
            heldSeats[id] = seat
        }
        val yardMoved = carryShipyardEntities(level, target, yardEntities, modelYBefore)
        // ASTRO-DEBUG: strip
        if (ConstriliarMoveLog.ENABLED) {
            LOG.info("[ASTRO-DEBUG] shipyard entities moved={} of {}", yardMoved, yardEntities.size)
        }
        // ASTRO-DEBUG: strip
        if (ConstriliarMoveLog.ENABLED) {
            val c = ship.transform.shipToWorld.transformPosition(
                Vector3d((sb.minX() + sb.maxX()) * 0.5, (sb.minY() + sb.maxY()) * 0.5, (sb.minZ() + sb.maxZ()) * 0.5),
            )
            LOG.info("[ASTRO-DEBUG] teleported shipPos={} newPos={} aabbCentre={} landing={} centreErr={}",
                ship.transform.positionInWorld, newPos, c, landing, landing.distanceTo(Vec3(c.x, c.y, c.z)))
        }
    }

    /** Sprinkle portal particles across the ship's oriented bounding box and play the
     *  enderman-teleport sound at its centre. Particle count scales with OBB volume so big
     *  ships get a proportionally meatier puff, clamped to a sane range. Particles are
     *  sampled uniformly in ship-local AABB coords then transformed through `shipToWorld`
     *  so they actually land on the *oriented* box rather than its world-axis-aligned
     *  bounding rectangle — gets you the diagonal/tilted spread for rotated ships. */
    private fun emitOBBTeleportParticles(level: ServerLevel, ship: LoadedServerShip) {
        val sb = ship.shipAABB ?: return
        val s2w = ship.transform.shipToWorld
        val rng = level.random
        val sizeX = (sb.maxX() - sb.minX()).coerceAtLeast(1)
        val sizeY = (sb.maxY() - sb.minY()).coerceAtLeast(1)
        val sizeZ = (sb.maxZ() - sb.minZ()).coerceAtLeast(1)
        val volume = sizeX.toLong() * sizeY * sizeZ
        val particleCount = (volume / OBB_VOLUME_PER_PARTICLE).toInt()
            .coerceIn(OBB_PARTICLES_MIN, OBB_PARTICLES_MAX)
        val p = Vector3d()
        repeat(particleCount) { _ ->
            val lx = sb.minX() + rng.nextDouble() * sizeX
            val ly = sb.minY() + rng.nextDouble() * sizeY
            val lz = sb.minZ() + rng.nextDouble() * sizeZ
            p.set(lx, ly, lz)
            s2w.transformPosition(p)
            // Single-particle emit with a small velocity spread so they drift a bit like
            // vanilla enderman teleport particles. Uses the mod's ender-green portal
            // recolour ([EKParticles.planarSpiral]) instead of vanilla
            // `ParticleTypes.PORTAL` for a recognisable end-themed effect.
            level.sendParticles(
                EKParticles.planarSpiral(),
                p.x, p.y, p.z,
                1, 0.3, 0.3, 0.3, 0.5,
            )
        }
        val centre = ship.transform.positionInWorld
        level.playSound(
            null,
            centre.x(), centre.y(), centre.z(),
            EKSounds.ENDER_ASTROLABE_JUMP.get(), SoundSource.BLOCKS,
            1.0f, 1.0f,
        )
    }

    internal companion object {
        private val LOG = LogUtils.getLogger()

        /** MC yaw is CW from +Z: forward = (-sin, 0, cos). A vector, not an angle, so the ship rotation needs no sign care. */
        private fun yawFacing(yaw: Float): Vector3d {
            val r = Math.toRadians(yaw.toDouble())
            return Vector3d(-Math.sin(r), 0.0, Math.cos(r))
        }

        private fun facingYaw(facing: Vector3d): Float? =
            if (facing.x * facing.x + facing.z * facing.z < FACING_MIN_SQ) null
            else Math.toDegrees(Math.atan2(-facing.x, facing.z)).toFloat()

        private const val FACING_MIN_SQ = 1.0e-6

        /** Ticks to keep the post-teleport listener before giving up on it. */
        const val LISTENER_TIMEOUT = 100

        /** Buffer (blocks) added to the ship's world AABB when scanning for entities that
         *  VS2 currently considers dragged. VS2's dragging window is
         *  [EntityDraggingInformation.TICKS_TO_DRAG_ENTITIES] = 25 ticks after the entity last
         *  stood on the ship; a fast entity (creative-flight player, etc.) can be roughly
         *  this many blocks past the hull before it loses dragged status, so 32 covers any
         *  realistic case without iterating the entire dimension. */
        const val RIDER_QUERY_INFLATE_BLOCKS = 32.0

        /** Charge: minimum window even for a degenerate / tiny ship, so the spin-up always
         *  reads as deliberate rather than instant. Bumped to 60 (3 s) so a no-ship /
         *  ground-mounted astrolabe still gets a visibly accelerating spin-up — at 20
         *  ticks the integrated spin tops out around 4.5° total and is essentially
         *  imperceptible against the centre group's resting position. */
        const val MIN_CHARGE_TICKS = 60L

        /** Charge: peak spin rate at the end of charge — 480°/s, ship-size-invariant. The
         *  rate ramps **exponentially** from [SPIN_RATE_RAD_PER_TICK_MIN] at charge start
         *  to this value at charge end (see [chargeSpinRadians]); the wind-up feels almost
         *  flat for most of the charge then accelerates sharply into the teleport, which
         *  reads as "the instrument is straining". Longer charges (bigger ships) just take
         *  longer to get there — the peak rate stays the same. */
        val SPIN_RATE_RAD_PER_TICK_MAX: Float =
            (Math.toRadians(480.0) / 20.0).toFloat()

        /** Charge: initial spin rate at the start of charge — 20°/s. Non-zero so the
         *  centre group is *visibly* moving from frame one of the charge window. With the
         *  exponential ramp the rate stays near MIN for most of the wind-up, so this
         *  baseline needs to be brisk enough that the early phase isn't visually still. */
        val SPIN_RATE_RAD_PER_TICK_MIN: Float =
            (Math.toRadians(20.0) / 20.0).toFloat()

        /** Exponent for the charge spin: `k = ln(MAX/MIN) / duration` makes
         *  `rate(t) = MIN · e^(k·t)` hit exactly MIN at t=0 and MAX at t=duration. Cached
         *  in scope of each [chargeSpinRadians] / [chargeAngleAtCompletion] call as
         *  `kPerTick = ln(ratio) / duration` so we don't recompute the ratio every frame. */
        val SPIN_RATIO: Float =
            SPIN_RATE_RAD_PER_TICK_MAX / SPIN_RATE_RAD_PER_TICK_MIN
        val SPIN_LN_RATIO: Float = Math.log(SPIN_RATIO.toDouble()).toFloat()

        /** OBB teleport-particle tuning. One particle per [OBB_VOLUME_PER_PARTICLE] block³
         *  of the ship's OBB, clamped to `[MIN, MAX]`. A 10×10×10 ship gets ~250 particles,
         *  a tiny 3×3×3 ship hits the 50 floor, a huge 30³ ship caps at 400. */
        const val OBB_VOLUME_PER_PARTICLE: Long = 4L
        const val OBB_PARTICLES_MIN: Int = 50
        const val OBB_PARTICLES_MAX: Int = 400

        /** How many open-space check attempts to spread across the charge window. The
         *  charge duration is divided into this many equal intervals; one
         *  [SafeTeleporter.findShipLanding] is fired at the start of each interval until a
         *  landing locks in. */
        const val LANDING_CHECKS_PER_CHARGE: Long = 4L

        /** Length of the fail-out phase in ticks: the ease-down ([FAIL_COAST_TICKS]), then the
         *  click-back and a short rest. */
        const val FAIL_OUT_DURATION_TICKS: Long = 30L

        /** The ease-out tune animation is 94% complete here, and the tone in `tune.ogg` starts (0.9 s). */
        private const val TUNE_PUFF_DELAY_TICKS = 18L
        private const val TUNE_PUFF_COUNT = 16
        private const val TUNE_PUFF_SPEED = 0.1

        private const val FAIL_COAST_TICKS = 20f
        private const val FAIL_CLICK_TICKS = 4f

        private const val CANCEL_COAST_TICKS = 5f
        private const val CANCEL_CLICK_TICKS = 4f
        const val CANCEL_OUT_DURATION_TICKS: Long = 9L
        /** Smallest coast angle, so a cancel early in the charge still shows the move. */
        private const val CANCEL_MIN_COAST_RAD = 0.6f
        private const val CLICK_BACK_RAD = 0.35f

        /** Safety bound on how long the post-teleport freeze loop will wait for VS2 to
         *  re-load the ship in the destination dimension. If the listener hits this and
         *  the ship still isn't `loadedShips`-resident — e.g. the destination has no
         *  chunk tickets nearby — we run the rider teleport anyway and unfreeze, so
         *  entities don't get stranded in the source dim indefinitely. */
        const val POST_TELEPORT_TIMEOUT_TICKS: Int = 200      // 10 s at 20 TPS

        /** Vanilla MC's safe coordinate ceiling. Past `±30 000 000` the chunk-generation
         *  pipeline starts throwing `RuntimeException("We are asking a region for a chunk
         *  out of bound")` from `WorldGenRegion.getChunk`, which crashes the server.
         *  [doJump] refuses any teleport whose source or destination centre falls past
         *  this bound — without the check, a single cross-dim jump with the ×8 Nether/OW
         *  scale can knock a ship past the limit, and every subsequent jump amplifies the
         *  error until the server dies trying to tick a BE at billions-coords. */
        const val MAX_WORLD_COORD: Double = 29_999_984.0

        /** Shared across every in-flight astrolabe jump. Tracks the *original*
         *  `noGravity` state for each entity currently frozen by ANY jump, plus a refcount
         *  so overlapping jumps don't stomp on each other's saved state. Without this,
         *  jump A captures `original = false`, sets noGravity = true; jump B (started
         *  before A's listener completes) reads the now-true field and captures
         *  `original = true`; A correctly restores to false, then B incorrectly restores
         *  to true — leaving the entity stuck noGravity = true. The refcount makes the
         *  restore wait until the *last* in-flight jump on that entity finishes. */
        private val pendingFreezeOriginals: java.util.concurrent.ConcurrentHashMap<java.util.UUID, FreezeRecord> =
            java.util.concurrent.ConcurrentHashMap()

        /** [pendingFreezeOriginals] entry: the value of `entity.isNoGravity` at the
         *  moment the first overlapping jump froze this entity, and how many jumps
         *  currently have it frozen. The restore happens when [refcount] hits 0. */
        private data class FreezeRecord(val original: Boolean, val refcount: Int)

        /** Record an entity as freshly frozen by some jump: if it's the first
         *  freeze in flight, capture its current `isNoGravity`; otherwise just bump the
         *  refcount and keep the previously-captured original. Returns the value that
         *  *will* be used to restore the entity (i.e. the genuine original, regardless of
         *  which jump runs first / last). */
        /** A server stop inside the jump window saved the riders with no gravity. */
        fun restoreFrozenRiders(server: net.minecraft.server.MinecraftServer) {
            for ((uuid, record) in pendingFreezeOriginals) {
                frozenEntities[uuid]?.isNoGravity = record.original
                for (level in server.allLevels) {
                    level.getEntity(uuid)?.isNoGravity = record.original
                }
            }
            pendingFreezeOriginals.clear()
            frozenEntities.clear()
        }

        /** Latest object per frozen uuid. A cross-dimension move of a mob makes a copy that level lookups may not find. */
        private val frozenEntities: java.util.concurrent.ConcurrentHashMap<java.util.UUID, net.minecraft.world.entity.Entity> =
            java.util.concurrent.ConcurrentHashMap()

        private fun releaseFreeze(uuid: java.util.UUID, fallback: net.minecraft.world.entity.Entity?) {
            val entity = frozenEntities[uuid]?.takeIf { !it.isRemoved } ?: fallback
            val restored = decrementAndMaybeRestore(uuid)
            if (restored != null) frozenEntities.remove(uuid)
            if (entity != null) {
                entity.deltaMovement = Vec3.ZERO
                if (restored != null) entity.isNoGravity = restored
            }
        }

        private fun recordOriginalAndIncrement(entity: net.minecraft.world.entity.Entity): Boolean {
            var original = false
            pendingFreezeOriginals.compute(entity.uuid) { _, prev ->
                if (prev != null) {
                    original = prev.original
                    FreezeRecord(prev.original, prev.refcount + 1)
                } else {
                    original = entity.isNoGravity
                    FreezeRecord(original, 1)
                }
            }
            return original
        }

        /** Decrement the refcount for an entity; if it hits 0, drop the entry and return
         *  the original `isNoGravity` value to apply. Returns null when there's still at
         *  least one other in-flight jump freezing this entity — the caller should leave
         *  `isNoGravity` alone in that case (the other jump's `unfreezeAll` will restore
         *  when it completes). */
        private fun decrementAndMaybeRestore(uuid: java.util.UUID): Boolean? {
            var restored: Boolean? = null
            pendingFreezeOriginals.compute(uuid) { _, prev ->
                when {
                    prev == null -> null
                    prev.refcount <= 1 -> {
                        restored = prev.original
                        null
                    }
                    else -> FreezeRecord(prev.original, prev.refcount - 1)
                }
            }
            return restored
        }

        /** Length of the tune-spin animation in game ticks. ~1.5 s at 20 TPS — quick enough to
         *  feel responsive, slow enough to read as a deliberate spin rather than a snap. */
        const val ANIMATION_DURATION_TICKS = 30L

        /** Ease-out cubic: fast start, slow settle. Matches the "instrument tuning itself"
         *  feel — the rings whip into place, then ease into rest. */
        fun easeOutCubic(t: Float): Float {
            val inv = 1f - t
            return 1f - inv * inv * inv
        }

        /** Lerp between two radian angles along the shortest arc — handles ±π wraparound so a
         *  yaw spin from 350° → 10° crosses 20°, not 340°. */
        fun lerpAngleRad(a: Float, b: Float, t: Float): Float {
            val twoPi = (2.0 * Math.PI).toFloat()
            var d = b - a
            while (d > Math.PI.toFloat()) d -= twoPi
            while (d < -Math.PI.toFloat()) d += twoPi
            return a + d * t
        }

        /** Constrain an angle (radians) to `[0, 2π)` via a positive modulo. Used to keep
         *  the cumulative roll angle bounded across repeated tunes so float precision
         *  doesn't degrade after a few minutes of cycling. */
        fun normalizeAngleRad(a: Float): Float {
            val twoPi = (2.0 * Math.PI).toFloat()
            var r = a % twoPi
            if (r < 0f) r += twoPi
            return r
        }
    }

    private fun announce(level: ServerLevel, msg: Component) {
        level.getEntitiesOfClass(Player::class.java, passengerBox)
            .forEach { it.displayClientMessage(msg, true) }
    }

    override fun saveAdditional(tag: CompoundTag) {
        super.saveAdditional(tag)
        destination?.let { tag.putString("Destination", it.toString()) }
        tag.putFloat("YawAtStart", yawAtStart)
        tag.putFloat("PitchAtStart", pitchAtStart)
        tag.putFloat("RollAtStart", rollAtStart)
        tag.putFloat("YawTarget", yawTarget)
        tag.putFloat("PitchTarget", pitchTarget)
        tag.putFloat("RollTarget", rollTarget)
        tag.putLong("AnimStartTick", animationStartTick)
        tag.putLong("ChargeStartTick", chargeStartTick)
        tag.putLong("ChargeDurationTicks", chargeDurationTicks)
        tag.putLong("NextLandingCheckTick", nextLandingCheckTick)
        acceptedLandingPos?.let {
            tag.putDouble("AcceptedLandingX", it.x)
            tag.putDouble("AcceptedLandingY", it.y)
            tag.putDouble("AcceptedLandingZ", it.z)
        }
        tag.putLong("FailOutStartTick", failOutStartTick)
        tag.putLong("FailOutDurationTicks", failOutDurationTicks)
        tag.putLong("CancelElapsedTicks", cancelElapsedTicks)
    }

    override fun load(tag: CompoundTag) {
        super.load(tag)
        destination = if (tag.contains("Destination"))
            ResourceLocation.tryParse(tag.getString("Destination")) else null
        yawAtStart = tag.getFloat("YawAtStart")
        pitchAtStart = tag.getFloat("PitchAtStart")
        rollAtStart = tag.getFloat("RollAtStart")
        yawTarget = tag.getFloat("YawTarget")
        pitchTarget = tag.getFloat("PitchTarget")
        rollTarget = tag.getFloat("RollTarget")
        animationStartTick = if (tag.contains("AnimStartTick"))
            tag.getLong("AnimStartTick") else Long.MIN_VALUE
        chargeStartTick = if (tag.contains("ChargeStartTick"))
            tag.getLong("ChargeStartTick") else -1L
        chargeDurationTicks = if (tag.contains("ChargeDurationTicks"))
            tag.getLong("ChargeDurationTicks") else 0L
        nextLandingCheckTick = if (tag.contains("NextLandingCheckTick"))
            tag.getLong("NextLandingCheckTick") else 0L
        acceptedLandingPos = if (tag.contains("AcceptedLandingX")) Vec3(
            tag.getDouble("AcceptedLandingX"),
            tag.getDouble("AcceptedLandingY"),
            tag.getDouble("AcceptedLandingZ"),
        ) else null
        val wasFailingOut = failOutStartTick != -1L
        failOutStartTick = if (tag.contains("FailOutStartTick"))
            tag.getLong("FailOutStartTick") else -1L
        // The client clock can be some ticks off the server clock, and the cancel sound starts
        // when the packet arrives. Start the client animation at that same moment.
        val clientLevel = level?.takeIf { it.isClientSide }
        if (clientLevel != null && !wasFailingOut && failOutStartTick != -1L) {
            failOutStartTick = clientLevel.gameTime
        }
        failOutDurationTicks = if (tag.contains("FailOutDurationTicks"))
            tag.getLong("FailOutDurationTicks") else 0L
        cancelElapsedTicks = if (tag.contains("CancelElapsedTicks"))
            tag.getLong("CancelElapsedTicks") else -1L
    }

    /** Sync packet — sends our full NBT (including the tune-animation fields) so the client
     *  BE renderer sees fresh targets/start-tick the moment a `cycleDestination` triggers
     *  `sendBlockUpdated`. Without this override the BE has no client sync and the renderer
     *  would only ever see the initial-load state. */
    override fun getUpdatePacket(): Packet<ClientGamePacketListener>? =
        ClientboundBlockEntityDataPacket.create(this)

    override fun getUpdateTag(): CompoundTag {
        val tag = CompoundTag()
        saveAdditional(tag)
        return tag
    }
}

private data class RiderCapture(
    val uuid: java.util.UUID,
    val worldPos: Vec3,
    val shipId: Long,
    val shipPos: Vector3d,
    val shipFacing: Vector3d,
    /** World yaw at the capture; the facing turned by the ship since then gives the ship's own turn. */
    val worldYaw: Float,
)
