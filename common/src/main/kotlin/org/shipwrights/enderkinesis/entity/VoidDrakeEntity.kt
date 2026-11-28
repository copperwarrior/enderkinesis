@file:OptIn(GameTickOnly::class)

package org.shipwrights.enderkinesis.entity

import java.util.Optional
import java.util.UUID
import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.particles.ParticleTypes
import net.minecraft.core.registries.Registries
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.network.syncher.EntityDataAccessor
import net.minecraft.network.syncher.EntityDataSerializers
import net.minecraft.network.syncher.SynchedEntityData
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvent
import net.minecraft.tags.TagKey
import net.minecraft.util.Mth
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.damagesource.DamageType
import net.minecraft.world.effect.MobEffectInstance
import net.minecraft.world.entity.AgeableMob
import net.minecraft.world.entity.AnimationState
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.TamableAnimal
import net.minecraft.world.entity.ai.attributes.AttributeSupplier
import net.minecraft.world.entity.ai.attributes.Attributes
import net.minecraft.world.entity.ai.control.BodyRotationControl
import net.minecraft.world.entity.ai.control.FlyingMoveControl
import net.minecraft.world.entity.ai.control.MoveControl
import net.minecraft.world.entity.ai.goal.FloatGoal
import net.minecraft.world.entity.ai.goal.RandomLookAroundGoal
import net.minecraft.world.entity.animal.FlyingAnimal
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockState
import org.joml.Quaternionf
import org.joml.Vector3d
import org.joml.Vector3f
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.block.GasVentBlock
import org.shipwrights.enderkinesis.client.playVoice
import org.shipwrights.enderkinesis.client.tickClientSounds
import org.shipwrights.enderkinesis.dimension.killPlaneY
import org.shipwrights.enderkinesis.registry.EKEffects
import org.shipwrights.enderkinesis.registry.EKItems
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.spell.GasField
import org.shipwrights.enderkinesis.spell.GasJetTuning
import org.shipwrights.enderkinesis.spell.GasJets
import org.shipwrights.enderkinesis.spell.GasKind
import org.shipwrights.enderkinesis.spell.JetTarget
import org.shipwrights.enderkinesis.util.blockLoaded
import org.valkyrienskies.core.api.ships.ClientShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.getLoadedShipManagingPos
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * Ygann Abyss drake. Untamed it flies, lands on ships and bites barnacle limbs; tamed with Ygann'acuul it walks, sits and
 * follows like a wolf, and a sitting drake breathes Drake Breath at a block its owner picks in command mode.
 */
class VoidDrakeEntity(type: EntityType<out VoidDrakeEntity>, level: Level) : TamableAnimal(type, level), FlyingAnimal {

    val actionState = AnimationState()
    private val groundMove: MoveControl = moveControl
    private val flyingMove = FlyingMoveControl(this, MAX_TURN, true)

    private var actionTicks = 0
    // Server: the owner's ship for patrols, looked up once a tick for all the goals that ask.
    internal var patrolShipTick = -1L
    internal var patrolShipCache: org.valkyrienskies.core.api.ships.Ship? = null
    /** Server game time of the last switch between flight and ground, for the switch hysteresis of the goals. */
    private var modeSince = 0L
    private var unsupportedTicks = 0
    internal var landedUntil = 0L
    internal var nextLandTick = 0L
    internal var nextMealTick = 0L
    private var commandUntil = 0L

    // Breath target in its own frame: a ship's shipyard, or the world when breathShip is NO_SHIP.
    private var breathShip = NO_SHIP
    private val breathLocal = Vector3d()
    private var breathTurnTicks = 0
    private var inhaleTicks = 0
    private var ventStallTicks = 0
    private var breathPos: BlockPos = BlockPos.ZERO
    private var breathFace: Direction = Direction.UP
    /** Set for a vent target: the jet ends in the vent's intake and gives it the gas. */
    private var breathTarget: JetTarget? = null
    internal val breathWorld = Vector3d()
    /** Server: the seat and breath target a rescue took the drake from. */
    internal val sitReturn = VoidDrakeSitReturn()

    internal val aim = VoidDrakeAim()
    private val aimGoal = VoidDrakeAimAngles()
    private val aimNow = VoidDrakeAimAngles()
    private val aimPrev = VoidDrakeAimAngles()
    private val mouth = Vector3d()
    private val leakDir = Vector3d()
    private val rushTurn = Quaternionf()
    private val rushScratch = Vector3f()
    // Server: the mouth's middle this tick and at the last trail drop, and the cell being filled.
    private val mouthMid = Vector3d()
    private val trailLast = Vector3d()
    private var trailStarted = false
    private val trailCell = BlockPos.MutableBlockPos()
    private var rushTicks = 0
    private val syncedAim = Vector3f()
    private val syncedBite = Vector3f()
    // Client, render thread: the bite reach of the last frame (also its warm start) and the target it reached for.
    private val biteFrame = VoidDrakeAimAngles()
    private val biteWorld = Vector3d()
    // Client: the flight turn (renderer frame after the body yaw), eased each tick; read at the partial tick.
    private val flightNow = Quaternionf()
    private val flightPrev = Quaternionf()
    private val flightGoal = Quaternionf()
    /** Client: motion a tick, eased over one update interval, so a late or early position packet makes no spike. */
    internal val clientVelocity = Vector3d()
    private val seat = Vector3f()

    // Client look: how far the jaw underside turns to the look target (0..1), and the eye offsets (px, jaw axes).
    private var underBlend = 0f
    private var underBlendO = 0f
    private val eyeX = FloatArray(EYES)
    private val eyeZ = FloatArray(EYES)
    private val eyeXO = FloatArray(EYES)
    private val eyeZO = FloatArray(EYES)
    private var eyeGoalX = 0f
    private var eyeGoalZ = 0f
    private val eyePhase = FloatArray(EYES * 2) { random.nextFloat() * Mth.TWO_PI }

    /** Client: the one-shot being shown, which outlives the synced action while it blends out. */
    var overlayAction = VoidDrakeAction.NONE
        private set
    private var overlayStartTick = 0
    private var overlayBlend = 0f
    private var overlayBlendO = 0f
    private var aimBlend = 0f
    private var aimBlendO = 0f
    private var rushBlend = 0f
    private var rushBlendO = 0f

    // Client pose blends, 0..1, and their values one tick ago for the partial tick.
    private var flyBlend = 1f
    private var flyBlendO = 1f
    private var sitBlend = 0f
    private var sitBlendO = 0f

    val action: VoidDrakeAction get() = VoidDrakeAction.of(entityData.get(DATA_ACTION).toInt())

    val commanderId: UUID? get() = entityData.get(DATA_COMMANDER).orElse(null)

    val isAiming: Boolean get() = entityData.get(DATA_AIMING)

