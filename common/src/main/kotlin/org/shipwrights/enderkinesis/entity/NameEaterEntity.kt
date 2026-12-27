package org.shipwrights.enderkinesis.entity

import java.util.UUID
import kotlin.math.asin
import net.minecraft.core.BlockPos
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.network.syncher.EntityDataAccessor
import net.minecraft.network.syncher.EntityDataSerializers
import net.minecraft.network.syncher.SynchedEntityData
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundEvents
import net.minecraft.util.Mth
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.SimpleMenuProvider
import net.minecraft.world.damagesource.DamageSource
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityType
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.Mob
import net.minecraft.world.entity.PathfinderMob
import net.minecraft.world.entity.ai.attributes.AttributeSupplier
import net.minecraft.world.entity.ai.attributes.Attributes
import net.minecraft.world.entity.ai.goal.FloatGoal
import net.minecraft.world.entity.ai.goal.LookAtPlayerGoal
import net.minecraft.world.entity.ai.goal.OpenDoorGoal
import net.minecraft.world.entity.ai.goal.RandomLookAroundGoal
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.trading.Merchant
import net.minecraft.world.item.trading.MerchantOffer
import net.minecraft.world.item.trading.MerchantOffers
import net.minecraft.world.level.Level
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.blockentity.YgannBarnacleBlockEntity
import org.shipwrights.enderkinesis.body.NO_SHIP
import org.shipwrights.enderkinesis.client.NameEaterGlowTrail
import org.shipwrights.enderkinesis.dimension.YgannAbyss
import org.shipwrights.enderkinesis.util.MILLIS_PER_TICK
import org.shipwrights.enderkinesis.util.TICKS_PER_SECOND
import org.valkyrienskies.core.api.ships.Ship

/** One lives in each Name Eater Village house and chapel. Home is a ship id plus a shipyard cell: ships move. */
class NameEaterEntity(type: EntityType<out NameEaterEntity>, level: Level) : PathfinderMob(type, level), Merchant {

    /** The clip that plays over idle and walk; the server owns it, clients blend it in and out. */
    enum class Action { NONE, SPY_START, SPY_LOOK, SPY_END, EAT, NUH_UH, PRAY, PRAY_END, IDLE_TWEAK }

    var homeShipId: Long = NO_SHIP
        private set
    var homePos: BlockPos? = null
        private set

    val chainWalk = NameEaterChainWalk(this)

    /** Game time of the next chain trip; 0 until the first server tick sets it. */
    var nextTripTick = 0L
        private set

    /** Game time of the next temple visit; 0 until the first server tick sets it. */
    var nextTempleTick = 0L
        private set

    /** The name this Name Eater ate and wears, with whose it was; null when it holds none. */
    var eatenName: Component? = null
        private set
    private var victim: UUID? = null
    private var victimType = ""
    private var victimDimension = ""
    private var victimPos = BlockPos.ZERO

    // Server: game time of the next echo of an eaten player's chat; 0 until first scheduled.
    private var nextEchoTick = 0L

    // Server: ticks left in the current action, the SpyLook length of this watch, and the prey of an Eat.
    private var actionTicks = 0
    private var lookTicks = 0
    private var eatPrey: LivingEntity? = null
    private var refused: Player? = null

    // Server: trading.
    private var tradingPlayer: Player? = null
    private var offers: MerchantOffers? = null
    private var tradeXp = 0
    private var merchantLevel = 1
    private var rolledLevels = 0
    private var lastRestockTick = 0L
    private var restockDay = 0L
    private var restocksToday = 0

    // Server: this Name Eater's part in a village mourning; saved.
    internal var mourning: NameEaterMourning? = null

    // Server: every name this one has eaten, so it never eats the same name again; saved.
    private val eatenMemory = NameEaterEatenMemory()

    // Server: the goals ask for the deck several times a tick; one clip serves them all.
    private var deckMemoTick = -1
    private var deckMemo: Ship? = null

    /** Set while [NameEaterTempleGoal] runs; a temple trip is then never planned. */
    internal var templeVisiting = false

    // Client: where the action clips are, in client ticks, for the model's blend.
    private var actionEnterAge = 0f
    private var actionExitAge = Float.NEGATIVE_INFINITY
    private var actionAge = 0f
    private var lastClip = Action.SPY_END
    private var syncedAction = Action.NONE

    // Client: placed on this client's chain this tick, and the body pitch along it.
    private var clientPlaced = false
    private var chainPitch = 0f
    private var chainPitchO = 0f
    private var walkYaw = 0f

    fun setHome(shipId: Long, posInShip: BlockPos) {
        homeShipId = shipId
        homePos = posInShip.immutable()
    }

