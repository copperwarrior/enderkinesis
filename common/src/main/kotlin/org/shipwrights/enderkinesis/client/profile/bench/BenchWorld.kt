package org.shipwrights.enderkinesis.client.profile.bench

import java.io.IOException
import net.minecraft.client.CameraType
import net.minecraft.client.CloudStatus
import net.minecraft.client.GraphicsStatus
import net.minecraft.client.Minecraft
import net.minecraft.client.OptionInstance
import net.minecraft.core.registries.Registries
import net.minecraft.server.MinecraftServer
import net.minecraft.world.Difficulty
import net.minecraft.world.level.GameRules
import net.minecraft.world.level.GameType
import net.minecraft.world.level.LevelSettings
import net.minecraft.world.level.WorldDataConfiguration
import net.minecraft.world.level.levelgen.WorldOptions
import net.minecraft.world.level.levelgen.presets.WorldPresets

internal class BenchWorld {
    private val restores = ArrayList<() -> Unit>()

    // In memory only, and put back before the client stops, so options.txt keeps the user's values.
    fun applyOptions(mc: Minecraft) {
        val o = mc.options
        o.fov().pin(FOV)
        o.fovEffectScale().pin(0.0)
        o.renderDistance().pin(VIEW_CHUNKS)
        o.simulationDistance().pin(VIEW_CHUNKS)
        o.framerateLimit().pin(UNLIMITED_FPS)
        o.enableVsync().pin(false)
        o.graphicsMode().pin(GraphicsStatus.FANCY)
        o.cloudStatus().pin(CloudStatus.OFF)
        o.bobView().pin(false)
        val hideGui = o.hideGui
        val pause = o.pauseOnLostFocus
        val camera = o.cameraType
        restores += { o.hideGui = hideGui; o.pauseOnLostFocus = pause; o.setCameraType(camera) }
        o.hideGui = true
        o.pauseOnLostFocus = false
        o.setCameraType(CameraType.FIRST_PERSON)
        mc.window.setWindowed(WIDTH, HEIGHT)
    }

    fun restoreOptions() {
        restores.asReversed().forEach { it() }
        restores.clear()
    }

    private fun <T> OptionInstance<T>.pin(value: T) {
        val old = get()
        restores += { set(old) }
        set(value)
    }

    /** Deletes the last run's world, then creates it fresh. False when the old world cannot be deleted. */
    fun create(mc: Minecraft): Boolean {
        val source = mc.levelSource
        if (source.levelExists(NAME)) {
            try {
                source.createAccess(NAME).use { it.deleteLevel() }
            } catch (e: IOException) {
                return false
            }
        }
        val rules = GameRules()
        rules.getRule(GameRules.RULE_DAYLIGHT).set(false, null)
        rules.getRule(GameRules.RULE_WEATHER_CYCLE).set(false, null)
        rules.getRule(GameRules.RULE_DOMOBSPAWNING).set(false, null)
        val settings = LevelSettings(NAME, GameType.CREATIVE, false, Difficulty.PEACEFUL, true, rules, WorldDataConfiguration.DEFAULT)
        mc.createWorldOpenFlows().createFreshLevel(NAME, settings, WorldOptions(SEED, false, false)) { registries ->
            registries.registryOrThrow(Registries.WORLD_PRESET).getHolderOrThrow(WorldPresets.FLAT).value().createWorldDimensions()
        }
        return true
    }

    /** Server thread. */
    fun fixServer(server: MinecraftServer) {
        for (level in server.allLevels) level.setDayTime(NOON)
        server.overworld().setWeatherParameters(CLEAR_TICKS, 0, false, false)
    }

    private companion object {
        const val NAME = "ek-volume-bench"
        const val SEED = 20261129L
        const val FOV = 70
        const val VIEW_CHUNKS = 12
        // Options.UNLIMITED_FRAMERATE_CUTOFF: the slider value that means no cap.
        const val UNLIMITED_FPS = 260
        const val WIDTH = 1920
        const val HEIGHT = 1080
        const val NOON = 6000L
        const val CLEAR_TICKS = 1_000_000
    }
}
