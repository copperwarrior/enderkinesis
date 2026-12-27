package org.shipwrights.enderkinesis.compat.kelvin

import org.shipwrights.enderkinesis.spell.GasKind

// No Kelvin type here: the unit tests and the Kelvin-free code use these.

/** Kelvin air density in kg/m³ (Kelvin GasTypeRegistry.init). */
const val KELVIN_AIR_DENSITY = 1.293

/** Kelvin's molar volume in m³/mol: GasType.molesToMass is moles × density × 0.0224. */
const val KELVIN_MOLAR_VOLUME = 0.0224

const val ONE_ATMOSPHERE_PA = 101_325.0

/** Our field has no temperature, so all gas goes into Kelvin at this temperature (user decision). */
const val FIELD_TEMPERATURE_K = 273.15

const val GAS_CONSTANT = 8.314

/** Kelvin density of [this] kind, from the one field value that sets its buoyancy. */
fun GasKind.kelvinDensity(): Double = airDensityRatio.toDouble() * KELVIN_AIR_DENSITY

/**
 * One cell amount is one cubic metre of gas at 273.15 K and 1 atm. A ship cell of scale [scale] holds scale³ m³, and
 * Kelvin nodes are not scaled, so the mass carries the cube of the scale.
 */
fun GasKind.amountToKg(amount: Double, scale: Double): Double {
    require(scale > 0.0 && scale.isFinite()) { "scale $scale" }
    return amount * scale * scale * scale * kelvinDensity()
}

fun GasKind.kgToAmount(kg: Double, scale: Double): Double {
    require(scale > 0.0 && scale.isFinite()) { "scale $scale" }
    return kg / (kelvinDensity() * scale * scale * scale)
}

/** Moles of [amount] cell units at [scale]; the same for each kind, as Kelvin's molar mass is density × 22.4. */
fun amountToMoles(amount: Double, scale: Double): Double = amount * scale * scale * scale / KELVIN_MOLAR_VOLUME

fun idealPressure(moles: Double, volume: Double, temperature: Double): Double {
    require(volume > 0.0) { "volume $volume" }
    return moles * GAS_CONSTANT * temperature / volume
}

/** Cell amount at [scale] that a node of [volume] m³ at [pressure] Pa can still take before it reaches [limit] Pa at 273.15 K. */
fun roomAmount(pressure: Double, limit: Double, volume: Double, scale: Double): Double {
    if (pressure >= limit) return 0.0
    val moles = (limit - pressure) * volume / (GAS_CONSTANT * FIELD_TEMPERATURE_K)
    return moles * KELVIN_MOLAR_VOLUME / (scale * scale * scale)
}
