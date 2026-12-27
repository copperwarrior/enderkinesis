package org.shipwrights.enderkinesis.client.profile.bench

import it.unimi.dsi.fastutil.ints.Int2FloatOpenHashMap
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.network.protocol.game.ClientboundSetCarriedItemPacket
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.InteractionHand
import net.minecraft.world.entity.decoration.ArmorStand
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.joml.Vector3f
import org.joml.Vector3fc
import org.shipwrights.enderkinesis.block.WohlonPortalNetwork
import org.shipwrights.enderkinesis.block.WohlonRitualNetwork
import org.shipwrights.enderkinesis.blockentity.OrbOfLinkingBlockEntity
import org.shipwrights.enderkinesis.client.BlackSunVolume
import org.shipwrights.enderkinesis.client.FountainOfBlessingVolume
import org.shipwrights.enderkinesis.client.GasFieldClient
import org.shipwrights.enderkinesis.client.NameEaterGlowTrail
import org.shipwrights.enderkinesis.client.OarscribeGlyphLight
import org.shipwrights.enderkinesis.client.SselithRepertoryLighting
import org.shipwrights.enderkinesis.client.StillpointGlowVolume
import org.shipwrights.enderkinesis.client.WohlonPortalSounds
import org.shipwrights.enderkinesis.client.WillfaerFlameVolume
import org.shipwrights.enderkinesis.client.WohlonFogWisps
import org.shipwrights.enderkinesis.client.WohlonTreeGhost
import org.shipwrights.enderkinesis.client.YgannAbyssVoidOverlay
import org.shipwrights.enderkinesis.client.YgannMadnessHeadache
import org.shipwrights.enderkinesis.client.YgannWrongLightning
import org.shipwrights.enderkinesis.dimension.SselithRepertory
import org.shipwrights.enderkinesis.dimension.WohlonBiomePresence
import org.shipwrights.enderkinesis.dimension.Wohlonnogondonia
import org.shipwrights.enderkinesis.item.TomeOfSignalItem
import org.shipwrights.enderkinesis.registry.EKBlocks
import org.shipwrights.enderkinesis.registry.EKItems
import org.shipwrights.enderkinesis.ritual.RitualWeathering
import org.shipwrights.enderkinesis.spell.GasField
import org.shipwrights.enderkinesis.spell.GasKind
import org.shipwrights.enderkinesis.spell.SpellVisuals
import org.shipwrights.enderkinesis.spell.signature.FieldSignatures
import org.shipwrights.enderkinesis.spell.signature.ReferenceSignatures
import org.shipwrights.enderkinesis.sselith.SselithEclipse

// Far enough apart that a scene's volume is out of view distance (12 chunks) at the next site.
private const val SITE_SPACING = 384
// Sselith ground is void in most columns; the camera then floats at this height.
private const val SSELITH_FLOOR_Y = 96

