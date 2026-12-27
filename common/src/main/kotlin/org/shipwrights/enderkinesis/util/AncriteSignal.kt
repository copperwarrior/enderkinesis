package org.shipwrights.enderkinesis.util

import net.minecraft.core.BlockPos
import net.minecraft.core.Direction
import net.minecraft.core.particles.DustParticleOptions
import net.minecraft.world.level.Level
import org.joml.Vector3f

/** Dust loses one level per hop. With no loss, a chain and the dust that it powers hold each other on after the source goes off. */
fun decayedSignal(raw: Int): Int = (raw - 1).coerceAtLeast(0)

/** The decayed signal that the block next to [pos] on side [dir] gives into [pos]. */
fun Level.signalInto(pos: BlockPos, dir: Direction): Int {
    val from = pos.relative(dir)
    return decayedSignal(getSignal(from, dir))
}

private val DUST = Array(16) { power ->
    val intensity = 0.25f + (power / 15f) * 0.75f
    DustParticleOptions(Vector3f(0.20f * intensity, 0.95f * intensity, 0.45f * intensity), 1.0f)
}

/** The ender-green dust of a powered ancrite part; it brightens with [power]. One shared instance per level, so no allocation. */
fun ancriteDust(power: Int): DustParticleOptions = DUST[power.coerceIn(0, 15)]