    init {
        setFlying(true)
    }

    override fun defineSynchedData() {
        super.defineSynchedData()
        entityData.define(DATA_FLYING, true)
        entityData.define(DATA_ACTION, VoidDrakeAction.NONE.ordinal.toByte())
        entityData.define(DATA_COMMANDER, Optional.empty())
        entityData.define(DATA_AIMING, false)
        entityData.define(DATA_AIM_TARGET, Vector3f())
        entityData.define(DATA_LOOK_TARGET, NO_LOOK)
        entityData.define(DATA_BITE_AIM, false)
        entityData.define(DATA_BITE_TARGET, Vector3f())
        entityData.define(DATA_BITE_POS, BlockPos.ZERO)
        entityData.define(DATA_LOOK_UNDER, LOOK_HEAD_ON)
        entityData.define(DATA_RUSHING, false)
        entityData.define(DATA_DIVING, false)
    }

    override fun registerGoals() {
        goalSelector.addGoal(0, FloatGoal(this))
        goalSelector.addGoal(0, VoidDrakeHoldAimGoal(this))
        // Above the hold-aim goal at 0, as an equal priority cannot take its LOOK flag mid-breath.
        goalSelector.addGoal(-1, VoidDrakeRescueGoal(this))
        goalSelector.addGoal(0, VoidDrakeSitReturnGoal(this))
        goalSelector.addGoal(1, VoidDrakeSitGoal(this))
        goalSelector.addGoal(2, VoidDrakeOwnerCallGoal(this))
        goalSelector.addGoal(3, VoidDrakeTamedLandGoal(this))
        goalSelector.addGoal(4, VoidDrakeFollowOwnerGoal(this))
        goalSelector.addGoal(5, VoidDrakeTemptGoal(this))
        goalSelector.addGoal(6, VoidDrakeEatBarnacleGoal(this))
        goalSelector.addGoal(7, VoidDrakeLandOnShipGoal(this))
        goalSelector.addGoal(7, VoidDrakePatrolShipGoal(this))
        goalSelector.addGoal(8, VoidDrakeStrollGoal(this))
        goalSelector.addGoal(8, VoidDrakeFlyWanderGoal(this))
        goalSelector.addGoal(9, VoidDrakeLookGoal(this, LOOK_RANGE))
        goalSelector.addGoal(10, RandomLookAroundGoal(this))
    }

    override fun isFlying(): Boolean = entityData.get(DATA_FLYING)

    /**
     * Vanilla turns the body to the walk only when x - xo moved this tick. On a deck VS moves the client entity after its
     * tick (EntityLerper, the reason it also defers the walk animation), so that test never fires and the body stays put.
     * The walk speed is deck-relative there, so it decides instead; turns are capped for smoothness.
     */
    override fun createBodyControl(): BodyRotationControl = object : BodyRotationControl(this) {
        override fun clientTick() {
            // The bite goal turns the body with the ship and pins the head to it; the client must draw that same yaw.
            if (isBiteAiming) {
                yBodyRot = yHeadRot
                return
            }
            // Flying, vanilla's moved-this-tick test flips on lerp gaps; the body follows the lerped yaw every tick instead.
            if (walkAnimation.speed() < WALKING_SPEED && !isFlying) {
                super.clientTick()
                return
            }
            yBodyRot = Mth.approachDegrees(yBodyRot, yRot, BODY_TURN_PER_TICK)
            val max = maxHeadYRot.toFloat()
            yHeadRot = yBodyRot + Mth.clamp(Mth.wrapDegrees(yHeadRot - yBodyRot), -max, max)
        }
    }

    /** Swaps the move control and gravity; the ground navigation stays and idles while flying. */
    fun setFlying(flying: Boolean) {
        if (!level().isClientSide) {
            if (flying != isFlying) {
                modeSince = level().gameTime
                // firstTick: a drake loaded from save on the ground did not land.
                if (!flying && !firstTick) playSound(EKSounds.VOID_DRAKE_LAND.get(), 1f, 1f)
            }
            entityData.set(DATA_FLYING, flying)
        }
        navigation.stop()
        moveControl = if (flying) flyingMove else groundMove
        isNoGravity = flying
        if (flying) fallDistance = 0f
    }

    override fun isInvulnerableTo(source: DamageSource): Boolean =
        source.`is`(BARNACLE_DAMAGE) || !source.hurtsLikeDragon() || super.isInvulnerableTo(source)

    // As EnderDragon.addEffect: no status effect takes hold.
    override fun addEffect(effect: MobEffectInstance, source: Entity?): Boolean = false

    // Drake Sickness is Drake Breath's only harm (GasField.sicken); a jet still pushes the drake, which is no harm.
    override fun canBeAffected(effect: MobEffectInstance): Boolean =
        effect.effect != EKEffects.DRAKE_SICKNESS.get() && super.canBeAffected(effect)

    /** Ticks since the drake last switched between flight and ground. */
    val modeAge: Long get() = level().gameTime - modeSince

    override fun causeFallDamage(distance: Float, multiplier: Float, source: DamageSource): Boolean = false

    override fun checkFallDamage(y: Double, onGround: Boolean, state: BlockState, pos: BlockPos) = Unit

    override fun removeWhenFarAway(distance: Double): Boolean = !isTame

    override fun isFood(stack: ItemStack): Boolean = false

    override fun getBreedOffspring(level: ServerLevel, partner: AgeableMob): AgeableMob? = null

    override fun onSyncedDataUpdated(key: EntityDataAccessor<*>) {
        super.onSyncedDataUpdated(key)
        if (!level().isClientSide) return
        when (key) {
            // NONE keeps the last clip running so it can blend out; tickClientBlends stops it once its weight is 0.
            DATA_ACTION -> if (action != VoidDrakeAction.NONE) {
                overlayAction = action
                overlayStartTick = tickCount
                actionState.start(tickCount)
                biteFrame.clear()
            }
            DATA_FLYING -> setFlying(isFlying)
        }
    }

    override fun mobInteract(player: Player, hand: InteractionHand): InteractionResult {
        val stack = player.getItemInHand(hand)
        val acuul = stack.`is`(EKItems.YGANN_ACUUL.get())
        if (level().isClientSide) {
            return if ((!isTame && acuul) || isOwnedBy(player)) InteractionResult.CONSUME else InteractionResult.PASS
        }
        if (!isTame && acuul) {
            if (!player.abilities.instabuild) stack.shrink(1)
            // Wolf-like: one feed in three tames; the vanilla events show hearts or smoke.
            if (random.nextInt(TAME_ODDS) == 0) {
                tame(player)
                navigation.stop()
                playSound(EKSounds.VOID_DRAKE_WHINE.get(), 1f, voicePitch)
                level().broadcastEntityEvent(this, TAME_HEARTS)
            } else {
                level().broadcastEntityEvent(this, TAME_SMOKE)
            }
            return InteractionResult.SUCCESS
        }
        if (isTame && isOwnedBy(player)) {
            if (player.isSecondaryUseActive && isInSittingPose) {
                // Shift-use ends a breath run and arms command mode for a new target in one go.
                if (isAiming) stopBreath()
                sitReturn.clear()
                toggleCommandMode(player)
            } else {
                sitReturn.clear()
                setOrderedToSit(!isOrderedToSit)
                navigation.stop()
                if (!isOrderedToSit) endCommand(null)
            }
            return InteractionResult.SUCCESS
        }
        return super.mobInteract(player, hand)
    }