internal fun benchScenes(): List<BenchScene> {
    var n = 0
    fun site() = BlockPos(++n * SITE_SPACING, 0, 0)
    return listOf(
        object : BenchScene("baseline", site()) {},
        TreeGhostScene("tree ghost disperse in", site(), 1.0, 5.5),
        TreeGhostScene("tree ghost settled", site(), 6.5, 9.5),
        StillpointScene(site()),
        // No check: only taking the block away hides the mist, and the block alone changes the image.
        FountainScene(site()),
        IncantationScene("abyss depth volume", site(), { EKItems.INCANTATION_OF_THE_ABYSS.get() }, wall = true),
        IncantationScene("incantation cone", site(), { EKItems.INCANTATION_OF_WINDS.get() }, wall = false),
        IncantationScene("river column", site(), { EKItems.INCANTATION_OF_THE_RIVER.get() }, wall = true),
        WeatheringScene(site()),
        BlackSunScene(site()),
        SpellCloakScene(site()),
        WillfaerScene(site()),
        OarscribeScene(site()),
        OrbLinkScene(site()),
        HeartPortalFogScene(site()),
        GasScene(site()),
        NameEaterScene(site()),
        // A staff ghost needs a rite pedestal whose staff data is private synced entity data, set only by the rite.
        object : BenchScene("staff ghost", site()) { override val skipped = true },
        FogWispScene(BlockPos(600, 0, 600)),
        SselithScene("sselith void fog", BlockPos(3000, 0, 3000)),
        EclipseGlowScene(BlockPos(3400, 0, 3000)),
        // Last, so the sites of the scenes before it do not move. The front is still growing over the whole window.
        WeatheringScene(site(), "weathering fog growing", from = 3.0, to = 6.0),
        // Appended after it for the same reason.
        FountainBurstScene(site()),
        overlayScene("ygann madness L1", site(), madness(amp = 0)),
        overlayScene("ygann madness L3", site(), madness(amp = 2)),
        overlayScene("ygann madness L5", site(), madness(amp = 4)),
        overlayScene("ygann madness L5 song", site(), madness(amp = 4, song = 1f)),
        overlayScene("ygann abyss fall 0.5", site(), abyssFall(0.5)),
        overlayScene("ygann abyss fall 1.0", site(), abyssFall(1.0)),
        // Full stagger at a throb peak: sin(ticks / 16 * PI) = 1 at 8 ticks.
        PinScene(
            "ygann madness headache", site(),
            { YgannMadnessHeadache.benchPin = HEADACHE_PEAK },
            { YgannMadnessHeadache.benchPin = null },
        ),
        // YgannMadnessMoments.flash clamps the summed flickers at 1.
        PinScene("ygann wrong lightning", site(), { YgannWrongLightning.benchFlash = 1f }, { YgannWrongLightning.benchFlash = null }),
    )
}

// Fixed seed (the overlay rolls one in 0..100) and session clock, so each run draws the same overlay.
private const val OVERLAY_SEED_X = 37f
private const val OVERLAY_SEED_Y = 61f
private const val OVERLAY_SESSION_S = 30f
private val HEADACHE_PEAK = YgannMadnessHeadache.BenchPin(stagger = 1f, ticks = 8f)

// songWave 1 is the top of the hue swing.
private fun madness(amp: Int, song: Float = 0f) =
    YgannAbyssVoidOverlay.BenchPin(amp, 0.0, song, 1f, OVERLAY_SEED_X, OVERLAY_SEED_Y, OVERLAY_SESSION_S)

private fun abyssFall(progress: Double) =
    YgannAbyssVoidOverlay.BenchPin(null, progress, 0f, 0f, OVERLAY_SEED_X, OVERLAY_SEED_Y, OVERLAY_SESSION_S)

private fun overlayScene(name: String, site: BlockPos, pin: YgannAbyssVoidOverlay.BenchPin) =
    PinScene(name, site, { YgannAbyssVoidOverlay.benchPin = pin }, { YgannAbyssVoidOverlay.benchPin = null })

/** A screen pass driven by a bench pin in place of its real effect, so no random moment timing reaches the image. */
private class PinScene(name: String, site: BlockPos, private val pin: () -> Unit, private val unpin: () -> Unit) : BenchScene(name, site) {
    override val checkable = true

    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        if (!hidden) pin()
    }

    override fun hide(mc: Minecraft) {
        super.hide(mc)
        unpin()
    }

    override fun show(mc: Minecraft) {
        super.show(mc)
        pin()
    }

    override fun tearDown(mc: Minecraft) = unpin()
}

private fun ServerLevel.place(pos: BlockPos, block: Block) = setBlock(pos, block.defaultBlockState(), Block.UPDATE_ALL)

/**
 * Hidden, the lantern stays and only its queued flame is dropped (WillfaerFlameVolume.rewind after the block entities
 * render), so the check sees the flame alone. The flame is small, so the check reads only its screen box.
 */
private class WillfaerScene(site: BlockPos) : BenchScene("willfaer flame", site) {
    override val checkable = true

    override fun setUp(level: ServerLevel, player: ServerPlayer) {
        level.place(at(0, 0, AHEAD), EKBlocks.WILLFAER_LANTERN.get())
    }