    override fun defineSynchedData() {
        super.defineSynchedData()
        entityData.define(DATA_ACTION, Action.NONE.ordinal.toByte())
        entityData.define(DATA_ON_CHAIN, false)
        entityData.define(DATA_FROM, BlockPos.ZERO)
        entityData.define(DATA_TO, BlockPos.ZERO)
        entityData.define(DATA_GRIP, 0f)
        entityData.define(DATA_EAT_TARGET, NO_ENTITY)
    }

    override fun registerGoals() {
        // Wooden doors only: iron stays a blocked node and DoorBlock.isWoodenDoor rejects it. VS2 maps ship doors.
        (navigation as? GroundPathNavigation)?.setCanOpenDoors(true)
        goalSelector.addGoal(0, FloatGoal(this))
        goalSelector.addGoal(1, OpenDoorGoal(this, true))
        goalSelector.addGoal(2, NameEaterTravelGoal(this))
        goalSelector.addGoal(2, NameEaterMournGoal(this))
        goalSelector.addGoal(3, NameEaterHuntGoal(this))
        goalSelector.addGoal(4, NameEaterTempleGoal(this))
        goalSelector.addGoal(5, NameEaterStargazeGoal(this))
        goalSelector.addGoal(6, NameEaterStrollGoal(this))
        goalSelector.addGoal(7, object : LookAtPlayerGoal(this, Player::class.java, LOOK_RANGE) {
            override fun canUse(): Boolean = !praying && super.canUse()
            override fun canContinueToUse(): Boolean = !praying && super.canContinueToUse()
        })
        goalSelector.addGoal(8, object : RandomLookAroundGoal(this) {
            override fun canUse(): Boolean = !praying && super.canUse()
            override fun canContinueToUse(): Boolean = !praying && super.canContinueToUse()
        })
    }

    val action: Action get() = ACTIONS[entityData.get(DATA_ACTION).toInt().coerceIn(0, ACTIONS.size - 1)]

    fun startStargaze(look: Int) {
        lookTicks = look
        setAction(Action.SPY_START, SPY_START_TICKS)
    }

    /** Plays the outro of a watch in progress; nothing when none runs. */
    fun endStargaze() {
        if (action == Action.SPY_START || action == Action.SPY_LOOK) setAction(Action.SPY_END, SPY_END_TICKS)
    }

    /** Starts the Eat clip on [prey]; its name moves when the clip ends. */
    internal fun startEat(prey: LivingEntity) {
        eatPrey = prey
        entityData.set(DATA_EAT_TARGET, prey.id)
        setAction(Action.EAT, EAT_TICKS)
    }

    /** PrayStart, then its end pose held for [holdTicks], then PrayEnd. */
    internal fun startPray(holdTicks: Int) = setAction(Action.PRAY, PRAY_START_TICKS + holdTicks)

    /** The hold that makes a whole prayer, start and end clips included, last [totalTicks]. */
    internal fun prayHoldFor(totalTicks: Int): Int = (totalTicks - PRAY_CLIP_TICKS).coerceAtLeast(1)

    val praying: Boolean get() = action == Action.PRAY || action == Action.PRAY_END

    // A praying Name Eater turns to nothing: head and body keep its yaw, which only a goal (mourning) or the deck sets.
    private fun holdPrayerFacing() {
        yHeadRot = yRot
        yBodyRot = yRot
        xRot = 0f
    }

    internal fun startIdleTweak() = setAction(Action.IDLE_TWEAK, IDLE_TWEAK_TICKS)

    internal fun scheduleTemple(now: Long) {
        nextTempleTick = now + TEMPLE_MIN_TICKS + random.nextInt(TEMPLE_SPREAD_TICKS)
    }

    internal fun templeDue(now: Long): Boolean = nextTempleTick != 0L && now >= nextTempleTick

    /** Standing still with no clip, chain, trade or path. */
    internal fun idle(): Boolean =
        action == Action.NONE && !chainWalk.active && tradingPlayer == null && navigation.isDone && onGround()

    private fun setAction(next: Action, ticks: Int) {
        actionTicks = ticks
        entityData.set(DATA_ACTION, next.ordinal.toByte())
    }

    private fun tickAction() {
        if (action == Action.NONE || --actionTicks > 0) return
        when (action) {
            Action.SPY_START -> setAction(Action.SPY_LOOK, lookTicks)
            Action.SPY_LOOK -> setAction(Action.SPY_END, SPY_END_TICKS)
            Action.PRAY -> setAction(Action.PRAY_END, PRAY_END_TICKS)
            Action.EAT -> {
                finishEat()
                setAction(Action.NONE, 0)
            }
            else -> setAction(Action.NONE, 0)
        }
    }

