package org.shipwrights.enderkinesis.client

import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.client.resources.sounds.AbstractTickableSoundInstance
import net.minecraft.client.resources.sounds.SoundInstance
import net.minecraft.sounds.SoundEvent
import net.minecraft.sounds.SoundSource
import net.minecraft.world.entity.player.Player
import org.shipwrights.enderkinesis.registry.EKSounds
import org.shipwrights.enderkinesis.spell.GasJetEmitter
import org.shipwrights.enderkinesis.spell.GasKind

/**
 * Start, loop and stop sounds of the Drake Breath jets of Hrass Sacks and vents, from the jets the client already gets.
 * Ship jets are in the shipyard; VS2 plays their sounds at the ship.
 */
object DrakeBreathJetSounds {
    private val SOURCE = SoundSource.NEUTRAL

    // Client thread only.
    private val loops = ArrayList<JetLoop>()

    fun reset() {
        for (loop in loops) loop.end()
        loops.clear()
    }

    fun tick(level: ClientLevel) {
        val jets = GasJetClient.emitters
        var i = loops.size - 1
        while (i >= 0) {
            val loop = loops[i]
            val jet = loop.jet
            if (!jet.active || !jets.containsIdentity(jet)) {
                play(level, jet, EKSounds.DRAKE_BREATH_JET_STOP.get())
                loop.end()
                loops.removeAt(i)
            }
            i--
        }
        for (j in jets.indices) {
            val jet = jets[j]
            if (!jet.active || !level.sounded(jet) || tracked(jet)) continue
            play(level, jet, EKSounds.DRAKE_BREATH_JET_START.get())
            JetLoop(jet).also { loops += it; Minecraft.getInstance().soundManager.play(it) }
        }
    }

    private fun play(level: ClientLevel, jet: GasJetEmitter, sound: SoundEvent) =
        level.playLocalSound(jet.px, jet.py, jet.pz, sound, SOURCE, 1f, 1f, false)

    /**
     * A sack jet's id is its user's entity id. The Void Drake's breath and mouth leaks are hand jets of the drake (the
     * leaks with ids past the int range), and its breath clip covers them.
     */
    private fun ClientLevel.sounded(jet: GasJetEmitter): Boolean {
        if (jet.kind != GasKind.DRAKE_BREATH || jet.free) return false
        if (!jet.hand) return true
        return jet.id in 0L..Int.MAX_VALUE.toLong() && getEntity(jet.id.toInt()) is Player
    }

    private fun tracked(jet: GasJetEmitter): Boolean {
        for (k in loops.indices) if (loops[k].jet === jet) return true
        return false
    }

    private fun List<GasJetEmitter>.containsIdentity(jet: GasJetEmitter): Boolean {
        for (k in indices) if (this[k] === jet) return true
        return false
    }

    private class JetLoop(val jet: GasJetEmitter) : AbstractTickableSoundInstance(
        EKSounds.DRAKE_BREATH_JET_LOOP.get(), SOURCE, SoundInstance.createUnseededRandom(),
    ) {
        init {
            looping = true
            delay = 0
            follow()
        }

        override fun tick() = follow()

        private fun follow() {
            x = jet.px
            y = jet.py
            z = jet.pz
            volume = jet.strength.coerceIn(0f, 1f)
        }

        fun end() = stop()
    }
}