    override fun afterBlockEntities(mc: Minecraft) {
        // The bench lantern is the only flame in view; mark 0 drops this frame's queue.
        if (hidden) WillfaerFlameVolume.rewind(0)
    }

    // WillfaerFlameBlockRenderer: a standing lantern's flame sits about 0.2-0.6 above the block floor, radius 5.5/16.
    override fun checkBox(): AABB {
        val p = at(0, 0, AHEAD)
        return AABB(p.x + 0.1, p.y.toDouble(), p.z + 0.1, p.x + 0.9, p.y + 1.0, p.z + 0.9)
    }

    private companion object {
        const val AHEAD = 6
    }
}

/**
 * The widest plume: full charge and burst, queued each frame with no fountain block, so the plume top (the baked
 * noise at its largest) fills the shot. The camera looks up so the mist top is in frame.
 */
private class FountainBurstScene(site: BlockPos) : BenchScene("fountain burst", site) {
    override val pitch = -10f
    override val checkable = true

    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        if (hidden) return
        val spring = at(0, 0, AHEAD)
        // FountainOfBlessingBlockEntity's rise advance at full charge, from game time, so the plume moves as in game.
        val rise = (level.gameTime * RISE_PER_TICK + mc.frameTime * RISE_PER_TICK) % RISE_WRAP
        FountainOfBlessingVolume.queue(spring.x + 0.5, spring.y.toDouble(), spring.z + 0.5, SURFACE, 1f, 1f, rise)
    }

    private companion object {
        const val AHEAD = 10
        // A fountain with no water over it: the surface is one block over the spring.
        const val SURFACE = 1f
        // RISE_PER_TICK 0.13 + RISE_CHARGE_PER_TICK 0.05 at charge 1, wrapped at 4096.
        const val RISE_PER_TICK = 0.18f
        const val RISE_WRAP = 4096f
    }
}

private class FountainScene(site: BlockPos) : BenchScene("fountain volume", site) {
    override val pitch = 10f
    override fun setUp(level: ServerLevel, player: ServerPlayer) {
        level.place(at(0, 0, 8), EKBlocks.FOUNTAIN_OF_BLESSING.get())
    }
}

/** Ghost ages run on wall-clock time from the packet, so each phase is a window of seconds after the setup. */
private class TreeGhostScene(name: String, site: BlockPos, private val from: Double, private val to: Double) : BenchScene(name, site) {
    override val pitch = -12f
    private val trunks = longArrayOf(0L)
    private val progress = FloatArray(3)

    override fun setUp(level: ServerLevel, player: ServerPlayer) {
        val candle = at(0, 0, 26)
        val tree = benchTree()
        // The ghost is keyed by the portal, two blocks over the candle, as the ritual sends it.
        WohlonRitualNetwork.sendGhost(level, candle.above(2), candle, tree.segments, tree.tips)
    }

    // The ghost fades out when its tree stops syncing, and there is no growing tree here.
    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        trunks[0] = at(0, 2, 26).asLong()
        WohlonTreeGhost.onProgress(trunks, progress)
    }

    override fun ready(mc: Minecraft, seconds: Double) = seconds >= from
    override fun done(seconds: Double) = seconds >= to
}

private class StillpointScene(site: BlockPos) : BenchScene("stillpoint glow", site) {
    override val pitch = -8f
    override val checkable = true
    private var centre: Vec3? = null
    private var queued = false

    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        if (hidden) return
        val c = centre ?: Vec3.atCenterOf(at(0, 6, 24)).also { centre = it }
        // Matches FieldSignatureVisuals' halo at power 0, fully faded in, eye outside.
        queued = StillpointGlowVolume.queue(c, FieldSignatures.Stillpoint.radius(0f) * 1.35, 0xCFE8FF, 0.28f)
    }

    override fun ready(mc: Minecraft, seconds: Double) = queued
}