    /** Takes the prey's name when the Eat clip ends, if the prey is still near and still fair game. */
    private fun finishEat() {
        val prey = eatPrey
        eatPrey = null
        entityData.set(DATA_EAT_TARGET, NO_ENTITY)
        if (prey == null || eatenName != null || !prey.isNameEaterPrey() || prey.distanceToSqr(this) > EAT_REACH_SQR) return
        if (hasEaten(prey)) return
        val name = if (prey is ServerPlayer) {
            // Read the look before the name goes, as the display name of an eaten player is the placeholder.
            val look = prey.nameForEater()
            if (!prey.eatName(uuid, look)) return
            look
        } else {
            val taken = prey.customName ?: return
            prey.customName = null
            taken
        }
        eatenName = name
        eatenMemory.add(name.string, (prey as? ServerPlayer)?.uuid)
        victim = prey.uuid
        victimType = BuiltInRegistries.ENTITY_TYPE.getKey(prey.type).toString()
        victimDimension = prey.level().dimension().location().toString()
        victimPos = prey.blockPosition()
        customName = name
    }

    /** True when this Name Eater ate [prey]'s present name before, or ate this player before; a name given back counts too. */
    internal fun hasEaten(prey: LivingEntity): Boolean {
        val player = prey as? ServerPlayer
        val name = if (player != null) player.nameForEater().string else prey.customName?.string
        return eatenMemory.has(name, player?.uuid)
    }

    /** Gives the held name back to its owner, wherever it is; clears the name this Name Eater wears. */
    internal fun restoreEatenName() {
        val name = eatenName ?: return
        val owner = victim
        eatenName = null
        victim = null
        customName = null
        val server = (level() as? ServerLevel)?.server ?: return
        when {
            owner == null -> Unit
            // A player's eaten name is world data, not a custom name, so it never goes in the restore book.
            // Only while it is still the holder: a stale copy must not free a name another Name Eater now holds.
            victimType == PLAYER_TYPE_ID -> server.releaseEatenName(owner, uuid)
            else -> server.restoreName(owner, name)
        }
    }

    override fun onSyncedDataUpdated(key: EntityDataAccessor<*>) {
        super.onSyncedDataUpdated(key)
        if (!level().isClientSide) return
        if (key == DATA_EAT_TARGET) {
            val target = entityData.get(DATA_EAT_TARGET)
            if (target != NO_ENTITY) NameEaterGlowTrail.start(id, target, EAT_TICKS)
            return
        }
        if (key != DATA_ACTION) return
        val age = tickCount.toFloat()
        val now = action
        if (now == Action.NONE) {
            actionExitAge = age
        } else {
            if (syncedAction == Action.NONE) actionEnterAge = age
            lastClip = now
            actionAge = age
        }
        syncedAction = now
    }

    /** Client: weight of the action clip over walk and idle, eased in and out over [ACTION_FADE_TICKS]. */
    fun actionWeight(ageInTicks: Float): Float = if (action != Action.NONE) {
        ((ageInTicks - actionEnterAge) / ACTION_FADE_TICKS).coerceIn(0f, 1f)
    } else {
        (1f - (ageInTicks - actionExitAge) / ACTION_FADE_TICKS).coerceIn(0f, 1f)
    }

    /** Client: the action clip to sample; after an action its last clip holds its end frame while it fades. */
    fun actionClip(): Action = if (action == Action.NONE) lastClip else action

    fun actionMillis(ageInTicks: Float): Long = ((ageInTicks - actionAge).coerceAtLeast(0f) * MILLIS_PER_TICK).toLong()

    /** Client: body pitch along the chain in radians, positive nose up. */
    fun chainBodyPitch(partialTick: Float): Float = Mth.lerp(partialTick, chainPitchO, chainPitch)

    internal fun onChainWalkChanged() {
        if (level().isClientSide) return
        val leg = chainWalk.leg
        entityData.set(DATA_ON_CHAIN, chainWalk.phase == NameEaterChainWalk.Phase.CHAIN)
        if (leg != null) {
            entityData.set(DATA_FROM, leg.fromAnchor)
            entityData.set(DATA_TO, leg.toAnchor)
        }
        isNoGravity = chainWalk.active
        deltaMovement = Vec3.ZERO
    }

    internal fun syncGrip(grip: Float) = entityData.set(DATA_GRIP, grip)

    /** Turns body and head toward [yaw] at [TURN_PER_TICK]; on chains the position is set, so no MoveControl turns it. */
    internal fun faceYaw(yaw: Float) {
        walkYaw = Mth.approachDegrees(yRot, yaw, TURN_PER_TICK)
        yRot = walkYaw
        yBodyRot = walkYaw
        yHeadRot = walkYaw
    }

    internal fun currentShipId(): Long = deckShip()?.id ?: NO_SHIP

