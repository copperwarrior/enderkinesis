package org.shipwrights.enderkinesis.client.profile.bench

import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.BlockPos
import net.minecraft.resources.ResourceKey
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.ServerPlayer
import net.minecraft.world.level.Level
import net.minecraft.world.phys.AABB

/** One fixed camera on one volume. The camera stands at [site] on the ground and looks along +Z unless [yaw] says otherwise. */
internal abstract class BenchScene(val name: String, val site: BlockPos) {
    open val dimension: ResourceKey<Level> = Level.OVERWORLD
    open val yaw = 0f
    // Minecraft pitch: negative looks up.
    open val pitch = 0f
    open val skipped = false

    /** Set on the server thread before [setUp]; read on the client after the teleport. */
    @Volatile var ground: BlockPos = BlockPos.ZERO

    /** Camera feet height from the top block at [site]. */
    open fun groundY(top: Int): Int = top

    /** Server thread, once the terrain round the camera is drawn. */
    open fun setUp(level: ServerLevel, player: ServerPlayer) {}

    /** Client, each warm-up and measured frame, before the scene zone opens. */
    open fun frame(mc: Minecraft, level: ClientLevel, seconds: Double) {}

    /** Client: the volume draws in the state to measure. */
    open fun ready(mc: Minecraft, seconds: Double): Boolean = true

    /** Client: the setup cannot work, so the scene is skipped. */
    open fun failed(): Boolean = false

    /** Client: the measured phase is over before the frame count. */
    open fun done(seconds: Double): Boolean = false

    open fun tearDown(mc: Minecraft) {}

    /** Server thread. */
    open fun tearDown(level: ServerLevel, player: ServerPlayer) {}

    /** The scene can hide its volume, so the bench can check that the volume changes the image. */
    open val checkable = false

    /** Client: frame() leaves the volume out while this is true. */
    var hidden = false
        private set

    open fun hide(mc: Minecraft) {
        hidden = true
    }

    open fun show(mc: Minecraft) {
        hidden = false
    }

    /** Client: the hidden state is on screen, [frames] frames and [ticks] game ticks after [hide]. */
    open fun hiddenSettled(mc: Minecraft, frames: Int, ticks: Long): Boolean = frames >= HIDE_FRAMES && ticks >= HIDE_TICKS

    /** World box of a small volume. The draw check then compares only its screen rectangle, where the volume is most of the pixels. */
    open fun checkBox(): AABB? = null

    /** Client, each driven frame, after the block entities render and before the particles (LevelRendererVolumeBenchMixin). */
    open fun afterBlockEntities(mc: Minecraft) {}

    fun at(dx: Int, dy: Int, dz: Int): BlockPos = ground.offset(dx, dy, dz)

    private companion object {
        const val HIDE_FRAMES = 3
        // A tick, so tick-driven client state (particles, bits) catches up.
        const val HIDE_TICKS = 2L
    }
}
