package org.shipwrights.enderkinesis.client.profile.bench

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ChunkMap
import net.minecraft.world.level.BlockGetter
import net.minecraft.world.level.Level
import net.minecraft.world.level.levelgen.Heightmap
import net.minecraft.world.phys.AABB
import net.minecraft.world.phys.Vec3
import org.shipwrights.enderkinesis.client.profile.CpuZone
import org.shipwrights.enderkinesis.client.profile.GpuZone

// Loaded only through GameRendererVolumeBenchMixin, which applies only under -Denderkinesis.volumeBench=true.
// Render thread only.
class VolumeBench {
    private enum class Phase { BOOT, CREATING, PLACING, TERRAIN, WARM, CHECK_SHOWN, CHECK_HIDDEN, MEASURE, SKIPPING, DRAINING, QUITTING }

    private class Zones(name: String) {
        val cpu = CpuZone("bench: $name")
        val gpu = GpuZone("bench: $name")
    }

    // Made at skip time only; the reason is in the zone name, as the bench writes no log lines.
    private class SkipZones(name: String) {
        val cpu = CpuZone(name)
        val gpu = GpuZone(name)
    }

    private val scenes = benchScenes()
    private val zones = scenes.map { Zones(it.name) }
    private val world = BenchWorld()
    private val capture = BenchCapture()
    private val drawCheck = BenchDrawCheck()
    private val drainCpu = CpuZone("bench drain")
    private val drainGpu = GpuZone("bench drain")
    private val skipZones = HashMap<String, SkipZones>()
    private var skipReason = ""
    private var checked = false
    private var hideTick = 0L
    private var grabAtEnd = false
    private var stableFrames = 0
    private var lastRendered = -1
    private var phase = Phase.BOOT
    private var index = 0
    private var phaseStart = System.nanoTime()
    private var setUpAt = 0L
    private var frames = 0
    private var depth = 0
    private var measuring = false
    private var feet: Vec3? = null
    private var placeFailed = false

    fun frameStart() {
        depth++
        // World load and disconnect run nested frames; only the outer frame drives the bench.
        if (depth != 1) return
        val mc = Minecraft.getInstance()
        when (phase) {
            Phase.BOOT -> boot(mc)
            Phase.CREATING -> creating(mc)
            Phase.PLACING -> when {
                feet != null -> enter(Phase.TERRAIN)
                placeFailed -> skip("no open camera spot")
                over(PLACE_CAP_S) -> skip("placing timed out")
            }
            Phase.TERRAIN -> terrain(mc)
            Phase.WARM -> warm(mc)
            Phase.CHECK_SHOWN, Phase.CHECK_HIDDEN -> checkFrame(mc)
            Phase.MEASURE -> measure(mc)
            Phase.SKIPPING -> markSkipped(mc)
            Phase.DRAINING -> drain(mc)
            Phase.QUITTING -> Unit
        }
    }

    /** Called by LevelRendererVolumeBenchMixin after the block entities render and before the particles. */
    fun beforeParticles() {
        val driven = phase == Phase.WARM || phase == Phase.CHECK_SHOWN || phase == Phase.CHECK_HIDDEN || phase == Phase.MEASURE
        if (depth == 1 && driven && feet != null) scenes[index].afterBlockEntities(Minecraft.getInstance())
    }

    fun frameEnd() {
        if (depth == 1 && grabAtEnd) {
            grabAtEnd = false
            checkGrab(Minecraft.getInstance())
        }
        if (depth == 1 && measuring) {
            val z = zones[index]
            z.gpu.end()
            z.cpu.end()
            measuring = false
            frames++
            if (frames >= MEASURE_FRAMES || scenes[index].done(sinceSetUp()) || over(MEASURE_CAP_S)) {
                val mc = Minecraft.getInstance()
                // After the zone closed, so the readback is not in the measured frames.
                capture.screenshot(mc, scenes[index].name)
                finishScene(mc)
            }
        }
        depth--
    }

    private fun enter(next: Phase) {
        phase = next
        phaseStart = System.nanoTime()
        frames = 0
    }