    /** [deckShipUnder], probed at most once per tick. */
    internal fun deckShip(): Ship? {
        if (deckMemoTick != tickCount) {
            deckMemo = deckShipUnder()
            deckMemoTick = tickCount
        }
        return deckMemo
    }

    internal fun scheduleTrip(now: Long, away: Boolean) {
        nextTripTick = now + if (away) {
            STAY_MIN_TICKS + random.nextInt(STAY_SPREAD_TICKS)
        } else {
            TRIP_MIN_TICKS + random.nextInt(TRIP_SPREAD_TICKS)
        }
    }

    override fun aiStep() {
        val level = level()
        if (level is ServerLevel) {
            // Name Eaters belong to Ygann: anywhere else they blink away.
            if (level.dimension() != YgannAbyss.LEVEL_KEY) {
                teleportFx(level)
                restoreEatenName()
                discard()
                return
            }
            if (nextTripTick == 0L) scheduleTrip(level.gameTime, away = false)
            if (nextTempleTick == 0L) scheduleTemple(level.gameTime)
            stepChainWalk(level)
            tickAction()
            if (tickCount % IDLE_ROLL_TICKS == 0) rollIdleMoment(level)
            // The head shake is a layer over the look, so it faces the refused player while it plays.
            if (action == Action.NUH_UH) refused?.let { lookControl.setLookAt(it, NUH_UH_TURN, NUH_UH_TURN) } else refused = null
            if (tickCount % HOLD_CHECK_TICKS == 0) {
                dropFreedName(level)
                tickRestock(level)
            }
            tickEcho(level)
            if (tradingPlayer?.let { !it.isAlive || it.level() !== level || it.distanceToSqr(this) > TRADE_REACH_SQR } == true) stopTrading()
        } else {
            stepClientChain()
        }
        super.aiStep()
        if (chainWalk.active || clientPlaced) faceYaw(walkYaw)
        if (praying) holdPrayerFacing()
    }

    /** Now and then says one of the eaten player's lines, corrupted, in server chat. */
    private fun tickEcho(level: ServerLevel) {
        val owner = victim ?: return
        val name = eatenName ?: return
        if (victimType != PLAYER_TYPE_ID) return
        val now = level.gameTime
        if (nextEchoTick == 0L) nextEchoTick = now + nextEchoDelay()
        if (now < nextEchoTick) return
        nextEchoTick = now + if (echoEatenLine(level, owner, name)) nextEchoDelay() else ECHO_RETRY_TICKS
    }

    /** Lets go of a held player name that was bought from another Name Eater or freed by command; gives nothing back. */
    private fun dropFreedName(level: ServerLevel) {
        val owner = victim ?: return
        if (victimType != PLAYER_TYPE_ID || EatenNameData.get(level.server).book.entry(owner)?.holder == uuid) return
        eatenName = null
        victim = null
        customName = null
    }

    private fun nextEchoDelay(): Int = ECHO_MIN_TICKS + random.nextInt(ECHO_SPREAD_TICKS)

    private fun stepChainWalk(level: ServerLevel) {
        if (!chainWalk.active) return
        if (chainWalk.serverStep(level)) return
        val onDeck = chainWalk.phase == NameEaterChainWalk.Phase.ON
        chainWalk.clear()
        if (!onDeck) teleportToSafeSurface(level)
    }

    private fun stepClientChain() {
        chainPitchO = chainPitch
        clientPlaced = entityData.get(DATA_ON_CHAIN) &&
            chainWalk.clientStep(entityData.get(DATA_FROM), entityData.get(DATA_TO), entityData.get(DATA_GRIP))
        if (clientPlaced) lerpSteps = 0
        chainPitch = if (clientPlaced) asin(chainWalk.sinPitch.coerceIn(-1.0, 1.0)).toFloat() else chainPitch * PITCH_EASE
    }

    // Walking a chain, the position comes from the chain, not from physics.
    override fun travel(movement: Vec3) {
        if (chainWalk.active || clientPlaced) {
            calculateEntityAnimation(true)
            return
        }
        super.travel(movement)
    }

    // On a slope the legs swing over the full walked distance, as the body is pitched along it.
    override fun calculateEntityAnimation(includeHeight: Boolean) =
        super.calculateEntityAnimation(includeHeight || chainWalk.active || clientPlaced)

    // The client keeps the walker on its own copy of the chain; server moves would pull it off the drawn links.
    override fun lerpTo(x: Double, y: Double, z: Double, yRot: Float, xRot: Float, steps: Int, teleport: Boolean) {
        if (clientPlaced && !teleport) return
        super.lerpTo(x, y, z, yRot, xRot, steps, teleport)
    }

    override fun updateWalkAnimation(distance: Float) {
        walkAnimation.update(minOf(distance * LIMB_SWING_PER_BLOCK, MAX_LIMB_SWING_SPEED), LIMB_SWING_SMOOTHING)
    }

