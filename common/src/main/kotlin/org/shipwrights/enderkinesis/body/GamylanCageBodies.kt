package org.shipwrights.enderkinesis.body

import com.mojang.logging.LogUtils
import net.minecraft.server.level.ServerLevel
import org.joml.Matrix3d
import org.joml.Quaterniond
import org.joml.Quaterniondc
import org.joml.Vector3d
import org.joml.Vector3dc
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.VsBodyCreateData
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.api.world.ServerShipWorld
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld
import org.valkyrienskies.mod.common.vsCore

private val LOG = LogUtils.getLogger()

private const val CAGE_BODY_MASS: Double = 1000.0

/** Solid-box inertia of [CAGE_BODY_MASS] over the full extents of the crystal: width 2·rx, height 2·(midH + tipLen). */
private fun boxInertia(dims: Vector3dc): Matrix3d {
    val w = 2.0 * dims.x()
    val h = 2.0 * (dims.y() + dims.z())
    val k = CAGE_BODY_MASS / 12.0
    return Matrix3d().identity().scale(k * (h * h + w * w), k * (w * w + w * w), k * (w * w + h * h))
}

/**
 * The VS body of a cage. The compound hull matches the rendered crystal, or the soder bottle for [isTribulla].
 * Shared by capture (dynamic) and by the wake from storage (static until the unit is ready).
 */
@OptIn(GameTickOnly::class, VsBeta::class)
internal fun ServerLevel.createCageBody(
    shapeDims: Vector3d,
    entityCullSize: Vector3d,
    isTribulla: Boolean,
    position: Vector3dc,
    rotation: Quaterniondc,
    velocity: Vector3dc,
    angularVelocity: Vector3dc,
    scale: Vector3dc,
    isStatic: Boolean,
): Long? = try {
    val shipWorld = shipObjectWorld as? ServerShipWorld
    shipWorld?.createBody(
        VsBodyCreateData(
            dimensionId = dimensionId,
            inertiaData = vsCore.newShipInertiaData(Vector3d(), CAGE_BODY_MASS, boxInertia(shapeDims)),
            kinematics = vsCore.newBodyKinematics(
                Vector3d(velocity), Vector3d(angularVelocity), Vector3d(position),
                Quaterniond(rotation), Vector3d(scale), Vector3d(),
            ),
            collisionShape = if (isTribulla)
                SoderShape.newCompoundShape(entityCullSize)
            else
                GamylanCageShape.newCompoundShape(shapeDims),
            isStatic = isStatic,
            collisionMask = -1,
            staticFrictionCoefficient = 0.3,
            dynamicFrictionCoefficient = 0.3,
            restitutionCoefficient = 0.1,
        )
    )?.id
} catch (t: Throwable) {
    LOG.warn("[ga'mylan] VS body creation failed at {}", position, t)
    null
}
