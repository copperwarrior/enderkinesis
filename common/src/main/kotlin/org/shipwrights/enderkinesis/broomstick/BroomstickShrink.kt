package org.shipwrights.enderkinesis.broomstick

import com.mojang.logging.LogUtils
import dev.architectury.event.events.common.LifecycleEvent
import net.minecraft.core.particles.SimpleParticleType
import net.minecraft.server.level.ServerLevel
import net.minecraft.sounds.SoundSource
import org.shipwrights.enderkinesis.registry.EKParticles
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.util.modelY
import org.shipwrights.enderkinesis.util.onServerPostTick
import org.shipwrights.enderkinesis.worldgen.ShipCrew
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.ships.LoadedServerShip
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.impl.game.ShipTeleportDataImpl
import org.valkyrienskies.core.internal.ships.VsiServerShip
import org.valkyrienskies.mod.common.assembly.ShipAssembler
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.util.SplittingDisablerAttachment

/** Shrinks a new broomstick ship about its centre of mass, with fireflies drawn in to it. Server thread only. */
@OptIn(GameTickOnly::class, VsBeta::class)
object BroomstickShrink {

    private val LOG = LogUtils.getLogger()

    private const val SHRINK_TICKS = 50
    // A bound, not a delay: VS2 loads a new ship at its next pre-tick, so this is reached only when the load fails.
    private const val MAX_LOAD_TICKS = 200
    private const val MOTES_PER_TICK = 5
    private const val BURST_MOTES = 40
    private const val MOTE_SPREAD = 0.6

    private class Shrink(val level: ServerLevel, val shipId: Long, val target: Double) {
        var ship: LoadedServerShip? = null
        var waited = 0
        var age = 0
    }

    private val shrinks = ArrayList<Shrink>()

    fun init() {
        onServerPostTick { _ -> tick() }
        LifecycleEvent.SERVER_STOPPED.register { _ -> shrinks.clear() }
    }

    fun isShrinking(shipId: Long): Boolean = shrinks.any { it.shipId == shipId }

    fun start(level: ServerLevel, assembled: ShipAssembler.AssembleContext, build: BroomstickBuild.Ready, ritual: BroomstickRitual) {
        // Assembly ends dynamic; the broomstick must not fall while it shrinks.
        assembled.ship.isStatic = true
        // Set before the load: VS2 checks a new ship for a split in its first loaded tick. Saved with the ship.
        (assembled.ship as VsiServerShip).setAttachmentBeforeLoad(SplittingDisablerAttachment(false))
        val offset = ShipCrew.assemblyOffset(build.blocks, assembled.toCenter)
        val mark = BroomstickShip().apply {
            alongX = build.alongX
            lampAtMin = build.lampAtMin
            length = build.length
            minX = build.blocks.minOf { it.x } + offset.x
            minY = build.blocks.minOf { it.y } + offset.y
            minZ = build.blocks.minOf { it.z } + offset.z
            maxX = build.blocks.maxOf { it.x } + offset.x
            maxY = build.blocks.maxOf { it.y } + offset.y
            maxZ = build.blocks.maxOf { it.z } + offset.z
            first = if (alongX) minX else minZ
            last = if (alongX) maxX else maxZ
            maxWidth = ritual.region.maxWidth.toInt().coerceAtLeast(1)
            modelY = assembled.ship.modelY
            lampTag = ritual.lamp.location().toString()
            tailTag = ritual.tail.location().toString()
        }
        mark.scale = (ritual.shrinkLength / build.length).coerceAtMost(1.0)
        // Before the load too, so the limits hold from the first tick.
        (assembled.ship as VsiServerShip).setAttachmentBeforeLoad(mark)
        shrinks.add(Shrink(level, assembled.ship.id, mark.scale))
    }

    private fun tick() {
        if (shrinks.isEmpty()) return
        for (i in shrinks.size - 1 downTo 0) {
            if (step(shrinks[i])) shrinks.removeAt(i)
        }
    }

    /** True when [shrink] is done. */
    private fun step(shrink: Shrink): Boolean {
        val level = shrink.level
        // VS2 deletes a ship with no blocks left.
        if (level.shipObjectWorld.allShips.getById(shrink.shipId) == null) return true
        val ship = shrink.ship ?: run {
            val loaded = level.shipObjectWorld.loadedShips.getById(shrink.shipId)
            if (loaded == null) {
                if (++shrink.waited < MAX_LOAD_TICKS) return false
                LOG.warn("Ritual of the Broomstick: ship {} did not load; it keeps its full size", shrink.shipId)
                return true
            }
            shrink.ship = loaded
            val at = loaded.transform.positionInWorld
            level.playSound(null, at.x(), at.y(), at.z(), EKSounds.BROOMSTICK_SHRINK.get(), SoundSource.BLOCKS, 2f, 1f)
            loaded
        }
        shrink.age++
        val t = shrink.age.toDouble() / SHRINK_TICKS
        val eased = t * t * (3.0 - 2.0 * t)
        setScale(level, ship, 1.0 + (shrink.target - 1.0) * eased)
        motes(level, ship, MOTES_PER_TICK)
        if (shrink.age < SHRINK_TICKS) return false
        motes(level, ship, BURST_MOTES)
        // From now on the broomstick hovers under its own flight.
        ship.isStatic = false
        val at = ship.transform.positionInWorld
        level.playSound(null, at.x(), at.y(), at.z(), EKSounds.BROOMSTICK_COMPLETE.get(), SoundSource.BLOCKS, 2f, 1f)
        return true
    }

    /** A shrink that a restart cut short: the broomstick takes its end scale at once and flies. */
    fun finish(level: ServerLevel, ship: LoadedServerShip, mark: BroomstickShip) {
        setScale(level, ship, mark.scale)
        ship.isStatic = false
    }

    // Only the teleport path changes a ship's scale (see ScalesManager).
    private fun setScale(level: ServerLevel, ship: LoadedServerShip, scale: Double) {
        val transform = ship.transform
        val data = ShipTeleportDataImpl(
            transform.positionInWorld, transform.shipToWorldRotation, ship.velocity, ship.angularVelocity,
            ship.chunkClaimDimension, scale,
        )
        level.shipObjectWorld.teleportShip(ship, data)
    }

    private fun motes(level: ServerLevel, ship: LoadedServerShip, count: Int) {
        val box = ship.worldAABB
        val random = level.random
        val type = EKParticles.WIK_LAK_BIND.get() as SimpleParticleType
        repeat(count) {
            level.sendParticles(
                type,
                box.minX() + (box.maxX() - box.minX()) * random.nextDouble(),
                box.minY() + (box.maxY() - box.minY()) * random.nextDouble(),
                box.minZ() + (box.maxZ() - box.minZ()) * random.nextDouble(),
                1, MOTE_SPREAD, MOTE_SPREAD, MOTE_SPREAD, 0.0,
            )
        }
    }
}