    override fun removeWhenFarAway(distanceToClosestPlayer: Double): Boolean = false

    override fun isInvulnerableTo(source: DamageSource): Boolean =
        source.`is`(YgannBarnacleBlockEntity.DAMAGE_TYPE) || super.isInvulnerableTo(source)

    // Killing a Name Eater gives the eaten name back.
    override fun die(source: DamageSource) {
        val level = level()
        // super.die skips a second call; this must too, or one death calls the mourners twice.
        if (level is ServerLevel && !isRemoved && !dead) {
            stopTrading()
            restoreEatenName()
            gatherMourners(level)
        }
        super.die(source)
    }

    // Any end other than unload or a move gives the name back, so a discarded Name Eater never keeps it.
    override fun remove(reason: Entity.RemovalReason) {
        if (!level().isClientSide) {
            stopTrading()
            if (reason.shouldDestroy()) restoreEatenName()
        }
        super.remove(reason)
    }

    override fun mobInteract(player: Player, hand: InteractionHand): InteractionResult {
        if (!isAlive || tradingPlayer != null || chainWalk.active) return super.mobInteract(player, hand)
        if (level().isClientSide) return InteractionResult.SUCCESS
        if (!player.mayTradeWithNameEater()) {
            if (action == Action.NONE) {
                refused = player
                setAction(Action.NUH_UH, NUH_UH_TICKS)
            }
            return InteractionResult.CONSUME
        }
        val current = getOffers()
        if (current.isEmpty()) return InteractionResult.CONSUME
        navigation.stop()
        setTradingPlayer(player)
        openTradingScreen(player, displayName, merchantLevel)
        return InteractionResult.CONSUME
    }

    override fun setTradingPlayer(player: Player?) {
        tradingPlayer = player
    }

    /** Ends the trade and closes its screen now, as vanilla only closes an invalid menu on the next player tick. */
    private fun stopTrading() {
        val player = tradingPlayer ?: return
        setTradingPlayer(null)
        if ((player.containerMenu as? NameEaterMenu)?.eater === this) player.closeContainer()
    }

    override fun getTradingPlayer(): Player? = tradingPlayer

    /**
     * The restore offer of its own held name first, then up to [MAX_STRAY_OFFERS] player names whose holder is not
     * loaded, then a random pick of each level's pool, rolled once when the level is reached. Built on first use; no offer moves while a screen is open.
     */
    override fun getOffers(): MerchantOffers {
        val built = offers ?: MerchantOffers().also { offers = it }
        if (tradingPlayer == null) syncOffers(built, open = false)
        return built
    }

    override fun openTradingScreen(player: Player, name: Component, level: Int) {
        val id = player.openMenu(SimpleMenuProvider({ i, inventory, _ -> NameEaterMenu(i, inventory, this) }, name))
        if (!id.isPresent) return
        val list = getOffers()
        if (!list.isEmpty()) player.sendMerchantOffers(id.asInt, list, level, tradeXp, showProgressBar(), canRestock())
    }

    /** Brings the open screen up to date: freed name tags sell out, new offers append at the end. */
    internal fun refreshOpenScreen() {
        val player = tradingPlayer as? ServerPlayer ?: return
        val menu = player.containerMenu as? NameEaterMenu ?: return
        val built = offers ?: return
        if (menu.eater !== this || !syncOffers(built, open = true)) return
        player.sendMerchantOffers(menu.containerId, built, merchantLevel, tradeXp, showProgressBar(), canRestock())
        menu.refreshResult()
    }

    /**
     * Updates [built] and returns true when it changed. With no screen open, stale name tags go and name tags come
     * first. With a screen [open], the client picks offers by index, so stale tags only sell out and new offers append.
     */
    private fun syncOffers(built: MerchantOffers, open: Boolean): Boolean {
        val server = (level() as? ServerLevel)?.server ?: return false
        val table = NameEaterTrades.table ?: return false
        val book = EatenNameData.get(server).book
        val stray = book.strayNames(uuid, MAX_STRAY_OFFERS, server::isEntityLoaded)
        var changed = if (open) sellOutFreed(built, book) else built.removeIf { isStaleRestore(it, stray, book) }
        val name = eatenName
        val own = victim
        var slot = if (open) built.size else 0
        if (name != null && own != null && holdsName(own, book) && built.none { it.restoreOwner() == own }) {
            table.restoreOffer(name, own)?.let {
                built.add(slot, it)
                changed = true
            }
        }
        if (own != null && built.getOrNull(slot)?.restoreOwner() == own) slot++
        for (player in stray) {
            if (built.any { it.restoreOwner() == player }) continue
            val json = book.entry(player)?.nameJson ?: continue
            val strayName = nameFromJson(json, "eaten book entry $player") ?: continue
            table.restoreOffer(strayName, player)?.let {
                built.add(slot++, it)
                changed = true
            }
        }
        val reached = merchantLevel.coerceAtMost(table.levels.size)
        while (rolledLevels < reached) {
            for (trade in table.levels[rolledLevels].pick(random::nextInt)) {
                trade.toOffer()?.let {
                    built.add(it)
                    changed = true
                }
            }
            rolledLevels++
        }
        return changed
    }

