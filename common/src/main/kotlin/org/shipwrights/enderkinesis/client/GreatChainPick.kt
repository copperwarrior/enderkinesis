package org.shipwrights.enderkinesis.client

import net.minecraft.client.Minecraft
import net.minecraft.world.phys.HitResult
import net.minecraft.world.phys.Vec3
import org.joml.Vector3d
import org.shipwrights.enderkinesis.body.GreatChainRay
import org.shipwrights.enderkinesis.body.NO_GREAT_CHAIN_LINK
import org.valkyrienskies.mod.common.toWorldCoordinates

/**
 * The crosshair is on Great Chain link [key] (a link body id or a native link key). MISS keeps vanilla from using
 * the block or entity behind the link; the attack hook mines the link instead.
 */
class GreatChainHitResult(val key: Long, location: Vec3) : HitResult(location) {
    override fun getType(): Type = Type.MISS
}

/** Puts the nearest Great Chain link in front of the vanilla hit into Minecraft.hitResult. Client thread only. */
object GreatChainPick {
    /** A hit that moved less than this keeps its old object, so a still aim allocates nothing. */
    private const val REUSE_DISTANCE_SQR = 1.0e-4

    private val world = Vector3d()
    private var last: GreatChainHitResult? = null

    @JvmStatic
    fun afterVanillaPick(partialTicks: Float) {
        val mc = Minecraft.getInstance()
        val entity = mc.cameraEntity ?: return
        val level = mc.level ?: return
        val gameMode = mc.gameMode ?: return
        if (GreatChainClient.ids.isEmpty() && !GreatChainNativeClient.hasAny()) return
        // VS2 hooks both, so a rider on a ship looks from its drawn eye.
        val eye = entity.getEyePosition(partialTicks)
        val look = entity.getViewVector(partialTicks)
        var limit = gameMode.pickRange.toDouble()
        val vanilla = mc.hitResult
        if (vanilla != null && vanilla.type != HitResult.Type.MISS) {
            val at = vanilla.location
            // A ship block hit can carry a shipyard location.
            level.toWorldCoordinates(at.x, at.y, at.z, world)
            limit = minOf(limit, world.distance(eye.x, eye.y, eye.z))
        }
        val ray = GreatChainRay.forSide(level)
        val t = ray.cast(level, eye.x, eye.y, eye.z, look.x, look.y, look.z, limit)
        if (ray.key == NO_GREAT_CHAIN_LINK) return
        mc.hitResult = hitFor(ray.key, eye.x + look.x * t, eye.y + look.y * t, eye.z + look.z * t)
        mc.crosshairPickEntity = null
    }

    private fun hitFor(key: Long, x: Double, y: Double, z: Double): GreatChainHitResult {
        val old = last
        if (old != null && old.key == key && old.location.distanceToSqr(x, y, z) < REUSE_DISTANCE_SQR) return old
        return GreatChainHitResult(key, Vec3(x, y, z)).also { last = it }
    }

    /** The link under the crosshair, or [NO_GREAT_CHAIN_LINK]. */
    fun targetKey(): Long = (Minecraft.getInstance().hitResult as? GreatChainHitResult)?.key ?: NO_GREAT_CHAIN_LINK
}