    override fun getAmbientSound(): SoundEvent = EKSounds.VOID_DRAKE_AMBIENT.get()

    override fun getHurtSound(source: DamageSource): SoundEvent = EKSounds.VOID_DRAKE_HURT.get()

    override fun getDeathSound(): SoundEvent = EKSounds.VOID_DRAKE_DEATH.get()

    override fun playStepSound(pos: BlockPos, state: BlockState) = playSound(EKSounds.VOID_DRAKE_STEP.get(), 1f, 1f)

    /** Voiced sounds go to each client's voice channel for this drake, which stops or skips them by priority. */
    override fun playSound(sound: SoundEvent, volume: Float, pitch: Float) {
        val voice = VoidDrakeVoice.of(sound)
        when {
            voice == null -> super.playSound(sound, volume, pitch)
            !level().isClientSide && !isSilent -> level().broadcastEntityEvent(this, voice.event)
        }
    }

    override fun handleEntityEvent(id: Byte) {
        val voice = VoidDrakeVoice.ofEvent(id)
        if (voice == null) super.handleEntityEvent(id) else playVoice(voice)
    }

    private fun toggleCommandMode(player: Player) {
        if (commanderId == player.uuid) {
            endCommand(player, "cancel")
            return
        }
        entityData.set(DATA_COMMANDER, Optional.of(player.uuid))
        commandUntil = level().gameTime + COMMAND_TIMEOUT_TICKS
        player.displayClientMessage(Component.translatable(COMMAND_KEY + "enter"), true)
    }

    private fun endCommand(player: Player?, reason: String? = null) {
        if (commanderId == null) return
        entityData.set(DATA_COMMANDER, Optional.empty())
        if (player != null && reason != null) player.displayClientMessage(Component.translatable(COMMAND_KEY + reason), true)
    }

    /**
     * Server: the commander right-clicked block [pos] on [face]; [pos] is in the frame of the block (shipyard on a ship).
     */
    fun commandBreath(player: Player, pos: BlockPos, face: Direction) {
        val server = level() as? ServerLevel ?: return
        sitReturn.clear()
        startBreath(server, player, pos, face)
    }

    /** Server, once the drake sits after a rescue return: breathes again at the old target if that block is still there. */
    internal fun resumeReturnBreath() {
        if (sitReturn.hasSeat) return
        val server = level() as? ServerLevel ?: return
        val pos = sitReturn.takeBreath() ?: return
        if (server.breathTargetGone(pos)) return
        startBreath(server, null, pos, sitReturn.breathFace)
    }

    private fun startBreath(server: ServerLevel, player: Player?, pos: BlockPos, face: Direction) {
        val ship = server.getLoadedShipManagingPos(pos)
        aim.mouthWorld(breathTick, x, y, z, yBodyRot, aimNow, mouth)
        val local = Vector3d(pos.x + HALF + face.stepX * HALF, pos.y + HALF + face.stepY * HALF, pos.z + HALF + face.stepZ * HALF)
        // A vent target aims into its intake, and the jet ends there.
        val state = server.getBlockState(pos)
        val vent = state.block as? GasVentBlock
        breathTarget = null
        if (vent != null && ventAimPoint(server, pos, state, vent, ship, mouth, local) != null) {
            breathTarget = ventTarget(pos, state, vent, ship?.id ?: 0L)
        }
        val world = Vector3d(local)
        ship?.transform?.shipToWorld?.transformPosition(world)
        breathShip = ship?.id ?: NO_SHIP
        breathLocal.set(local)
        breathWorld.set(world)
        breathPos = pos.immutable()
        breathFace = face
        breathTurnTicks = 0
        inhaleTicks = 0
        updateBreathWorld(server)
        entityData.set(DATA_AIMING, true)
        endCommand(player, "target")
        // Told once: the run is still accepted and waits for the vent.
        if (!ventCanTake(server)) player?.displayClientMessage(Component.translatable(COMMAND_KEY + "vent_blocked"), true)
    }

    override fun tick() {
        super.tick()
        if (level().isClientSide) {
            tickClientBlends()
            tickClientFlight()
            tickClientAim()
            tickClientLook()
            tickClientSounds()
        }
    }

    /** Server: the look goal took [target]; [under] turns the jaw underside and its real eyes to it. */
    fun startLook(target: Entity?, under: Boolean) {
        entityData.set(DATA_LOOK_TARGET, target?.id ?: NO_LOOK)
        entityData.set(DATA_LOOK_UNDER, if (under) LOOK_UNDER else LOOK_HEAD_ON)
    }

    fun stopLook() {
        entityData.set(DATA_LOOK_TARGET, NO_LOOK)
        entityData.set(DATA_LOOK_UNDER, LOOK_HEAD_ON)
    }

    /** Client: the entity the drake looks at, or null. */
    val lookTarget: Entity? get() = entityData.get(DATA_LOOK_TARGET).let { if (it == NO_LOOK) null else level().getEntity(it) }

    val looksUnder: Boolean get() = entityData.get(DATA_LOOK_UNDER) != LOOK_HEAD_ON && lookTarget != null

    // Client jaw-on roll about the head's long axis (rad): eased the short way to the goal, up to a full turn either way.
    private var underRoll = 0f
    private var underRollO = 0f
    private var underRollGoal = 0f

    /** Render thread: the roll that turns the jaw underside to the look target, in (-pi, pi]. */
    fun setUnderRollGoal(roll: Float) {
        underRollGoal = roll
    }

    fun underRollAngle(partialTick: Float): Float = Mth.lerp(partialTick, underRollO, underRoll)

    /** Render thread: where the eyes should trend, as a unit direction in the jaw underside plane (0 for none). */
    fun setEyeGoal(x: Float, z: Float) {
        eyeGoalX = x
        eyeGoalZ = z
    }

    fun underWeight(partialTick: Float): Float = Mth.lerp(partialTick, underBlendO, underBlend)

    fun eyeOffsetX(eye: Int, partialTick: Float): Float = Mth.lerp(partialTick, eyeXO[eye], eyeX[eye])

    fun eyeOffsetZ(eye: Int, partialTick: Float): Float = Mth.lerp(partialTick, eyeZO[eye], eyeZ[eye])