/** The incantations draw only while the local player keeps using the item, so the use key is held down. */
private class IncantationScene(name: String, site: BlockPos, private val item: () -> Item, private val wall: Boolean) :
    BenchScene(name, site) {
    override fun setUp(level: ServerLevel, player: ServerPlayer) {
        if (wall) for (x in -4..4) for (y in 0..8) level.place(at(x, y, 14), Blocks.STONE)
        player.inventory.selected = 0
        player.connection.send(ClientboundSetCarriedItemPacket(0))
        player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack(item()))
    }

    override val checkable = true

    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        val held = mc.player?.mainHandItem?.`is`(item()) == true
        mc.options.keyUse.setDown(held && !hidden)
    }

    // The cast fades out over about 7 ticks after the use key comes up.
    override fun hiddenSettled(mc: Minecraft, frames: Int, ticks: Long) = super.hiddenSettled(mc, frames, ticks) && ticks >= FADE_TICKS

    override fun ready(mc: Minecraft, seconds: Double) = mc.player?.isUsingItem == true

    override fun tearDown(mc: Minecraft) {
        mc.options.keyUse.setDown(false)
    }

    override fun tearDown(level: ServerLevel, player: ServerPlayer) {
        player.setItemInHand(InteractionHand.MAIN_HAND, ItemStack.EMPTY)
    }

    private companion object {
        const val FADE_TICKS = 12L
    }
}

// The fog front grows for 6 s; by default, measure at full size.
private class WeatheringScene(
    site: BlockPos,
    name: String = "weathering fog",
    private val from: Double = GROWN_S,
    private val to: Double = Double.MAX_VALUE,
) : BenchScene(name, site) {
    override val pitch = 8f
    override fun setUp(level: ServerLevel, player: ServerPlayer) = RitualWeathering.start(level, at(0, 0, 16), RADIUS, TICKS)

    override fun ready(mc: Minecraft, seconds: Double) = seconds >= from

    override fun done(seconds: Double) = seconds >= to

    private companion object {
        const val RADIUS = 16
        const val TICKS = 1200
        const val GROWN_S = 6.5
    }
}

private class BlackSunScene(site: BlockPos) : BenchScene("black sun volume", site) {
    override val pitch = -15f
    override val checkable = true
    private var centre: Vec3? = null
    private var queued = false

    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        if (hidden) return
        val c = centre ?: Vec3.atCenterOf(at(0, 12, 30)).also { centre = it }
        queued = BlackSunVolume.queue(c, CORE, CORE * BOX, 0, 1f)
    }

    override fun ready(mc: Minecraft, seconds: Double) = queued

    private companion object {
        // Full-grown sun, as ReferenceSignatureVisuals.sphere sizes it: CORE * HEART * VOLUME_CORE, box BOX times that.
        const val CORE = ReferenceSignatures.BlackHoleSun.CORE * 0.55 * 0.5
        const val BOX = 4.3
    }
}

private class SpellCloakScene(site: BlockPos) : BenchScene("spell cloak volume", site) {
    @Volatile private var standId = NONE
    private var applied = false

    override fun setUp(level: ServerLevel, player: ServerPlayer) {
        val p = at(0, 0, 5)
        val stand = ArmorStand(level, p.x + 0.5, p.y.toDouble(), p.z + 0.5)
        level.addFreshEntity(stand)
        standId = stand.id
    }

    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        val id = standId
        if (!applied && id != NONE && level.getEntity(id) != null) {
            SpellVisuals.setClientBits(id, SpellVisuals.FROST_CLOAK)
            applied = true
        }
    }

    override fun ready(mc: Minecraft, seconds: Double) = applied

    override val checkable = true

    override fun hide(mc: Minecraft) {
        super.hide(mc)
        if (applied) SpellVisuals.setClientBits(standId, 0)
    }

    override fun show(mc: Minecraft) {
        super.show(mc)
        if (applied) SpellVisuals.setClientBits(standId, SpellVisuals.FROST_CLOAK)
    }

    override fun tearDown(mc: Minecraft) {
        if (applied) SpellVisuals.setClientBits(standId, 0)
    }

    override fun tearDown(level: ServerLevel, player: ServerPlayer) {
        level.getEntity(standId)?.discard()
    }
}

