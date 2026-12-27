package org.shipwrights.enderkinesis.client

import dev.architectury.networking.NetworkManager
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.player.LocalPlayer
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance
import net.minecraft.client.resources.sounds.SimpleSoundInstance
import net.minecraft.client.resources.sounds.SoundInstance
import net.minecraft.core.BlockPos
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundSource
import net.minecraft.util.Mth
import net.minecraft.util.RandomSource
import net.minecraft.tags.BlockTags
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.block.DoorBlock
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.BlockStateProperties
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf
import net.minecraft.world.level.chunk.LevelChunk
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.dimension.YgannMadnessDelirium
import org.shipwrights.enderkinesis.dimension.YgannMadnessEvent
import org.shipwrights.enderkinesis.registry.EKEffects
import org.shipwrights.enderkinesis.registry.EKParticles
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.spell.SpellMote
import org.joml.Vector3d
import org.joml.primitives.AABBic
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.mod.client.audio.SimpleSoundInstanceOnShip
import org.valkyrienskies.mod.common.getShipsIntersecting
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.util.IEntityDraggingInformationProvider
import java.util.function.Predicate
import kotlin.math.exp
import kotlin.math.sin

/**
 * Client half of the Ygann Madness moments: blackout, stagger, echo, song and wrong thunder.
 * Each moment starts in one `on…` function, which also plays its sound. Client thread only.
 */
object YgannMadnessMoments {

    private const val AMP_L3 = 2
    private const val AMP_L4 = 3
    private const val AMP_L5 = 4
    private const val SOUND_VOLUME = 1f

    private const val WAKE_FADE_TICKS = 10f

    // lost_time is 3 s; ambient sounds come back over its last 1.5 s.
    private const val DUCK_HOLD_TICKS = 30
    private const val DUCK_RISE_TICKS = 30f
    private const val DUCK_FLOOR = 0.05f

    private const val STAGGER_RISE_TICKS = 10f
    private const val STAGGER_FALL_TICKS = 15f

    private const val SONG_GAP_MIN_TICKS = 90 * 20
    private const val SONG_GAP_RANGE_TICKS = 150 * 20
    private const val SONG_GAP_CUT_PER_LEVEL = 0.15f
    // A song whose sound does not play (muted or missing) still pulses this long.
    private const val SONG_MIN_TICKS = 80
    private const val SONG_EASE_IN = 0.05f
    private const val SONG_EASE_OUT = 0.035f
    private const val LAUGH_AFTER_SONG_CHANCE = 0.3f
    private const val LAUGH_GAP_MIN_TICKS = 120 * 20
    private const val LAUGH_GAP_RANGE_TICKS = 180 * 20

    private const val THUNDER_GAP_MIN_TICKS = 180 * 20
    private const val THUNDER_GAP_RANGE_TICKS = 180 * 20
    private const val FLICKER_DECAY_TICKS = 2.5f
    private const val FLASH_TICKS = 45f
    // The first flicker lands in the roll peak of wrong_thunder, about 0.5 s in.
    private const val FIRST_FLICKER_TICKS = 10

    private const val DOOR_GAP_L4_TICKS = 240 * 20
    private const val DOOR_GAP_L5_TICKS = 180 * 20
    private const val DOOR_REACH = 16.0
    private const val DOOR_REACH_SQ = DOOR_REACH * DOOR_REACH
    // Ship cells per axis for a much scaled-down ship, as in CrossFrameBlocks.
    private const val MAX_SHIP_REACH = 64
    // A due moment that would overlap another waits this long and tries again.
    private const val BUSY_RETRY_TICKS = 200

    private const val ECHO_STEPS = 6
    private const val ECHO_FAR = 7.5
    private const val ECHO_NEAR = 2.5
    private const val ECHO_STEP_TICKS = 7
    private const val ECHO_SIDE = 0.2
    private const val ECHO_MOTES = 4
    private const val ECHO_MOTE_SPREAD = 0.12
    private const val ECHO_MOTE_RISE = 0.01
    private const val GROUND_UP = 1.5
    private const val GROUND_DOWN = 4.0