    // Each eye has its own rate and wander phase, so the three never move in step while they all trend to the goal.
    private fun tickClientLook() {
        underBlendO = underBlend
        val wantUnder = looksUnder && !ownsHead
        underBlend += ((if (wantUnder) 1f else 0f) - underBlend) * UNDER_EASE
        underRollO = underRoll
        if (underBlend < UNDER_REST) {
            // Faded out: start the next look from no roll, so a long look's turns do not carry over.
            underRoll = 0f
            underRollO = 0f
        } else if (wantUnder) {
            val step = Mth.wrapDegrees((underRollGoal - underRoll) * Mth.RAD_TO_DEG) * Mth.DEG_TO_RAD
            underRoll = (underRoll + step * UNDER_ROLL_EASE).coerceIn(-Mth.TWO_PI, Mth.TWO_PI)
        }
        val t = tickCount.toFloat()
        for (i in 0 until EYES) {
            eyeXO[i] = eyeX[i]
            eyeZO[i] = eyeZ[i]
            val wx = EYE_WANDER_X[i] * Mth.sin(t * EYE_FREQ_X[i] + eyePhase[i * 2])
            val wz = EYE_WANDER_Z[i] * Mth.sin(t * EYE_FREQ_Z[i] + eyePhase[i * 2 + 1])
            val goalX = Mth.clamp(eyeGoalX * EYE_LIMIT_X[i] + wx, -EYE_LIMIT_X[i], EYE_LIMIT_X[i])
            val goalZ = Mth.clamp(eyeGoalZ * EYE_LIMIT_Z[i] + wz, -EYE_LIMIT_Z[i], EYE_LIMIT_Z[i])
            eyeX[i] += (goalX - eyeX[i]) * EYE_RATES[i]
            eyeZ[i] += (goalZ - eyeZ[i]) * EYE_RATES[i]
        }
    }

    private fun tickClientBlends() {
        overlayBlendO = overlayBlend
        overlayBlend = approach(overlayBlend, action != VoidDrakeAction.NONE)
        if (overlayBlend <= 0f && action == VoidDrakeAction.NONE) {
            actionState.stop()
            overlayAction = VoidDrakeAction.NONE
        }
        aimBlendO = aimBlend
        aimBlend = approach(aimBlend, ownsHead)
        flyBlendO = flyBlend
        sitBlendO = sitBlend
        flyBlend = approach(flyBlend, isFlying)
        sitBlend = approach(sitBlend, isInSittingPose)
        rushBlendO = rushBlend
        rushBlend = approach(rushBlend, isRushing)
    }

    private fun approach(value: Float, on: Boolean): Float =
        if (on) Math.min(1f, value + BLEND_STEP) else Math.max(0f, value - BLEND_STEP)

    /** Client: ticks since [overlayAction] started. */
    val overlayTicks: Int get() = tickCount - overlayStartTick

    /** Client: weight of [overlayAction], eased in and out over the blend time. */
    fun overlayWeight(partialTick: Float): Float = smooth(Mth.lerp(partialTick, overlayBlendO, overlayBlend))

    /** Client: how fully a breath run owns the head; other looks scale by one minus this. */
    fun aimWeight(partialTick: Float): Float = smooth(Mth.lerp(partialTick, aimBlendO, aimBlend))

    private fun smooth(t: Float): Float = t * t * (3f - 2f * t)

    /** Tick within the breath clip, both sides, for the posed mouth and aim; 0 outside a breath. */
    val breathTick: Int
        get() = when {
            !level().isClientSide -> if (action == VoidDrakeAction.BREATH) actionTicks else 0
            overlayAction == VoidDrakeAction.BREATH -> tickCount - overlayStartTick
            else -> 0
        }

    fun flyWeight(partialTick: Float): Float = Mth.lerp(partialTick, flyBlendO, flyBlend)

    fun sitWeight(partialTick: Float): Float = Mth.lerp(partialTick, sitBlendO, sitBlend)

    /** Client: the fast flight loop's share of the flight pose. */
    fun rushWeight(partialTick: Float): Float = smooth(Mth.lerp(partialTick, rushBlendO, rushBlend))

    /** A rescue rush to the falling owner: the fast flight loop plays and the open mouth leaks. */
    val isRushing: Boolean get() = entityData.get(DATA_RUSHING)

    /** Server: starts or ends a rescue rush. */
    internal fun setRushing(rushing: Boolean) {
        if (rushing && !isRushing) {
            rushTicks = 0
            trailStarted = false
        }
        entityData.set(DATA_RUSHING, rushing)
        if (!rushing) entityData.set(DATA_DIVING, false)
    }

    /** The rescue chase after the react: the dive wind loops on clients until the rush ends. */
    val isDiving: Boolean get() = entityData.get(DATA_DIVING)

    /** Server: the rescue chase starts. */
    internal fun startDive() {
        entityData.set(DATA_DIVING, true)
        playSound(EKSounds.VOID_DRAKE_DIVE.get(), 1f, 1f)
    }

    /**
     * Server, each rush tick: the open mouth leaks from both corners, posed by the fast flight loop and turned along the
     * flight as the renderer turns the body.
     */
    internal fun leakRush(server: ServerLevel) {
        val v = deltaMovement
        VoidDrakeAim.flightTurn(v.x, v.y, v.z, yBodyRot, 1.0, rushTurn)
        val row = VoidDrakePoseData.cornerRow(VoidDrakePoseData.FLYING_FAST_LEAK, rushTicks++ % VoidDrakePoseData.FLYING_FAST_TICKS)
        leakCorners(server, row, rushTurn)
        trailRush(server)
    }

    /**
     * Server: the heavy breathing of the dive. Gas goes into the cells along the mouth's path since the last tick, still
     * in the world, so it streams out behind the drake. [TRAIL_MASS] a tick, in at most [TRAIL_MAX_CELLS] cells.
     */
    private fun trailRush(server: ServerLevel) {
        if (!trailStarted) {
            trailLast.set(mouthMid)
            trailStarted = true
        }
        val len = trailLast.distance(mouthMid)
        val n = Mth.clamp(Math.ceil(len / TRAIL_STEP).toInt(), 1, TRAIL_MAX_CELLS)
        for (i in 1..n) {
            val f = i.toDouble() / n
            trailCell.set(Mth.lerp(f, trailLast.x, mouthMid.x), Mth.lerp(f, trailLast.y, mouthMid.y), Mth.lerp(f, trailLast.z, mouthMid.z))
            // Return value ignored: a full cell takes less, and the rest of the breath is simply not left there.
            GasField.add(server, trailCell, TRAIL_MASS / n, GasKind.DRAKE_BREATH)
        }
        trailLast.set(mouthMid)
    }