/** Each tick adds a full frame's worth of fresh glyph lights, so every frame draws the per-frame cap at near full brightness. */
private class OarscribeScene(site: BlockPos) : BenchScene("oarscribe glyph light", site) {
    override val checkable = true
    private var lastTick = -1L

    // Glyph lights have no remover; hidden, the scene stops adding until the last ones age out.
    override fun hiddenSettled(mc: Minecraft, frames: Int, ticks: Long) = super.hiddenSettled(mc, frames, ticks) && ticks > LIFETIME_TICKS

    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        if (hidden || level.gameTime == lastTick) return
        lastTick = level.gameTime
        val o = at(0, 0, 10)
        for (i in 0 until GRID) for (j in 0 until GRID) {
            OarscribeGlyphLight.add(o.x + i - GRID / 2 + 0.5, o.y + j + 0.5, o.z + 0.5, FACE, LINE)
        }
    }

    private companion object {
        // 8 x 8 = OarscribeGlyphLight's 64 lights a frame.
        const val GRID = 8
        // OarscribeGlyphLight.LIFETIME_TICKS is 100.
        const val LIFETIME_TICKS = 101L
        val FACE: Vector3fc = Vector3f(0f, 0f, -1f)
        val LINE: Vector3fc = Vector3f(1f, 0f, 0f)
    }
}

private class OrbLinkScene(site: BlockPos) : BenchScene("orb link volume", site) {
    @Volatile private var linked: Boolean? = null

    override fun setUp(level: ServerLevel, player: ServerPlayer) {
        val a = at(-5, 0, 10)
        val b = at(5, 0, 10)
        level.place(a, EKBlocks.ORB_OF_LINKING.get())
        level.place(b, EKBlocks.ORB_OF_LINKING.get())
        val orb = level.getBlockEntity(a) as? OrbOfLinkingBlockEntity
        // Signal links add no ship joint or other orb behaviour.
        linked = orb?.addOutgoingLink(level, TomeOfSignalItem.TOME_KIND, b) == true
    }

    override fun ready(mc: Minecraft, seconds: Double) = linked == true
    override fun failed() = linked == false
}

private class HeartPortalFogScene(site: BlockPos) : BenchScene("heart portal fog", site) {
    // Not Long.MIN_VALUE: gameTime minus it overflows to a negative gap, and the sync never runs.
    private var lastSync = -SYNC_TICKS.toLong()
    private var portals = 0
    private val count = WohlonPortalSounds.PortalAction { _, _ -> portals++ }

    // The client drops a portal 50 ticks after its last sync.
    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        if (level.gameTime - lastSync < SYNC_TICKS) return
        lastSync = level.gameTime
        val portal = listOf(at(0, 2, 12).asLong())
        val server = mc.singleplayerServer ?: return
        server.execute { server.getLevel(dimension)?.let { WohlonPortalNetwork.sync(it, portal, null) } }
    }

    override fun ready(mc: Minecraft, seconds: Double): Boolean {
        val level = mc.level ?: return false
        portals = 0
        WohlonPortalSounds.forEachPortal(level.gameTime, count)
        return portals > 0
    }

    private companion object {
        const val SYNC_TICKS = 20
    }
}

/** Client cells only: the server holds no gas here, so it never resyncs these chunks. */
private class GasScene(site: BlockPos) : BenchScene("drake breath gas", site) {
    override val checkable = true
    private var sent = false

    override fun hide(mc: Minecraft) {
        super.hide(mc)
        GasFieldClient.reset()
        sent = false
    }

    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        if (sent || hidden) return
        sent = true
        val c = at(0, 0, 18)
        val byChunk = Long2ObjectOpenHashMap<Int2FloatOpenHashMap>()
        for (x in -R..R) for (y in 0..R) for (z in -R..R) {
            if (x * x + y * y + z * z > R * R) continue
            val wx = c.x + x
            val wz = c.z + z
            val key = ChunkPos.asLong(wx shr 4, wz shr 4)
            val cells = byChunk.get(key) ?: Int2FloatOpenHashMap().also { byChunk.put(key, it) }
            cells.put(GasField.index(level.minBuildHeight, wx, c.y + y, wz), AMOUNT)
        }
        for (e in byChunk.long2ObjectEntrySet()) GasFieldClient.received(GasKind.DRAKE_BREATH, e.longKey, e.value, Int2IntOpenHashMap())
    }

    override fun tearDown(mc: Minecraft) = GasFieldClient.reset()

    private companion object {
        const val R = 9
        const val AMOUNT = 1f
    }
}

