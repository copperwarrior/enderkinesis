package org.shipwrights.enderkinesis.util

import net.minecraft.world.entity.Entity
import net.minecraft.world.level.ClipContext
import net.minecraft.world.level.Level
import net.minecraft.world.phys.BlockHitResult
import org.shipwrights.enderkinesis.broomstick.BroomstickSeat
import org.valkyrienskies.core.api.ships.Ship
import org.valkyrienskies.mod.common.getShipManagingPos
import org.valkyrienskies.mod.common.getShipMountedTo
import org.valkyrienskies.mod.common.world.clipIncludeShips

private const val MAX_VEHICLE_CHAIN = 8

/** The ship that carries this entity's seat, or null. A rider is not dragged, so the dragging data does not show it. */
internal fun Entity.riddenShip(): Ship? {
    var rider = this
    repeat(MAX_VEHICLE_CHAIN) {
        val ship = rider.riddenBroomstick() ?: getShipMountedTo(rider)
        if (ship != null) return ship
        rider = rider.vehicle ?: return null
    }
    return null
}

/** A broomstick seat is at its world position, so VS2 does not find its ship. */
private fun Entity.riddenBroomstick(): Ship? =
    (vehicle as? BroomstickSeat)?.let { level().getShipManagingPos(it.anchorBlock) }

/** As [Level.clip], but through the broomstick that [rider] rides. A rider of a larger ship can aim at that ship. */
internal fun Level.clipPastRiddenBroomstick(context: ClipContext, rider: Entity): BlockHitResult =
    clipIncludeShips(context, skipShip = rider.riddenBroomstick()?.id)