    private const val NEVER = Long.MIN_VALUE / 2

    private val random: RandomSource = RandomSource.create()

    private val DOOR_IN_PALETTE = Predicate<BlockState> { it.`is`(BlockTags.WOODEN_DOORS) || it.`is`(BlockTags.WOODEN_TRAPDOORS) }

    // Door scan scratch: min x y z, max x y z of the current frame box, all inclusive.
    private val doorBox = IntArray(6)
    private val doorCursor = BlockPos.MutableBlockPos()
    private val doorLocal = Vector3d()
    private val doorWorld = Vector3d()

    private var tick = 0L

    private var blackoutAt = NEVER
    private var blackoutTicks = 0
    internal var lostTime: SoundInstance? = null
        private set
    private var staggerAt = NEVER
    private var staggerTicks = 0
    private var headache: HeadacheSound? = null

    private var nextSongAt = NEVER
    private var songAt = NEVER
    private var song: SoundInstance? = null
    private var songOn = false
    private var songLevel = 0f
    private var songLevelO = 0f
    private var nextLaughAt = NEVER

    private var nextThunderAt = NEVER
    private var thunder: SoundInstance? = null
    private var nextDoorAt = NEVER
    private var door: SoundInstance? = null
    private var doorPos: BlockPos = BlockPos.ZERO
    private var flashAt = NEVER
    private val flickerTimes = FloatArray(3)
    private val flickerPeaks = FloatArray(3)

    private var echoAt = NEVER
    private var echoFrom = Vec3.ZERO
    private var echoDirX = 0.0
    private var echoDirZ = 0.0
    // The echo lives in the frame of the ship under the player, so it rides a moving deck.
    private var echoShipId: Long? = null
    private val echoScratch = Vector3d()
    private var echoStepsDone = ECHO_STEPS
    private var lastLevel: ClientLevel? = null