    private fun isStaleRestore(offer: MerchantOffer, stray: List<UUID>, book: EatenNameBook): Boolean {
        if (!offer.isNameRestore()) return false
        val owner = offer.restoreOwner() ?: return true
        return when {
            offer.isOutOfStock -> true
            owner == victim -> !holdsName(owner, book)
            else -> owner !in stray
        }
    }

    // A held player name lives in the book, which changes before [dropFreedName] runs; a mob name lives only here.
    private fun holdsName(owner: UUID, book: EatenNameBook): Boolean =
        eatenName != null && (victimType != PLAYER_TYPE_ID || book.entry(owner)?.holder == uuid)

    private fun sellOutFreed(built: MerchantOffers, book: EatenNameBook): Boolean {
        var changed = false
        for (offer in built) {
            val owner = offer.restoreOwner() ?: continue
            val held = if (owner == victim) holdsName(owner, book) else book.isEaten(owner)
            if (held || offer.isOutOfStock) continue
            offer.setToOutOfStock()
            changed = true
        }
        return changed
    }

    override fun overrideOffers(offers: MerchantOffers) {
        this.offers = offers
    }

    override fun notifyTrade(offer: MerchantOffer) {
        offer.increaseUses()
        val owner = offer.restoreOwner()
        if (owner != null) {
            // A stray name frees its player; the lost holder drops it when it next loads.
            if (owner == victim) restoreEatenName() else (level() as? ServerLevel)?.server?.releaseEatenName(owner)
            return
        }
        tradeXp += offer.xp
        val table = NameEaterTrades.table ?: return
        val level = table.levelForXp(tradeXp)
        if (level <= merchantLevel) return
        merchantLevel = level
        refreshOpenScreen()
    }

    override fun notifyTradeUpdated(stack: ItemStack) = Unit

    override fun getVillagerXp(): Int = tradeXp

    // MerchantResultSlot.onTake calls this after notifyTrade added the XP; like AbstractVillager, only the client takes it.
    override fun overrideXp(xp: Int) {
        if (level().isClientSide) tradeXp = xp
    }

    override fun showProgressBar(): Boolean = true

    override fun canRestock(): Boolean = true

    // Not while a screen is open: the client keeps its own copy of the uses.
    private fun tickRestock(level: ServerLevel) {
        val day = nameEaterRestockDay(level.dayTime)
        if (day != restockDay) {
            restockDay = day
            restocksToday = 0
        }
        val built = offers ?: return
        if (tradingPlayer != null) return
        val anyUsed = built.any { !it.isNameRestore() && it.uses > 0 }
        if (!nameEaterMayRestock(level.dayTime, level.gameTime, lastRestockTick, restocksToday, anyUsed)) return
        for (offer in built) if (!offer.isNameRestore()) offer.resetUses()
        lastRestockTick = level.gameTime
        restocksToday++
    }

    override fun getNotifyTradeSound(): SoundEvent = SoundEvents.VILLAGER_YES

    override fun isClientSide(): Boolean = level().isClientSide

    override fun addAdditionalSaveData(tag: CompoundTag) {
        super.addAdditionalSaveData(tag)
        tag.putLong(TAG_NEXT_TRIP, nextTripTick)
        tag.putLong(TAG_NEXT_TEMPLE, nextTempleTick)
        mourning?.let { tag.put(TAG_MOURNING, it.save()) }
        tag.put(TAG_EATEN_MEMORY, eatenMemory.save())
        chainWalk.save(tag)
        tag.putInt(TAG_TRADE_XP, tradeXp)
        tag.putInt(TAG_MERCHANT_LEVEL, merchantLevel)
        tag.putInt(TAG_ROLLED_LEVELS, rolledLevels)
        tag.putLong(TAG_LAST_RESTOCK, lastRestockTick)
        tag.putLong(TAG_RESTOCK_DAY, restockDay)
        tag.putInt(TAG_RESTOCKS_TODAY, restocksToday)
        offers?.let { tag.put(TAG_OFFERS, it.createTag()) }
        val name = eatenName
        val owner = victim
        if (name != null && owner != null) {
            tag.putString(TAG_EATEN, Component.Serializer.toJson(name))
            tag.putUUID(TAG_VICTIM, owner)
            tag.putString(TAG_VICTIM_TYPE, victimType)
            tag.putString(TAG_VICTIM_DIM, victimDimension)
            tag.putLong(TAG_VICTIM_POS, victimPos.asLong())
        }
        val home = homePos ?: return
        tag.putLong(TAG_HOME_SHIP, homeShipId)
        tag.putLong(TAG_HOME_POS, home.asLong())
    }

