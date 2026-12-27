package org.shipwrights.enderkinesis.entity

import net.minecraft.world.phys.Vec3
import org.joml.Vector3dc

/** How far the [hover] target must go down along [normal] to keep the load, [top] over the plate, under [ceiling].
 *  At a ledge the route's ceiling can be the underside of the floor that the body stands on. A drop that ends lower
 *  than a sit over [base] shows that, and gives 0. During a turn ([onFace] false) [base] is on another face. */
internal fun ceilingDrop(
    hover: Vector3dc,
    ceiling: Vector3dc,
    normal: Vector3dc,
    top: Double,
    base: Vec3,
    onFace: Boolean,
): Double {
    val over = hover.dot(normal) - ceiling.dot(normal) + top
    if (over <= 0.0) return 0.0
    val ride = hover.dot(normal) - (base.x * normal.x() + base.y * normal.y() + base.z * normal.z()) - over
    return if (onFace && ride < ConstriliarEntity.SIT_LIFT) 0.0 else over
}