private class NameEaterScene(site: BlockPos) : BenchScene("name eater glow trail", site) {
    @Volatile private var eaterId = NONE
    @Volatile private var preyId = NONE
    private var started = false

    override fun setUp(level: ServerLevel, player: ServerPlayer) {
        preyId = stand(level, at(-2, 0, 8))
        eaterId = stand(level, at(2, 0, 8))
    }

    private fun stand(level: ServerLevel, p: BlockPos): Int {
        val e = ArmorStand(level, p.x + 0.5, p.y.toDouble(), p.z + 0.5)
        level.addFreshEntity(e)
        return e.id
    }

    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        if (started || eaterId == NONE || level.getEntity(eaterId) == null || level.getEntity(preyId) == null) return
        NameEaterGlowTrail.start(eaterId, preyId, HOLD_TICKS)
        started = true
    }

    override fun ready(mc: Minecraft, seconds: Double) = started

    override val checkable = true

    // A trail of 0 ticks ends on its next draw; start replaces the eater's older trail.
    override fun hide(mc: Minecraft) {
        super.hide(mc)
        if (started) NameEaterGlowTrail.start(eaterId, preyId, 0)
    }

    override fun show(mc: Minecraft) {
        super.show(mc)
        if (started) NameEaterGlowTrail.start(eaterId, preyId, HOLD_TICKS)
    }

    override fun tearDown(level: ServerLevel, player: ServerPlayer) {
        level.getEntity(eaterId)?.discard()
        level.getEntity(preyId)?.discard()
    }

    private companion object {
        // Far past the measured frames, so the trail holds at full strength.
        const val HOLD_TICKS = 1_000_000
    }
}

/** Wisp count and places cycle on wall-clock time per 32-block cell, so the bench holds their clock at one fixed second. */
private class FogWispScene(site: BlockPos) : BenchScene("wohlon fog wisps", site) {
    override val dimension: ResourceKey<Level> = Wohlonnogondonia.LEVEL_KEY

    override fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {
        WohlonFogWisps.pinnedSec = PINNED_SEC
    }

    override fun tearDown(mc: Minecraft) {
        WohlonFogWisps.pinnedSec = Double.NaN
    }

    private companion object {
        const val PINNED_SEC = 1000.0
    }
    override fun ready(mc: Minecraft, seconds: Double) = WohlonBiomePresence.nearby
}

private open class SselithScene(name: String, site: BlockPos) : BenchScene(name, site) {
    override val dimension: ResourceKey<Level> = SselithRepertory.LEVEL_KEY
    override val pitch = 10f
    override fun groundY(top: Int) = maxOf(top, SSELITH_FLOOR_Y)
}

/** The eclipse glow scatters block light only, so a lit platform stands in front of the camera. */
private class EclipseGlowScene(site: BlockPos) : SselithScene("eclipse glow", site) {
    override val pitch = 25f

    override fun setUp(level: ServerLevel, player: ServerPlayer) {
        for (x in -4..4) for (z in -2..12) {
            val lamp = x % 4 == 0 && (z - 2) % 5 == 0
            level.place(at(x, -1, z), if (lamp) Blocks.GLOWSTONE else Blocks.STONE)
        }
        SselithEclipse.triggerNow(level)
    }

    // Past the 83-tick ramp, at full power.
    override fun ready(mc: Minecraft, seconds: Double) = SselithRepertoryLighting.currentEclipseIntensity() >= FULL

    override fun tearDown(mc: Minecraft) = SselithEclipse.clearClientManualTrigger()

    private companion object {
        const val FULL = 0.999f
    }
}

private const val NONE = -1