    private fun over(capSeconds: Double) = (System.nanoTime() - phaseStart) * 1e-9 > capSeconds

    private fun sinceSetUp() = (System.nanoTime() - setUpAt) * 1e-9

    private fun boot(mc: Minecraft) {
        if (over(BOOT_CAP_S)) return quit(mc)
        if (mc.overlay != null || mc.screen !is TitleScreen) return
        world.applyOptions(mc)
        enter(Phase.CREATING)
        // Queued, so the blocking world load runs between frames, not inside this one.
        mc.tell { if (!world.create(mc)) quit(mc) }
    }

    private fun creating(mc: Minecraft) {
        val server = mc.singleplayerServer
        if (mc.level != null && mc.player != null && mc.screen == null && server != null) {
            server.execute { world.fixServer(server) }
            mc.mouseHandler.releaseMouse()
            startScene(mc)
        } else if (over(JOIN_CAP_S)) {
            quit(mc)
        }
    }

    private fun startScene(mc: Minecraft) {
        if (index >= scenes.size) return enter(Phase.DRAINING)
        val scene = scenes[index]
        feet = null
        placeFailed = false
        enter(Phase.PLACING)
        checked = false
        stableFrames = 0
        lastRendered = -1
        if (scene.skipped) return skip("not set up")
        val server = mc.singleplayerServer ?: return skip("no server")
        val placing = index
        server.execute {
            val level = server.getLevel(scene.dimension)
            val player = server.playerList.players.firstOrNull()
            if (level == null || player == null) return@execute
            // Level.getHeight gives the min build height for a chunk that is not loaded; getChunk loads or generates it.
            level.getChunk(scene.site.x shr 4, scene.site.z shr 4)
            val top = level.getHeight(Heightmap.Types.MOTION_BLOCKING, scene.site.x, scene.site.z)
            val ground = level.firstOpenFeet(scene.site.atY(scene.groundY(top)))
            if (ground == null) {
                mc.tell { if (index == placing) placeFailed = true }
                return@execute
            }
            scene.ground = ground
            val at = Vec3(scene.site.x + 0.5, ground.y.toDouble(), scene.site.z + 0.5)
            player.teleportTo(level, at.x, at.y, at.z, scene.yaw, scene.pitch)
            player.abilities.flying = true
            player.onUpdateAbilities()
            mc.tell { feet = at }
        }
    }

    private fun terrain(mc: Minecraft) {
        val scene = scenes[index]
        val level = mc.level
        val at = feet
        if (level == null || at == null || level.dimension() != scene.dimension) {
            if (over(TERRAIN_CAP_S)) skip("dimension change timed out")
            return
        }
        holdCamera(mc, at, scene)
        // Starts the resize early; WARM waits for it.
        capture.holdSize(mc)
        frames++
        if (frames >= TERRAIN_MIN_FRAMES && terrainBuilt(mc, level, scene)) {
            // Never measure from inside blocks, whatever the server found.
            val feetPos = BlockPos.containing(at)
            if (!level.isOpen(feetPos) || !level.isOpen(feetPos.above())) return skip("camera in blocks")
            val server = mc.singleplayerServer ?: return skip("no server")
            server.execute {
                val sl = server.getLevel(scene.dimension)
                val player = server.playerList.players.firstOrNull()
                if (sl != null && player != null) scene.setUp(sl, player)
            }
            setUpAt = System.nanoTime()
            enter(Phase.WARM)
        } else if (over(TERRAIN_CAP_S)) {
            skip("terrain timed out")
        }
    }