    override fun readAdditionalSaveData(tag: CompoundTag) {
        super.readAdditionalSaveData(tag)
        if (tag.contains(TAG_HOME_POS)) setHome(tag.getLong(TAG_HOME_SHIP), BlockPos.of(tag.getLong(TAG_HOME_POS)))
        nextTripTick = tag.getLong(TAG_NEXT_TRIP)
        nextTempleTick = tag.getLong(TAG_NEXT_TEMPLE)
        mourning = if (tag.contains(TAG_MOURNING)) NameEaterMourning.load(tag.getCompound(TAG_MOURNING)) else null
        eatenMemory.load(tag.getCompound(TAG_EATEN_MEMORY))
        chainWalk.load(tag)
        tradeXp = tag.getInt(TAG_TRADE_XP)
        merchantLevel = tag.getInt(TAG_MERCHANT_LEVEL).coerceAtLeast(1)
        rolledLevels = tag.getInt(TAG_ROLLED_LEVELS)
        lastRestockTick = tag.getLong(TAG_LAST_RESTOCK)
        restockDay = tag.getLong(TAG_RESTOCK_DAY)
        restocksToday = tag.getInt(TAG_RESTOCKS_TODAY)
        if (tag.contains(TAG_OFFERS)) offers = MerchantOffers(tag.getCompound(TAG_OFFERS))
        val eaten = if (tag.contains(TAG_EATEN) && tag.hasUUID(TAG_VICTIM)) nameFromJson(tag.getString(TAG_EATEN), "Name Eater $uuid") else null
        if (eaten != null) {
            eatenName = eaten
            victim = tag.getUUID(TAG_VICTIM)
            victimType = tag.getString(TAG_VICTIM_TYPE)
            victimDimension = tag.getString(TAG_VICTIM_DIM)
            victimPos = BlockPos.of(tag.getLong(TAG_VICTIM_POS))
        }
    }