    private fun tickClientAim() {
        aimPrev.set(aimNow)
        val bite = overlayAction
        if (isBiteAiming && bite.isBite) {
            // aimAngles reaches each frame; this only keeps the last reach, so an early end eases out from it.
            val time = (tickCount - overlayStartTick).toFloat()
            aimNow.set(biteFrame).scale(VoidDrakeAim.biteEnvelope(time, bite.snapTick).toDouble())
            aimPrev.set(aimNow)
            return
        }
        if (isAiming) {
            val t = entityData.get(DATA_AIM_TARGET)
            aim.solve(breathTick, x, y, z, yBodyRot, t.x.toDouble(), t.y.toDouble(), t.z.toDouble(), aimGoal)
        } else {
            aimGoal.clear()
        }
        aimNow.easeTo(aimGoal, AIM_EASE)
    }

    /**
     * Server: a bite puts the snout on [local], a point in the frame of [barnacle] (a shipyard point on a ship), so the
     * jaw snaps shut on the segment. It goes as an offset from the block: a float cannot hold a shipyard coordinate.
     */
    fun setBiteTarget(barnacle: BlockPos, local: Vector3d) {
        if (!isBiteAiming) entityData.set(DATA_BITE_AIM, true)
        if (entityData.get(DATA_BITE_POS) != barnacle) entityData.set(DATA_BITE_POS, barnacle)
        val ox = (local.x - barnacle.x).toFloat()
        val oy = (local.y - barnacle.y).toFloat()
        val oz = (local.z - barnacle.z).toFloat()
        if (Math.abs(syncedBite.x - ox) > BITE_RESYNC || Math.abs(syncedBite.y - oy) > BITE_RESYNC ||
            Math.abs(syncedBite.z - oz) > BITE_RESYNC
        ) {
            syncedBite.set(ox, oy, oz)
            entityData.set(DATA_BITE_TARGET, Vector3f(syncedBite))
        }
    }

    /** Client: the bite target in the world this frame, through the ship's render transform, into [out]. */
    private fun biteTargetWorld(out: Vector3d): Vector3d {
        val pos = entityData.get(DATA_BITE_POS)
        val o = entityData.get(DATA_BITE_TARGET)
        out.set(pos.x + o.x.toDouble(), pos.y + o.y.toDouble(), pos.z + o.z.toDouble())
        (level().getShipManagingPos(pos) as? ClientShip)?.renderTransform?.shipToWorld?.transformPosition(out)
        return out
    }

    /**
     * Client, each frame: the bite reach for the drawn pose. It uses the clip time, the position and the body yaw that
     * the renderer draws at [partialTick], and the segment where the ship is drawn, so the snout ends on the drawn limb.
     */
    private fun biteAimAngles(partialTick: Float, out: VoidDrakeAimAngles): Boolean {
        val bite = overlayAction
        if (!isBiteAiming || !bite.isBite) return false
        val time = tickCount - overlayStartTick + partialTick
        val px = Mth.lerp(partialTick.toDouble(), xOld, x)
        val py = Mth.lerp(partialTick.toDouble(), yOld, y)
        val pz = Mth.lerp(partialTick.toDouble(), zOld, z)
        val yaw = Mth.rotLerp(partialTick, yBodyRotO, yBodyRot)
        val t = biteTargetWorld(biteWorld)
        aim.reach(bite.leakClip, time.toDouble(), px, py, pz, yaw, t.x, t.y, t.z, biteFrame)
        out.set(biteFrame).scale(VoidDrakeAim.biteEnvelope(time, bite.snapTick).toDouble())
        return true
    }

    fun endBiteAim() {
        if (isBiteAiming) entityData.set(DATA_BITE_AIM, false)
    }

    val isBiteAiming: Boolean get() = entityData.get(DATA_BITE_AIM)

    /** A breath run or a bite aim owns the head: the look goals stop and the clip-free looks fade out. */
    val ownsHead: Boolean get() = isAiming || isBiteAiming

    /** Client: the eased aim at [partialTick], into [out]. */
    fun aimAngles(partialTick: Float, out: VoidDrakeAimAngles): VoidDrakeAimAngles {
        if (biteAimAngles(partialTick, out)) return out
        val f = partialTick.toDouble()
        out.neckYaw = aimPrev.neckYaw + (aimNow.neckYaw - aimPrev.neckYaw) * f
        out.neckPitch = aimPrev.neckPitch + (aimNow.neckPitch - aimPrev.neckPitch) * f
        out.headYaw = aimPrev.headYaw + (aimNow.headYaw - aimPrev.headYaw) * f
        out.headPitch = aimPrev.headPitch + (aimNow.headPitch - aimPrev.headPitch) * f
        return out
    }

    override fun customServerAiStep() {
        super.customServerAiStep()
        val server = level() as ServerLevel
        tickAction(server)
        tickCommand(server)
        tickBreath(server)
        keepOutOfVoid(server)
        if (!isTame && !isFlying && level().gameTime > landedUntil && action == VoidDrakeAction.NONE) takeOff()
        if (action == VoidDrakeAction.NONE && !isAiming && !isFlying && random.nextInt(IDLE_CHANCE) == 0 && navigation.isDone) {
            val idles = if (isInSittingPose) VoidDrakeAction.SITTING_IDLES else VoidDrakeAction.STANDING_IDLES
            play(idles[random.nextInt(idles.size)])
        }
    }

    /** Server: starts a one-shot clip. */
    fun play(next: VoidDrakeAction) {
        actionTicks = 0
        entityData.set(DATA_ACTION, next.ordinal.toByte())
        next.startSound()?.let { playSound(it.get(), 1f, 1f) }
    }

    val actionAge: Int get() = actionTicks

    private fun tickAction(server: ServerLevel) {
        val current = action
        if (current == VoidDrakeAction.NONE) return
        actionTicks++
        if (current != VoidDrakeAction.BREATH) leak(server, current)
        // tickBreath ends the breath, or it would start again on the next tick.
        if (current != VoidDrakeAction.BREATH && actionTicks >= current.ticks) {
            entityData.set(DATA_ACTION, VoidDrakeAction.NONE.ordinal.toByte())
        }
    }

    /** The gape leak drifts out of both mouth corners, posed by the playing clip, apart from the purposeful breath. */
    private fun leak(server: ServerLevel, current: VoidDrakeAction) {
        val row = if (current.leakClip < 0) -1 else VoidDrakePoseData.cornerRow(current.leakClip, actionTicks)
        leakCorners(server, row, null)
    }