    /**
     * Every chunk column the server sends in view distance has come, and the section build queue stayed empty with a steady drawn-section
     * count for [TERRAIN_STABLE_FRAMES] frames. hasRenderedAllChunks alone is true before late columns are even queued.
     */
    private fun terrainBuilt(mc: Minecraft, level: ClientLevel, scene: BenchScene): Boolean {
        val cx = scene.site.x shr 4
        val cz = scene.site.z shr 4
        // The server sends a rounded area (ChunkMap.isChunkInRange), not a square, so the square's corners never come.
        // One chunk inside its edge, as the edge columns come and light last.
        val r = mc.options.effectiveRenderDistance - 1
        var columns = true
        for (dz in -r..r) for (dx in -r..r) {
            if (ChunkMap.isChunkInRange(cx, cz, cx + dx, cz + dz, r) && !level.chunkSource.hasChunk(cx + dx, cz + dz)) columns = false
        }
        val rendered = mc.levelRenderer.countRenderedChunks()
        stableFrames = if (columns && mc.levelRenderer.hasRenderedAllChunks() && rendered == lastRendered) stableFrames + 1 else 0
        lastRendered = rendered
        return stableFrames >= TERRAIN_STABLE_FRAMES
    }

    private fun warm(mc: Minecraft) {
        val scene = scenes[index]
        if (over(WARM_CAP_S)) return skip("not ready in time")
        if (!capture.holdSize(mc) || !driveFrame(mc, scene)) return
        frames++
        when {
            scene.failed() -> skip("setup failed")
            frames < WARM_FRAMES || !scene.ready(mc, sinceSetUp()) -> Unit
            scene.checkable && !checked -> {
                enter(Phase.CHECK_SHOWN)
                grabAtEnd = true
            }
            else -> enter(Phase.MEASURE)
        }
    }

    // CHECK_SHOWN grabs one shown frame, then hides; CHECK_HIDDEN waits for the hidden state, grabs, compares and shows.
    private fun checkFrame(mc: Minecraft) {
        if (over(CHECK_CAP_S)) {
            drawCheck.discard()
            scenes[index].show(mc)
            return skip("draw check timed out")
        }
        if (!capture.holdSize(mc) || !driveFrame(mc, scenes[index])) return
        frames++
        val ticks = (mc.level?.gameTime ?: hideTick) - hideTick
        if (phase == Phase.CHECK_HIDDEN && !grabAtEnd && scenes[index].hiddenSettled(mc, frames, ticks)) grabAtEnd = true
    }

    private fun checkGrab(mc: Minecraft) {
        val scene = scenes[index]
        if (phase == Phase.CHECK_SHOWN) {
            drawCheck.grabShown(mc)
            scene.hide(mc)
            hideTick = mc.level?.gameTime ?: 0L
            enter(Phase.CHECK_HIDDEN)
            return
        }
        if (phase != Phase.CHECK_HIDDEN) return
        val region = scene.checkBox()?.let { box -> feet?.let { at -> screenRect(mc, box, at, scene) } }
        val drew = drawCheck.drew(mc, region) { shown, hidden ->
            // Kept for a look at why: the same frame with and without the volume.
            val rect = region?.joinToString("-") ?: "whole"
            capture.save(mc, shown, "${scene.name} check shown $rect")
            capture.save(mc, hidden, "${scene.name} check hidden $rect")
        }
        scene.show(mc)
        if (!drew) return skip("nothing drew")
        checked = true
        // Warm up again: the volume and its history come back before the measured frames.
        enter(Phase.WARM)
    }

    private fun measure(mc: Minecraft) {
        val scene = scenes[index]
        if (over(MEASURE_CAP_S)) return skip("measure timed out")
        if (!capture.holdSize(mc) || !driveFrame(mc, scene)) return
        val z = zones[index]
        z.cpu.begin()
        z.gpu.begin()
        measuring = true
    }

    private fun driveFrame(mc: Minecraft, scene: BenchScene): Boolean {
        val level = mc.level
        val at = feet
        if (level == null || at == null) {
            skip("level gone")
            return false
        }
        holdCamera(mc, at, scene)
        scene.frame(mc, level, sinceSetUp())
        return true
    }

    // Moves the old position and rotation too, so the camera does not interpolate between frames.
    private fun holdCamera(mc: Minecraft, at: Vec3, scene: BenchScene) {
        val player = mc.player ?: return
        player.abilities.flying = true
        player.deltaMovement = Vec3.ZERO
        player.moveTo(at.x, at.y, at.z, scene.yaw, scene.pitch)
        player.yHeadRot = scene.yaw
        player.yHeadRotO = scene.yaw
        player.yBodyRot = scene.yaw
        player.yBodyRotO = scene.yaw
    }