    companion object {
        const val ID_PATH = "name_eater"

        // The hood top is 38.5 px high. The box is narrower than the 15 px cloak: at 0.9 it snagged on 1-wide doorways.
        const val WIDTH = 0.6f
        const val HEIGHT = 2.4f

        private const val BASE_SPEED = 0.25

        /** Playback rate of the walk clip, on deck and on chains: half the authored pace. */
        const val WALK_PLAYBACK_RATE = 0.5f

        /** NameEaterAnimations.walk: 16 px legs from hip pivot to sole, swung ±45° in a 0.5 s cycle. */
        val WALK_GROUND_SPEED: Float =
            (walkFootSpeed(legPx = 16.0, swingDeg = 45.0, cycleSeconds = 0.5) * WALK_PLAYBACK_RATE).toFloat()

        // Vanilla mobs on plain ground cover about 2.16 × (attribute × modifier)² blocks per tick.
        val STROLL_SPEED: Double = Math.sqrt(WALK_GROUND_SPEED / GROUND_SPEED_FIT) / BASE_SPEED
        private const val GROUND_SPEED_FIT = 2.16
        const val LIMB_SWING_PER_BLOCK = 4f

        // Above the matched swing of 4 × WALK_GROUND_SPEED, so the clamp never slows the clip.
        private const val MAX_LIMB_SWING_SPEED = 2f
        private const val LIMB_SWING_SMOOTHING = 0.4f
        private const val LOOK_RANGE = 8f

        // Clip lengths in the file: SpyStart 1 s, SpyEnd 0.5 s, Eat 1.58 s, NuhUh 0.67 s (one shake).
        private const val SPY_START_TICKS = 20
        private const val SPY_END_TICKS = 10
        const val EAT_TICKS = 32
        private const val NUH_UH_TICKS = 14
        private const val NUH_UH_TURN = 30f

        // PrayStart 1.42 s and PrayEnd 0.54 s in the file; IdleTweaking is one 2.96 s cycle.
        private const val PRAY_START_TICKS = 28
        private const val PRAY_END_TICKS = 11
        const val PRAY_CLIP_TICKS = PRAY_START_TICKS + PRAY_END_TICKS
        private const val IDLE_TWEAK_TICKS = 59
        private const val IDLE_ROLL_TICKS = 20

        // A temple visit every 9 to 11 minutes.
        private const val TEMPLE_MIN_TICKS = 9 * 60 * 20
        private const val TEMPLE_SPREAD_TICKS = 2 * 60 * 20
        private const val ACTION_FADE_TICKS = 6f
        private const val EAT_REACH_SQR = 4.0 * 4.0
        private const val TRADE_REACH_SQR = 8.0 * 8.0
        private const val PLAYER_TYPE_ID = "minecraft:player"
        private const val HOLD_CHECK_TICKS = 20
        private const val MAX_STRAY_OFFERS = 3

        // An echo every 1 to 3 minutes; with nobody online or no line kept, look again in 5 s.
        private const val ECHO_MIN_TICKS = 60 * 20
        private const val ECHO_SPREAD_TICKS = 2 * 60 * 20
        private const val ECHO_RETRY_TICKS = 5 * 20
        private const val NO_ENTITY = -1
        private const val PITCH_EASE = 0.7f

        // A half turn in 9 ticks, on chains.
        private const val TURN_PER_TICK = 20f

        // Trips: one every 3 to 6 minutes from home; a stay of 1 to 2 minutes before the walk home.
        private const val TRIP_MIN_TICKS = 3 * 60 * 20
        private const val TRIP_SPREAD_TICKS = 3 * 60 * 20
        private const val STAY_MIN_TICKS = 60 * 20
        private const val STAY_SPREAD_TICKS = 60 * 20

        private const val TAG_HOME_SHIP = "HomeShip"
        private const val TAG_HOME_POS = "HomePos"
        private const val TAG_NEXT_TRIP = "NextTrip"
        private const val TAG_NEXT_TEMPLE = "NextTemple"
        private const val TAG_MOURNING = "Mourning"
        private const val TAG_EATEN_MEMORY = "EatenMemory"
        private const val TAG_TRADE_XP = "TradeXp"
        private const val TAG_MERCHANT_LEVEL = "MerchantLevel"
        private const val TAG_ROLLED_LEVELS = "RolledLevels"
        private const val TAG_LAST_RESTOCK = "LastRestock"
        private const val TAG_RESTOCK_DAY = "RestockDay"
        private const val TAG_RESTOCKS_TODAY = "RestocksToday"
        private const val TAG_OFFERS = "Offers"
        private const val TAG_EATEN = "EatenName"
        private const val TAG_VICTIM = "Victim"
        private const val TAG_VICTIM_TYPE = "VictimType"
        private const val TAG_VICTIM_DIM = "VictimDimension"
        private const val TAG_VICTIM_POS = "VictimPos"
        private val ACTIONS = Action.entries.toTypedArray()

        private val DATA_ACTION: EntityDataAccessor<Byte> =
            SynchedEntityData.defineId(NameEaterEntity::class.java, EntityDataSerializers.BYTE)
        private val DATA_ON_CHAIN: EntityDataAccessor<Boolean> =
            SynchedEntityData.defineId(NameEaterEntity::class.java, EntityDataSerializers.BOOLEAN)
        private val DATA_FROM: EntityDataAccessor<BlockPos> =
            SynchedEntityData.defineId(NameEaterEntity::class.java, EntityDataSerializers.BLOCK_POS)
        private val DATA_TO: EntityDataAccessor<BlockPos> =
            SynchedEntityData.defineId(NameEaterEntity::class.java, EntityDataSerializers.BLOCK_POS)
        private val DATA_GRIP: EntityDataAccessor<Float> =
            SynchedEntityData.defineId(NameEaterEntity::class.java, EntityDataSerializers.FLOAT)
        private val DATA_EAT_TARGET: EntityDataAccessor<Int> =
            SynchedEntityData.defineId(NameEaterEntity::class.java, EntityDataSerializers.INT)

        fun createAttributes(): AttributeSupplier.Builder = Mob.createMobAttributes()
            .add(Attributes.MAX_HEALTH, 30.0)
            .add(Attributes.MOVEMENT_SPEED, BASE_SPEED)
            .add(Attributes.FOLLOW_RANGE, 16.0)
    }
}

/**
 * Ground speed in blocks per tick at which a planted sole does not slide: each leg sweeps its full arc once a cycle
 * while it carries the body, so the body moves two chords of [legPx] over ±[swingDeg] per [cycleSeconds].
 */
internal fun walkFootSpeed(legPx: Double, swingDeg: Double, cycleSeconds: Double): Double {
    require(legPx > 0.0 && swingDeg > 0.0 && cycleSeconds > 0.0) { "leg, swing and cycle must be positive" }
    val chordBlocks = 2.0 * legPx * Math.sin(Math.toRadians(swingDeg)) / PIXELS_PER_BLOCK
    return 2.0 * chordBlocks / (cycleSeconds * TICKS_PER_SECOND)
}

private const val PIXELS_PER_BLOCK = 16.0