    /** Leaks from both mouth corners of corner table [row]; [turn] is the renderer's flight turn, or null for none. */
    private fun leakCorners(server: ServerLevel, row: Int, turn: Quaternionf?) {
        if (row < 0) return
        val pivot = bbHeight * HALF
        for (side in 0 until 2) {
            val o = side * CORNER_SIDE_STRIDE
            mouth.set(VoidDrakePoseData.corner(row, o).toDouble(), VoidDrakePoseData.corner(row, o + 1).toDouble(),
                VoidDrakePoseData.corner(row, o + 2).toDouble())
            leakDir.set(VoidDrakePoseData.corner(row, o + 3).toDouble(), VoidDrakePoseData.corner(row, o + 4).toDouble(),
                VoidDrakePoseData.corner(row, o + 5).toDouble())
            if (turn == null) {
                VoidDrakeAim.modelToWorld(mouth, x, y, z, yBodyRot, mouth)
                VoidDrakeAim.modelDirToWorld(leakDir, yBodyRot, leakDir)
            } else {
                VoidDrakeAim.turnedModelToWorld(mouth, false, x, y, z, yBodyRot, turn, pivot, rushScratch, mouth)
                VoidDrakeAim.turnedModelToWorld(leakDir, true, x, y, z, yBodyRot, turn, pivot, rushScratch, leakDir)
            }
            if (side == 0) mouthMid.set(mouth) else mouthMid.add(mouth).mul(HALF)
            // Entity ids are 31-bit, so the corner bit gives each side its own jet without meeting another entity's id.
            GasJets.hold(
                server, id.toLong() or (CORNER_JET_BIT shl side), GasKind.DRAKE_BREATH, 0L, mouth.x, mouth.y, mouth.z,
                leakDir.x, leakDir.y, leakDir.z, LEAK_STRENGTH, LEAK_MASS / 2f, hand = true,
            )
        }
    }

    private fun tickCommand(server: ServerLevel) {
        val commander = commanderId ?: return
        val player = server.getPlayerByUUID(commander)
        if (player == null) {
            endCommand(null)
            return
        }
        when {
            !player.isAlive || player.level() != server -> endCommand(null)
            !isTame || !isInSittingPose || !isOwnedBy(player) -> endCommand(player, "cancel")
            server.gameTime > commandUntil -> endCommand(player, "timeout")
            player.distanceToSqr(this) > COMMAND_RANGE * COMMAND_RANGE -> endCommand(player, "cancel")
            server.gameTime % HIGHLIGHT_PERIOD == 0L && player is ServerPlayer -> {
                // Only the commander sees the waiting drake shimmer.
                aim.mouthWorld(breathTick, x, y, z, yBodyRot, aimNow, mouth)
                server.sendParticles(
                    player, ParticleTypes.REVERSE_PORTAL, false, mouth.x, mouth.y, mouth.z,
                    HIGHLIGHT_COUNT, HIGHLIGHT_SPREAD, HIGHLIGHT_SPREAD, HIGHLIGHT_SPREAD, 0.0,
                )
            }
        }
    }

    /** Repeated breaths at the target, with an inhale gap, until the owner, the pose or the target ends them. */
    private fun tickBreath(server: ServerLevel) {
        if (!isAiming) return
        if (!isTame || !isInSittingPose || !updateBreathWorld(server) || targetGone(server)) {
            stopBreath()
            return
        }
        val missingYaw = aim.solve(breathTick, x, y, z, yBodyRot, breathWorld.x, breathWorld.y, breathWorld.z, aimGoal)
        aimNow.easeTo(aimGoal, AIM_EASE)
        aim.mouthWorld(breathTick, x, y, z, yBodyRot, aimNow, mouth)
        when {
            action == VoidDrakeAction.BREATH -> if (ventStalled(server)) endExhale() else exhale(server)
            action != VoidDrakeAction.NONE -> Unit
            inhaleTicks > 0 -> inhaleTicks--
            // Turn the body first when the target is past what the neck and head reach.
            Math.abs(missingYaw) > TURN_SLACK_DEG && breathTurnTicks++ < MAX_TURN_TICKS ->
                turnBody(Mth.clamp(missingYaw.toFloat(), -BODY_TURN_DEG, BODY_TURN_DEG))
            // A vent that cannot take breath gets none: the drake sits and aims, and checks again after a short wait.
            !ventCanTake(server) -> inhaleTicks = VENT_RECHECK_TICKS
            else -> {
                breathTurnTicks = 0
                ventStallTicks = 0
                play(VoidDrakeAction.BREATH)
            }
        }
    }

    private fun exhale(server: ServerLevel) {
        jet(server)
        if (actionAge >= VoidDrakeAction.BREATH.ticks) endExhale()
    }

    private fun endExhale() {
        entityData.set(DATA_ACTION, VoidDrakeAction.NONE.ordinal.toByte())
        inhaleTicks = INHALE_TICKS
        playSound(EKSounds.VOID_DRAKE_INHALE.get(), 1f, 1f)
    }

    /** True for a target that is no vent, or a vent with room now for one tick of breath (the jet's kind and mass). */
    private fun ventCanTake(server: ServerLevel): Boolean {
        if (breathTarget == null) return true
        val state = server.getBlockState(breathPos)
        val vent = state.block as? GasVentBlock ?: return true
        return vent.intakeRoom(server, breathPos, state, GasKind.DRAKE_BREATH, GasJetTuning.MASS_PER_TICK) > 0f
    }

    /**
     * A vent paces its intake one feed at a time, so a single tick without room is normal; a breath stops early only
     * after [VENT_STALL_TICKS] such ticks in a row.
     */
    private fun ventStalled(server: ServerLevel): Boolean {
        ventStallTicks = if (ventCanTake(server)) 0 else ventStallTicks + 1
        return ventStallTicks >= VENT_STALL_TICKS
    }

    private fun jet(server: ServerLevel) {
        val dx = breathWorld.x - mouth.x
        val dy = breathWorld.y - mouth.y
        val dz = breathWorld.z - mouth.z
        val len = Math.sqrt(dx * dx + dy * dy + dz * dz)
        if (len > MIN_BREATH_LENGTH) {
            GasJets.hold(
                server, id.toLong(), GasKind.DRAKE_BREATH, 0L, mouth.x, mouth.y, mouth.z,
                dx / len, dy / len, dz / len, 1f, GasJetTuning.MASS_PER_TICK, hand = true, target = breathTarget,
            )
        }
    }

    private fun targetGone(server: ServerLevel): Boolean = server.breathTargetGone(breathPos)

    private fun ServerLevel.breathTargetGone(pos: BlockPos): Boolean = !blockLoaded(pos) || getBlockState(pos).isAir

    private fun turnBody(deg: Float) {
        // Minecraft yaw grows to the right, as the solver's missing yaw does.
        yRot += deg
        yBodyRot = yRot
        yHeadRot = yRot
    }