    private fun skip(reason: String) {
        drawCheck.discard()
        skipReason = reason
        enter(Phase.SKIPPING)
    }

    // One marker sample can be lost in Remotery's queue, and then its name never resolves; several frames make it certain.
    private fun markSkipped(mc: Minecraft) {
        val name = "bench: ${scenes[index].name} SKIPPED: $skipReason"
        val z = skipZones.getOrPut(name) { SkipZones(name) }
        z.cpu.begin()
        z.gpu.begin()
        z.gpu.end()
        z.cpu.end()
        if (++frames >= SKIP_MARK_FRAMES) finishScene(mc)
    }

    private fun finishScene(mc: Minecraft) {
        val scene = scenes[index]
        if (!scene.skipped) {
            scene.tearDown(mc)
            mc.singleplayerServer?.let { server ->
                server.execute {
                    val sl = server.getLevel(scene.dimension)
                    val player = server.playerList.players.firstOrNull()
                    if (sl != null && player != null) scene.tearDown(sl, player)
                }
            }
        }
        index++
        startScene(mc)
    }

    // Remotery resolves GPU samples and sends queued messages only while frames still begin GPU samples; at quit the
    // backlog is lost (perf-b5 lost every GPU sample of the last scene). A named zone outside "bench: " keeps it going.
    private fun drain(mc: Minecraft) {
        drainCpu.begin()
        drainGpu.begin()
        drainGpu.end()
        drainCpu.end()
        frames++
        if ((frames >= DRAIN_FRAMES && over(DRAIN_S)) || over(DRAIN_CAP_S)) quit(mc)
    }

    private fun quit(mc: Minecraft) {
        phase = Phase.QUITTING
        mc.tell {
            world.restoreOptions()
            mc.level?.disconnect()
            mc.clearLevel()
            mc.stop()
        }
    }

    private companion object {
        const val WARM_FRAMES = 120
        const val MEASURE_FRAMES = 600
        const val TERRAIN_MIN_FRAMES = 30
        const val TERRAIN_STABLE_FRAMES = 30
        const val SKIP_MARK_FRAMES = 30
        const val DRAIN_FRAMES = 120
        const val DRAIN_S = 5.0
        const val DRAIN_CAP_S = 15.0
        const val BOOT_CAP_S = 600.0
        const val JOIN_CAP_S = 300.0
        const val PLACE_CAP_S = 120.0
        const val TERRAIN_CAP_S = 90.0
        const val WARM_CAP_S = 45.0
        // The oarscribe lights need 5 s to age out when hidden.
        const val CHECK_CAP_S = 30.0
        const val MEASURE_CAP_S = 60.0
    }
}

private fun BlockGetter.isOpen(pos: BlockPos): Boolean {
    val state = getBlockState(pos)
    return state.getCollisionShape(this, pos).isEmpty && state.fluidState.isEmpty
}

// How far above the surface the camera may rise to find open feet and eye blocks.
private const val MAX_RAISE_BLOCKS = 64

/** [from] or the first position above it with open feet and eye blocks; null past [MAX_RAISE_BLOCKS] or the build height. */
private fun Level.firstOpenFeet(from: BlockPos): BlockPos? {
    val pos = from.mutable()
    repeat(MAX_RAISE_BLOCKS + 1) {
        if (pos.y + 1 >= maxBuildHeight) return null
        if (isOpen(pos) && isOpen(pos.above())) return pos.immutable()
        pos.move(0, 1, 0)
    }
    return null
}

// Vanilla's projection: the vertical FOV from the options (the bench sets the FOV effect scale to 0), the player eye over [feet].
private fun screenRect(mc: Minecraft, box: AABB, feet: Vec3, scene: BenchScene): IntArray? {
    val player = mc.player ?: return null
    val target = mc.mainRenderTarget
    val eye = feet.add(0.0, player.eyeHeight.toDouble(), 0.0)
    return projectBox(box, eye, scene.yaw, scene.pitch, mc.options.fov().get().toDouble(), target.width, target.height)
}