    fun init() {
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, YgannMadnessDelirium.BLACKOUT) { buf, ctx ->
            val gap = buf.readVarInt()
            ctx.queue { onBlackout(gap) }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, YgannMadnessDelirium.STAGGER) { buf, ctx ->
            val length = buf.readVarInt()
            ctx.queue { onStagger(length) }
        }
        NetworkManager.registerReceiver(NetworkManager.Side.S2C, YgannMadnessDelirium.ECHO) { buf, ctx ->
            val yaw = buf.readFloat()
            ctx.queue { onEcho(yaw) }
        }
        onClientLevelPostTick(::tickLevel)
    }

    /** Starts one client [event] now, through the function its schedule calls. The song ends early without the effect. */
    internal fun fire(event: YgannMadnessEvent) {
        val mc = Minecraft.getInstance()
        when (event) {
            YgannMadnessEvent.SONG -> onSong()
            YgannMadnessEvent.LAUGH -> onLaugh()
            YgannMadnessEvent.WRONG_THUNDER -> onWrongThunder()
            YgannMadnessEvent.DOOR_POUNDING -> {
                val level = mc.level ?: return
                val player = mc.player ?: return
                onDoorPounding(level, player)
            }
            else -> Unit
        }
    }

    fun onDisconnect() {
        song?.let(Minecraft.getInstance().soundManager::stop)
        song = null
        songOn = false
        songLevel = 0f
        songLevelO = 0f
        blackoutAt = NEVER
        lostTime = null
        thunder = null
        door = null
        staggerAt = NEVER
        headache?.stopNow()
        headache = null
        flashAt = NEVER
        forgetPlaces()
        lastLevel = null
        resetSchedule()
    }

    /** Door and echo positions belong to one level; a level change or a disconnect drops them. */
    private fun forgetPlaces() {
        door?.let(Minecraft.getInstance().soundManager::stop)
        door = null
        doorPos = BlockPos.ZERO
        echoFrom = Vec3.ZERO
        echoShipId = null
        echoStepsDone = ECHO_STEPS
    }

    private fun onBlackout(gapTicks: Int) {
        if (gapTicks <= 0) {
            blackoutAt = NEVER
            lostTime?.let(Minecraft.getInstance().soundManager::stop)
            lostTime = null
            reapplyAmbientVolume()
            return
        }
        blackoutAt = tick
        blackoutTicks = gapTicks
        lostTime = playMoment(EKSounds.YGANN_MADNESS_LOST_TIME.get())
    }

    private fun onStagger(lengthTicks: Int) {
        staggerAt = tick
        staggerTicks = lengthTicks
        headache?.stopNow()
        val sound = HeadacheSound()
        headache = sound
        Minecraft.getInstance().soundManager.play(sound)
    }

    private fun onEcho(yawOffset: Float) {
        val player = Minecraft.getInstance().player ?: return
        val yawRad = (player.yRot + 180f + yawOffset) * Mth.DEG_TO_RAD
        val drag = (player as IEntityDraggingInformationProvider).draggingInformation
        val ship = if (drag.isEntityBeingDraggedByAShip()) drag.lastShipStoodOn?.let(player.clientLevel::echoShip) else null
        val dir = echoScratch.set(-Mth.sin(yawRad).toDouble(), 0.0, Mth.cos(yawRad).toDouble())
        if (ship != null) {
            ship.transform.worldToShip.transformDirection(dir)
            echoFrom = ship.transform.worldToShip.transformPosition(player.x, player.y, player.z, Vector3d()).let { Vec3(it.x, it.y, it.z) }
        } else {
            echoFrom = player.position()
        }
        val length = Math.hypot(dir.x, dir.z)
        if (length < 1.0e-6) return
        echoDirX = dir.x / length
        echoDirZ = dir.z / length
        echoShipId = ship?.id
        echoAt = tick
        echoStepsDone = 0
    }

    private fun onSong() {
        songAt = tick
        songOn = true
        song = playMoment(EKSounds.YGANN_MADNESS_SONG.get())
    }

    private fun onSongEnd(amp: Int) {
        songOn = false
        if (amp >= AMP_L3 && random.nextFloat() < LAUGH_AFTER_SONG_CHANCE) onLaugh()
    }

    private fun onLaugh() {
        playMoment(EKSounds.YGANN_MADNESS_LAUGH.get())
    }

    private fun onWrongThunder() {
        flashAt = tick
        val first = FIRST_FLICKER_TICKS + random.nextInt(3)
        flickerTimes[0] = first.toFloat()
        flickerPeaks[0] = 1f
        flickerTimes[1] = first + 5f + random.nextInt(3)
        flickerPeaks[1] = 0.4f + random.nextFloat() * 0.3f
        flickerTimes[2] = first + 10f + random.nextInt(5)
        flickerPeaks[2] = 0.6f + random.nextFloat() * 0.3f
        thunder = playMoment(EKSounds.YGANN_MADNESS_WRONG_THUNDER.get())
    }

    /** A real wooden door or trapdoor near the player, in the world or on a ship, pounds as if something breaks it. */
    private fun onDoorPounding(level: ClientLevel, player: LocalPlayer) {
        val centre = player.position()
        var count = 0
        var pickedPos: BlockPos? = null
        var pickedShip: Ship? = null
        forEachDoor(level, centre.x, centre.y, centre.z, Mth.ceil(DOOR_REACH), null) { pos ->
            if (pos.distToCenterSqr(centre) <= DOOR_REACH_SQ && random.nextInt(++count) == 0) {
                pickedPos = pos.immutable()
                pickedShip = null
            }
        }
        val local = doorLocal
        val world = doorWorld
        for (ship in level.getShipsIntersecting(AABB(centre, centre).inflate(DOOR_REACH + 1.0))) {
            val transform = ship.transform
            val bounds = ship.shipAABB ?: continue
            val scale = transform.shipToWorldScaling
            val minScale = minOf(scale.x(), scale.y(), scale.z())
            if (minScale <= 0.0) continue
            val reach = Mth.ceil(DOOR_REACH / minScale).coerceAtMost(MAX_SHIP_REACH)
            transform.worldToShip.transformPosition(centre.x, centre.y, centre.z, local)
            forEachDoor(level, local.x, local.y, local.z, reach, bounds) { pos ->
                transform.shipToWorld.transformPosition(pos.x + 0.5, pos.y + 0.5, pos.z + 0.5, world)
                if (world.distanceSquared(centre.x, centre.y, centre.z) <= DOOR_REACH_SQ && random.nextInt(++count) == 0) {
                    pickedPos = pos.immutable()
                    pickedShip = ship
                }
            }
        }
        val pos = pickedPos ?: return
        val event = EKSounds.YGANN_MADNESS_DOOR_POUNDING.get()
        val sound = SoundInstance.createUnseededRandom()
        val x = pos.x + 0.5
        val y = pos.y + 0.5
        val z = pos.z + 0.5
        // VS2's ship sound moves from the shipyard pos to the world each tick, so the pounding follows the door.
        val instance = pickedShip?.let { SimpleSoundInstanceOnShip(event, SoundSource.AMBIENT, SOUND_VOLUME, 1f, sound, x, y, z, it) }
            ?: SimpleSoundInstance(event, SoundSource.AMBIENT, SOUND_VOLUME, 1f, sound, x, y, z)
        Minecraft.getInstance().soundManager.play(instance)
        door = instance
        doorPos = pos
    }

    /**
     * Calls [action] for each door cell within [reach] cells of the centre, in one frame, clipped to [bounds] when given.
     * A chunk section whose palette holds no door is skipped before any cell read.
     */
    private inline fun forEachDoor(
        level: ClientLevel, cx: Double, cy: Double, cz: Double, reach: Int, bounds: AABBic?, action: (BlockPos) -> Unit,
    ) {
        val b = doorBox
        b[0] = Mth.floor(cx) - reach
        b[1] = maxOf(Mth.floor(cy) - reach, level.minBuildHeight)
        b[2] = Mth.floor(cz) - reach
        b[3] = Mth.floor(cx) + reach
        b[4] = minOf(Mth.floor(cy) + reach, level.maxBuildHeight - 1)
        b[5] = Mth.floor(cz) + reach
        if (bounds != null) clipToShip(bounds, b)
        if (b[0] > b[3] || b[1] > b[4] || b[2] > b[5]) return
        for (sx in (b[0] shr 4)..(b[3] shr 4)) {
            for (sz in (b[2] shr 4)..(b[5] shr 4)) {
                val chunk = level.chunkSource.getChunk(sx, sz, false) ?: continue
                forEachDoorInColumn(chunk, sx, sz, b, action)
            }
        }
    }

    // The VS ship AABB max is exclusive.
    private fun clipToShip(bounds: AABBic, b: IntArray) {
        b[0] = maxOf(b[0], bounds.minX())
        b[1] = maxOf(b[1], bounds.minY())
        b[2] = maxOf(b[2], bounds.minZ())
        b[3] = minOf(b[3], bounds.maxX() - 1)
        b[4] = minOf(b[4], bounds.maxY() - 1)
        b[5] = minOf(b[5], bounds.maxZ() - 1)
    }

    private inline fun forEachDoorInColumn(chunk: LevelChunk, sx: Int, sz: Int, b: IntArray, action: (BlockPos) -> Unit) {
        for (sy in (b[1] shr 4)..(b[4] shr 4)) {
            val index = chunk.getSectionIndexFromSectionY(sy)
            if (index !in chunk.sections.indices) continue
            val section = chunk.getSection(index)
            if (section.hasOnlyAir() || !section.maybeHas(DOOR_IN_PALETTE)) continue
            forEachDoorInSection(section, sx shl 4, sy shl 4, sz shl 4, b, action)
        }
    }

    private inline fun forEachDoorInSection(
        section: LevelChunkSection, x0: Int, y0: Int, z0: Int, b: IntArray, action: (BlockPos) -> Unit,
    ) {
        for (x in maxOf(b[0], x0)..minOf(b[3], x0 + 15)) {
            for (y in maxOf(b[1], y0)..minOf(b[4], y0 + 15)) {
                for (z in maxOf(b[2], z0)..minOf(b[5], z0 + 15)) {
                    if (isPoundingDoor(section.getBlockState(x and 15, y and 15, z and 15))) action(doorCursor.set(x, y, z))
                }
            }
        }
    }

    /** A closed wooden trapdoor, or the lower half of a closed wooden door. */
    private fun isPoundingDoor(state: BlockState): Boolean =
        isClosedDoor(state) && (!state.`is`(BlockTags.WOODEN_DOORS) || state.getValue(DoorBlock.HALF) == DoubleBlockHalf.LOWER)

    private fun isClosedDoor(state: BlockState): Boolean =
        DOOR_IN_PALETTE.test(state) && state.hasProperty(BlockStateProperties.OPEN) && !state.getValue(BlockStateProperties.OPEN)

    // The pos is in the door's own frame; a client read at a shipyard pos sees the ship block.
    private fun stopDoorIfOpened(level: ClientLevel) {
        val sound = door ?: return
        val manager = Minecraft.getInstance().soundManager
        if (!manager.isActive(sound)) {
            door = null
            return
        }
        if (!isClosedDoor(level.getBlockState(doorPos))) {
            manager.stop(sound)
            door = null
        }
    }

    private fun isPlaying(sound: SoundInstance?): Boolean =
        sound != null && Minecraft.getInstance().soundManager.isActive(sound)

    private fun tickLevel(level: ClientLevel) {
        tick++
        if (level !== lastLevel) {
            lastLevel = level
            forgetPlaces()
        }
        songLevelO = songLevel
        val player = Minecraft.getInstance().player
        val amp = player?.getEffect(EKEffects.YGANN_MADNESS.get())?.amplifier
        if (player == null || amp == null || player.isSpectator) {
            resetSchedule()
            songOn = false
        } else {
            tickSchedule(amp)
            tickDoor(level, player, amp)
        }
        songLevel = if (songOn) {
            (songLevel + SONG_EASE_IN).coerceAtMost(1f)
        } else {
            (songLevel - SONG_EASE_OUT).coerceAtLeast(0f)
        }
        if (player != null) tickEcho(level, player)
        tickDuck()
        stopDoorIfOpened(level)
    }

    private fun tickSchedule(amp: Int) {
        if (nextSongAt == NEVER) nextSongAt = tick + songGap(amp)
        if (nextThunderAt == NEVER) nextThunderAt = tick + THUNDER_GAP_MIN_TICKS + random.nextInt(THUNDER_GAP_RANGE_TICKS)
        if (nextLaughAt == NEVER) nextLaughAt = tick + LAUGH_GAP_MIN_TICKS + random.nextInt(LAUGH_GAP_RANGE_TICKS)
        if (songOn) {
            val playing = song?.let(Minecraft.getInstance().soundManager::isActive) == true
            if (!playing && tick - songAt >= SONG_MIN_TICKS) onSongEnd(amp)
        } else if (amp >= 1 && tick >= nextSongAt) {
            if (isPlaying(door)) {
                nextSongAt = tick + BUSY_RETRY_TICKS
            } else {
                nextSongAt = tick + songGap(amp)
                onSong()
            }
        }
        if (amp >= AMP_L3 && tick >= nextThunderAt) {
            if (isPlaying(door)) {
                nextThunderAt = tick + BUSY_RETRY_TICKS
            } else {
                nextThunderAt = NEVER
                onWrongThunder()
            }
        }
        if (tick >= nextLaughAt) {
            nextLaughAt = NEVER
            if (amp >= AMP_L5 && !songOn) onLaugh()
        }
    }

    /** About one every 4-8 min at level 4 and 3-6 min at level 5; never over a song or the wrong thunder. */
    private fun tickDoor(level: ClientLevel, player: LocalPlayer, amp: Int) {
        if (amp < AMP_L4) {
            nextDoorAt = NEVER
            return
        }
        if (nextDoorAt == NEVER) {
            val gap = if (amp >= AMP_L5) DOOR_GAP_L5_TICKS else DOOR_GAP_L4_TICKS
            nextDoorAt = tick + gap + random.nextInt(gap)
        }
        if (tick < nextDoorAt) return
        if (songOn || isPlaying(thunder) || flash(0f) > 0f) {
            nextDoorAt = tick + BUSY_RETRY_TICKS
            return
        }
        nextDoorAt = NEVER
        onDoorPounding(level, player)
    }

    private fun resetSchedule() {
        nextSongAt = NEVER
        nextDoorAt = NEVER
        nextThunderAt = NEVER
        nextLaughAt = NEVER
    }

    /** 90-240 s at level 2; each level above cuts the random part. */
    private fun songGap(amp: Int): Int {
        val cut = 1f - SONG_GAP_CUT_PER_LEVEL * (amp.coerceIn(1, AMP_L5) - 1)
        return SONG_GAP_MIN_TICKS + (random.nextInt(SONG_GAP_RANGE_TICKS) * cut).toInt()
    }

    private fun tickEcho(level: ClientLevel, player: LocalPlayer) {
        if (echoStepsDone >= ECHO_STEPS || tick < echoAt + echoStepsDone * ECHO_STEP_TICKS) return
        val along = ECHO_FAR + (ECHO_NEAR - ECHO_FAR) * echoStepsDone / (ECHO_STEPS - 1)
        val side = if (echoStepsDone % 2 == 0) ECHO_SIDE else -ECHO_SIDE
        echoStepsDone++
        val ship = echoShipId?.let { level.echoShip(it) ?: return }
        val x = echoFrom.x + echoDirX * along - echoDirZ * side
        val z = echoFrom.z + echoDirZ * along + echoDirX * side
        val from = toWorld(ship, x, echoFrom.y + GROUND_UP, z)
        val to = toWorld(ship, x, echoFrom.y - GROUND_DOWN, z)
        // VS2 makes clip see ships too; .location is in world space.
        val hit = level.clip(ClipContext(from, to, ClipContext.Block.COLLIDER, ClipContext.Fluid.NONE, player))
        if (hit.type == HitResult.Type.MISS) return
        // A mote at a shipyard pos rides the ship: VS2 moves shipyard particles to the world.
        val ground = ship?.transform?.worldToShip?.transformPosition(hit.location.x, hit.location.y, hit.location.z, echoScratch)
            ?: echoScratch.set(hit.location.x, hit.location.y, hit.location.z)
        val mote = EKParticles.mote(SpellMote.VOID_MOTE)
        repeat(ECHO_MOTES) {
            level.addParticle(
                mote,
                ground.x + (random.nextDouble() - 0.5) * ECHO_MOTE_SPREAD, ground.y + 0.02,
                ground.z + (random.nextDouble() - 0.5) * ECHO_MOTE_SPREAD,
                0.0, ECHO_MOTE_RISE, 0.0,
            )
        }
    }

    private fun toWorld(ship: Ship?, x: Double, y: Double, z: Double): Vec3 {
        if (ship == null) return Vec3(x, y, z)
        val p = ship.transform.shipToWorld.transformPosition(x, y, z, echoScratch)
        return Vec3(p.x, p.y, p.z)
    }

    private fun age(at: Long, partialTick: Float): Float = (tick - at).toFloat() + partialTick

    /** 0..1 black over the screen after a madness teleport. */
    fun blackout(partialTick: Float): Float {
        val t = age(blackoutAt, partialTick)
        if (t < 0f) return 0f
        if (t < blackoutTicks) return 1f
        return (1f - (t - blackoutTicks) / WAKE_FADE_TICKS).coerceIn(0f, 1f)
    }

    // A playing sound reads its volume only on a category change, so the duck re-applies it each tick.
    private fun tickDuck() {
        val t = tick - blackoutAt
        if (t < 0 || t > DUCK_HOLD_TICKS + DUCK_RISE_TICKS) return
        reapplyAmbientVolume()
    }

    private fun reapplyAmbientVolume() {
        val mc = Minecraft.getInstance()
        mc.soundManager.updateSourceVolume(SoundSource.AMBIENT, mc.options.getSoundSourceVolume(SoundSource.AMBIENT))
    }

    internal fun ambientDuck(): Float {
        val t = (tick - blackoutAt).toFloat()
        if (t < 0f || t >= DUCK_HOLD_TICKS + DUCK_RISE_TICKS) return 1f
        if (t < DUCK_HOLD_TICKS) return DUCK_FLOOR
        return Mth.lerp((t - DUCK_HOLD_TICKS) / DUCK_RISE_TICKS, DUCK_FLOOR, 1f)
    }

    /** 0..1 envelope of the stagger. */
    fun stagger(partialTick: Float): Float {
        val t = age(staggerAt, partialTick)
        if (t < 0f || t >= staggerTicks) return 0f
        return minOf(t / STAGGER_RISE_TICKS, (staggerTicks - t) / STAGGER_FALL_TICKS, 1f)
    }

    /** Ticks since the stagger started, for the throb and the sway. */
    fun staggerTime(partialTick: Float): Float = age(staggerAt, partialTick)

    /** 0..1 envelope of the song. */
    fun song(partialTick: Float): Float = Mth.lerp(partialTick, songLevelO, songLevel)

    /** Ticks since the song started, for the breath of the overlay. */
    fun songTime(partialTick: Float): Float = age(songAt, partialTick)

    /** 0..1 light of the wrong thunder. */
    fun flash(partialTick: Float): Float {
        val t = age(flashAt, partialTick)
        if (t < 0f || t >= FLASH_TICKS) return 0f
        var light = 0f
        for (i in flickerTimes.indices) {
            val dt = t - flickerTimes[i]
            if (dt >= 0f) light += flickerPeaks[i] * exp(-dt / FLICKER_DECAY_TICKS)
        }
        return light.coerceAtMost(1f)
    }

    /** A slow wave in -1..1 that wavers more at higher levels. */
    fun songWave(partialTick: Float, periodTicks: Float, amp: Int): Float {
        val phase = songTime(partialTick) / periodTicks * Mth.TWO_PI
        val waver = (amp.coerceIn(1, AMP_L5) - 1) / 3f
        return (sin(phase) * (1f - 0.3f * waver) + sin(phase * 2.7f) * 0.3f * waver)
    }

    /** Volume follows the stagger blur envelope; ends with the stagger. */
    private class HeadacheSound : AbstractTickableSoundInstance(
        EKSounds.YGANN_MADNESS_HEADACHE.get(), SoundSource.AMBIENT, SoundInstance.createUnseededRandom(),
    ) {
        init {
            relative = true
            attenuation = SoundInstance.Attenuation.NONE
            volume = stagger(0f)
        }

        override fun tick() {
            volume = stagger(0f)
            if (age(staggerAt, 0f) >= staggerTicks) stopNow()
        }

        // The envelope starts at zero; vanilla drops a silent sound unless it may start silent.
        override fun canStartSilent(): Boolean = true

        fun stopNow() = stop()
    }

    private fun playMoment(event: SoundEvent): SoundInstance {
        val instance = SimpleSoundInstance(
            event.location, SoundSource.AMBIENT, SOUND_VOLUME, 1f, SoundInstance.createUnseededRandom(),
            false, 0, SoundInstance.Attenuation.NONE, 0.0, 0.0, 0.0, true,
        )
        Minecraft.getInstance().soundManager.play(instance)
        return instance
    }
}

/** Ducks every ambient sound but lost_time itself during the lost-time gap. Called from `SoundEngineYgannMadnessMixin`. */
fun duckVolume(sound: SoundInstance, volume: Float): Float {
    if (sound.source != SoundSource.AMBIENT || sound === YgannMadnessMoments.lostTime) return volume
    return volume * YgannMadnessMoments.ambientDuck()
}

private fun ClientLevel.echoShip(id: Long): Ship? = shipObjectWorld.allShips.getById(id)