    private fun updateBreathWorld(server: ServerLevel): Boolean {
        breathWorld.set(breathLocal)
        if (breathShip != NO_SHIP) {
            val ship = server.shipObjectWorld.loadedShips.getById(breathShip) ?: return false
            ship.transform.shipToWorld.transformPosition(breathWorld)
        }
        if (Math.abs(syncedAim.x - breathWorld.x) > AIM_RESYNC || Math.abs(syncedAim.y - breathWorld.y) > AIM_RESYNC ||
            Math.abs(syncedAim.z - breathWorld.z) > AIM_RESYNC
        ) {
            syncedAim.set(breathWorld.x.toFloat(), breathWorld.y.toFloat(), breathWorld.z.toFloat())
            entityData.set(DATA_AIM_TARGET, Vector3f(syncedAim))
        }
        return true
    }

    /**
     * Client: eases the body toward its flight direction, yaw and pitch, from this tick's world motion (on a ship too, as
     * the position is the world one). Hovering, grounded, biting or breathing it eases back to level.
     */
    private fun tickClientFlight() {
        flightPrev.set(flightNow)
        easeClientVelocity()
        val vx = clientVelocity.x
        val vy = clientVelocity.y
        val vz = clientVelocity.z
        val speed = Math.sqrt(vx * vx + vy * vy + vz * vz)
        val f = ((speed - FLIGHT_HOVER_SPEED) / (FLIGHT_FULL_SPEED - FLIGHT_HOVER_SPEED)).coerceIn(0.0, 1.0)
        val weight = if (ownsHead) 0.0 else flyBlend * f * f * (3.0 - 2.0 * f)
        // The slerp below eases the body in and out of the rider's pitch limit at pickup and drop-off.
        val maxPitch = if (isVehicle) VoidDrakeAim.CARRY_PITCH else Math.PI / 2
        VoidDrakeAim.flightTurn(vx, vy, vz, yBodyRot, weight, flightGoal, maxPitch)
        flightNow.slerp(flightGoal, FLIGHT_EASE)
    }

    /**
     * The server sends a position every 3 ticks and the client lerps to it; a packet that comes a tick late leaves one
     * tick with no motion, then a double step. A teleport is not a motion and is left out.
     */
    private fun easeClientVelocity() {
        val dx = x - xo
        val dy = y - yo
        val dz = z - zo
        if (dx * dx + dy * dy + dz * dz > CLIENT_JUMP * CLIENT_JUMP) return
        clientVelocity.mul(1.0 - CLIENT_VELOCITY_EASE).add(dx * CLIENT_VELOCITY_EASE, dy * CLIENT_VELOCITY_EASE, dz * CLIENT_VELOCITY_EASE)
    }

    /** Client: the flight turn at [partialTick], in the renderer's frame after the body yaw, into [out]. */
    fun flightTurn(partialTick: Float, out: Quaternionf): Quaternionf = out.set(flightPrev).slerp(flightNow, partialTick)

    /** Client: the seat follows the body's flight turn about its middle, so the rider pitches with it. */
    override fun positionRider(passenger: Entity, callback: Entity.MoveFunction) {
        if (!level().isClientSide || !hasPassenger(passenger)) {
            super.positionRider(passenger, callback)
            return
        }
        val pivot = bbHeight * HALF
        seat.set(0f, (passengersRidingOffset + passenger.myRidingOffset - pivot).toFloat(), 0f)
        flightNow.transform(seat)
        val a = Math.toRadians(HALF_TURN - yBodyRot)
        val c = Math.cos(a)
        val s = Math.sin(a)
        callback.accept(passenger, x + seat.x * c + seat.z * s, y + pivot + seat.y, z - seat.x * s + seat.z * c)
    }

    /** Server: a rescue ends command mode, a breath run and a bite aim, and stands the drake up. */
    internal fun dropTasksForRescue() {
        // A rescue during a return keeps the first seat: the drake is not seated now.
        if (isOrderedToSit && isInSittingPose) sitReturn.remember(this, if (isAiming) breathPos else null, breathFace)
        endCommand(null)
        if (isAiming) stopBreath()
        endBiteAim()
        setInSittingPose(false)
    }

    private fun stopBreath() {
        entityData.set(DATA_AIMING, false)
        aimGoal.clear()
        aimNow.clear()
        if (action == VoidDrakeAction.BREATH) entityData.set(DATA_ACTION, VoidDrakeAction.NONE.ordinal.toByte())
    }

    // checkFallDamage is a no-op here, so fallDistance stays 0 and cannot show a fall.
    // Vanilla air thrust is 0.02 a tick, too weak to brake a fall before the kill plane, so the fall is cut at once.
    private fun keepOutOfVoid(server: ServerLevel) {
        val falling = !isFlying && !onGround() && deltaMovement.y < 0.0
        unsupportedTicks = if (falling) unsupportedTicks + 1 else 0
        if (unsupportedTicks >= UNSUPPORTED_TICKS && groundBelow(SUPPORT_PROBE) == null) loseSupport()
        // A rescue may dive deep after its owner, but never past the kill plane.
        val floor: Double =
            if (isRushing) killPlaneY(server.minBuildHeight) + RUSH_FLOOR_MARGIN else (server.minBuildHeight + VOID_MARGIN).toDouble()
        if (y < floor) {
            if (!isFlying) loseSupport()
            if (deltaMovement.y < 0.0) deltaMovement = deltaMovement.multiply(1.0, 0.0, 1.0)
            if (!isRushing) moveControl.setWantedPosition(x, Math.max(y + CLIMB, floor + CLIMB), z, 1.0)
        }
    }

    /** Server: a seated drake remembers its seat and breath target for the sit return; every drake flies on. */
    private fun loseSupport() {
        if (isOrderedToSit && isInSittingPose) sitReturn.remember(this, if (isAiming) breathPos else null, breathFace)
        if (isAiming) stopBreath()
        setInSittingPose(false)
        setFlying(true)
        unsupportedTicks = 0
        if (deltaMovement.y < 0.0) deltaMovement = deltaMovement.multiply(1.0, 0.0, 1.0)
    }

    internal fun takeOff() {
        setFlying(true)
        playSound(EKSounds.VOID_DRAKE_TAKEOFF.get(), 1f, 1f)
        setInSittingPose(false)
        deltaMovement = deltaMovement.add(0.0, TAKE_OFF_LIFT, 0.0)
        nextLandTick = level().gameTime + LAND_COOLDOWN_MIN + random.nextInt(LAND_COOLDOWN_SPREAD)
    }

    override fun addAdditionalSaveData(tag: CompoundTag) {
        super.addAdditionalSaveData(tag)
        tag.putBoolean(TAG_FLYING, isFlying)
    }

    override fun readAdditionalSaveData(tag: CompoundTag) {
        super.readAdditionalSaveData(tag)
        // Vanilla TamableAnimal sets the pose from the sit order here; the sit goal owns the pose and sets it when it can.
        setInSittingPose(false)
        setFlying(!tag.contains(TAG_FLYING) || tag.getBoolean(TAG_FLYING))
    }

