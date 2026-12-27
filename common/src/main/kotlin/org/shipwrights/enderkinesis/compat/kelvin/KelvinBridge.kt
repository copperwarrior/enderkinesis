package org.shipwrights.enderkinesis.compat.kelvin

import net.minecraft.core.BlockPos
import net.minecraft.core.particles.ParticleOptions
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.state.BlockBehaviour
import net.minecraft.world.level.block.state.BlockState
import org.shipwrights.enderkinesis.EnderkinesisMod
import org.shipwrights.enderkinesis.block.GasVentBlock
import org.shipwrights.enderkinesis.blockentity.GasVentBlockEntity
import org.shipwrights.enderkinesis.registry.EKParticles
import org.shipwrights.enderkinesis.spell.GasKind
import org.valkyrienskies.kelvin.api.DuctNodePos
import org.valkyrienskies.kelvin.api.GasType
import org.valkyrienskies.kelvin.api.KelvinParticlePicker
import org.valkyrienskies.kelvin.impl.registry.GasTypeRegistry

/** Loads only through [KelvinCompat] after its mod check. */
internal object KelvinBridge {

    fun start() {
        for (kind in GasKind.entries) GasTypeRegistry.register(KelvinGases.of(kind), GasFlowPicker(kind))
    }

    fun ventBlock(properties: BlockBehaviour.Properties): GasVentBlock = KelvinGasVentBlock(properties)

    fun ventBlockEntity(pos: BlockPos, state: BlockState): GasVentBlockEntity = KelvinGasVentBlockEntity(pos, state)
}

/** Our gases as Kelvin gas types. The density comes from [GasKind.airDensityRatio]; the other values are user-approved. */
internal object KelvinGases {
    private val TYPES: Array<GasType> = Array(GasKind.entries.size) { i ->
        when (val kind = GasKind.entries[i]) {
            GasKind.DRAKE_BREATH -> gasType(kind, "Drake Breath", 1.6e-5, 3.5, 0.10, 80.0, 1.5)
            GasKind.MIASMA -> gasType(kind, "Miasma", 1.4e-5, 0.85, 0.016, 240.0, 1.3)
        }
    }

    fun of(kind: GasKind): GasType = TYPES[kind.ordinal]

    /** Null for a gas of another mod. */
    fun kindOf(gas: GasType): GasKind? {
        for (kind in GasKind.entries) if (TYPES[kind.ordinal] == gas) return kind
        return null
    }

    @Suppress("LongParameterList") // One value for each Kelvin gas property.
    private fun gasType(kind: GasKind, name: String, viscosity: Double, heat: Double, conductivity: Double, sutherland: Double, gamma: Double) =
        GasType(
            name, EnderkinesisMod.id(kind.name.lowercase()), kind.kelvinDensity(), viscosity, heat, conductivity,
            sutherlandConstant = sutherland, adiabaticIndex = gamma,
        )
}

/** Kelvin duct particles of our gases are our own gas-cloud particles (user decision). */
private class GasFlowPicker(private val kind: GasKind) : KelvinParticlePicker() {
    override fun chooseParticleOptions(level: Level, ductNodePos: DuctNodePos): ParticleOptions = EKParticles.gasFlow(kind)
}
