package org.shipwrights.enderkinesis.item

import org.joml.Quaterniond
import org.joml.Vector3d
import org.valkyrienskies.core.impl.game.ships.ShipInertiaDataImpl
import kotlin.math.abs

private const val MASS_EPSILON = 1.0e-6

/**
 * The mass to add to a ship of [mass], which includes [applied] extra mass, so that the total is block mass * [multiplier].
 * Null when the masses make no sense.
 */
internal fun extraMassChange(mass: Double, applied: Double, multiplier: Double): Double? {
    val blockMass = mass - applied
    if (!blockMass.isFinite()) return null
    // VS2 deletes an empty ship only when its mass is zero too.
    if (blockMass <= abs(applied) * MASS_EPSILON) return if (applied > 0.0) -applied else null
    val change = blockMass * (multiplier - 1.0) - applied
    return if (abs(change) <= blockMass * MASS_EPSILON) 0.0 else change
}

/**
 * VS2 has no public way to add mass at a point. `onSetBlock` also records the value as the mass of the block in that cell,
 * and VS2 takes away the recorded mass when the block breaks or moves; the transformed variant records nothing.
 */
internal fun ShipInertiaDataImpl.addMassAtCenter(added: Double) {
    val origin = Vector3d(centerOfMass).sub(0.5, 0.5, 0.5)
    onSetBlockTransformed(0, 0, 0, 0.0, added, origin, Quaterniond(), 1.0, Vector3d())
}