    companion object {
        const val ID_PATH = "void_drake"
        const val WIDTH = 0.9f
        const val HEIGHT = 1.4f

        private val DATA_FLYING: EntityDataAccessor<Boolean> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.BOOLEAN)
        private val DATA_ACTION: EntityDataAccessor<Byte> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.BYTE)
        private val DATA_COMMANDER: EntityDataAccessor<Optional<UUID>> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.OPTIONAL_UUID)
        private val DATA_AIMING: EntityDataAccessor<Boolean> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.BOOLEAN)
        private val DATA_AIM_TARGET: EntityDataAccessor<Vector3f> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.VECTOR3)
        private val DATA_BITE_AIM: EntityDataAccessor<Boolean> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.BOOLEAN)
        private val DATA_BITE_TARGET: EntityDataAccessor<Vector3f> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.VECTOR3)
        private val DATA_BITE_POS: EntityDataAccessor<BlockPos> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.BLOCK_POS)

        private val DATA_LOOK_TARGET: EntityDataAccessor<Int> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.INT)
        private val DATA_LOOK_UNDER: EntityDataAccessor<Byte> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.BYTE)
        private val DATA_RUSHING: EntityDataAccessor<Boolean> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.BOOLEAN)
        private val DATA_DIVING: EntityDataAccessor<Boolean> =
            SynchedEntityData.defineId(VoidDrakeEntity::class.java, EntityDataSerializers.BOOLEAN)
        private const val LOOK_HEAD_ON: Byte = 0
        private const val LOOK_UNDER: Byte = 1
        private const val NO_LOOK = -1
        private const val UNDER_EASE = 0.12f
        private const val UNDER_ROLL_EASE = 0.2f
        private const val UNDER_REST = 1.0e-3f
        /** Walk speed (vanilla units, 4x blocks a tick) above which the body faces the walk. */
        private const val WALKING_SPEED = 0.05f
        private const val BODY_TURN_PER_TICK = 25f
        const val EYES = 3
        private val EYE_RATES = floatArrayOf(0.18f, 0.11f, 0.26f)
        private val EYE_FREQ_X = floatArrayOf(0.13f, 0.21f, 0.08f)
        private val EYE_FREQ_Z = floatArrayOf(0.17f, 0.07f, 0.23f)
        private val EYE_WANDER_X = floatArrayOf(0.15f, 0.15f, 0.12f)
        private val EYE_WANDER_Z = floatArrayOf(0.25f, 0.25f, 0.12f)
        /** Local X reach of each eye (left, right, front), px. */
        private val EYE_LIMIT_X = floatArrayOf(0.5f, 0.5f, 0.5f)
        /** Local Z reach of each eye (left, right, front), px. */
        private val EYE_LIMIT_Z = floatArrayOf(1f, 1f, 0.5f)

        private const val TAG_FLYING = "Flying"
        /** The drakes eat barnacles, so barnacle limbs do not hurt them. */
        private val BARNACLE_DAMAGE: TagKey<DamageType> = TagKey.create(Registries.DAMAGE_TYPE, EnderkinesisMod.id("barnacle_damage"))
        private const val COMMAND_KEY = "entity.enderkinesis.void_drake.command."
        private const val NO_SHIP = Long.MIN_VALUE
        private const val TAME_HEARTS: Byte = 7
        private const val TAME_SMOKE: Byte = 6
        private const val TAME_ODDS = 3
        private const val MAX_TURN = 20
        private const val LOOK_RANGE = 12f
        private const val HALF = 0.5
        private const val COMMAND_TIMEOUT_TICKS = 600L
        private const val COMMAND_RANGE = 96.0
        private const val HIGHLIGHT_PERIOD = 10L
        private const val HIGHLIGHT_COUNT = 3
        private const val HIGHLIGHT_SPREAD = 0.2
        private const val MIN_BREATH_LENGTH = 0.25
        private const val AIM_EASE = 0.25
        /** Pose cross-fades take 6 ticks (0.3 s), as no take-off, landing or sit clips exist. */
        private const val BLEND_STEP = 1f / 6f
        private const val AIM_RESYNC = 0.05f
        private const val BITE_RESYNC = 0.01f
        /** Flight turn: none below this speed (blocks a tick), full from [FLIGHT_FULL_SPEED]; eased this share a tick. */
        private const val FLIGHT_HOVER_SPEED = 0.03
        private const val FLIGHT_FULL_SPEED = 0.2
        private const val FLIGHT_EASE = 0.2f
        /** One update interval (3 ticks) of position packets. */
        private const val CLIENT_VELOCITY_EASE = 1.0 / 3.0
        /** Blocks a tick no flight reaches: a teleport. */
        private const val CLIENT_JUMP = 12.0
        private const val HALF_TURN = 180.0
        private const val TURN_SLACK_DEG = 2.0
        private const val BODY_TURN_DEG = 6f
        private const val MAX_TURN_TICKS = 40
        /** Inhale gap between breaths: 0.75 s. */
        private const val INHALE_TICKS = 15
        private const val VENT_RECHECK_TICKS = 5
        private const val VENT_STALL_TICKS = 10
        private const val LEAK_STRENGTH = 0.15f
        /** Gas a tick in the dive trail, three times the gape leak; a 400-tick dive leaves at most 60 cells' worth. */
        private const val TRAIL_MASS = GasJetTuning.MASS_PER_TICK * 0.3f
        private const val TRAIL_STEP = 1.0
        private const val TRAIL_MAX_CELLS = 6
        private const val CORNER_SIDE_STRIDE = 6
        private const val CORNER_JET_BIT = 1L shl 33
        /** A tenth of the sack's stream: a little gas while the mouth is open. */
        private const val LEAK_MASS = GasJetTuning.MASS_PER_TICK * 0.1f
        private const val IDLE_CHANCE = 400
        private const val VOID_MARGIN = 16
        private const val UNSUPPORTED_TICKS = 2
        // Over the 2.2-block touch height of the seat landings, so a drop onto a seat is not a lost support.
        private const val SUPPORT_PROBE = 3
        private const val RUSH_FLOOR_MARGIN = 8
        private const val CLIMB = 4.0
        private const val TAKE_OFF_LIFT = 0.4
        private const val LAND_COOLDOWN_MIN = 1200L
        private const val LAND_COOLDOWN_SPREAD = 2400

        fun createAttributes(): AttributeSupplier.Builder = Mob.createMobAttributes()
            .add(Attributes.MAX_HEALTH, 20.0)
            .add(Attributes.MOVEMENT_SPEED, 0.25)
            .add(Attributes.FLYING_SPEED, 0.6)
            .add(Attributes.FOLLOW_RANGE, 32.0)
    }
}
