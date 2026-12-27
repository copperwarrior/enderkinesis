package org.shipwrights.enderkinesis.body

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.Level
import org.joml.Quaterniond
import org.joml.Vector3d
import org.shipwrights.enderkinesis.client.GreatChainClient
import org.shipwrights.enderkinesis.client.GreatChainNativeClient
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.common.shipObjectWorld

/** No link: link body ids are positive and native keys are negative. */
const val NO_GREAT_CHAIN_LINK = 0L

/**
 * A ray against the Great Chain links of one side, at the poses that side draws (client) or collides with (server).
 * Use [forSide]: each side has its own scratch, so the client and the integrated server threads never share one.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
class GreatChainRay private constructor() {
    /** The link of the last hit of [cast]: a link body id or a [nativeLinkKey]; [NO_GREAT_CHAIN_LINK] on a miss. */
    var key = NO_GREAT_CHAIN_LINK
        private set

    private val eye = Vector3d()
    private val look = Vector3d()
    private val origin = Vector3d()
    private val dir = Vector3d()
    private val q = Quaterniond()

    /** Distance along the unit ray to the nearest link before [maxT], or [maxT] when none is hit. */
    @Suppress("LongParameterList") // A ray is six numbers; a Vec3 for each would allocate in the pick.
    fun cast(level: Level, ex: Double, ey: Double, ez: Double, lx: Double, ly: Double, lz: Double, maxT: Double): Double {
        key = NO_GREAT_CHAIN_LINK
        eye.set(ex, ey, ez)
        look.set(lx, ly, lz)
        var best = maxT
        if (level is ServerLevel) {
            best = castServerBodies(level, best)
            for (c in level.greatChainNative.chains.values) best = castPoses(c.chainId.value, c.poses, best)
        } else if (level.isClientSide) {
            best = castClientBodies(level, best)
            val entries = GreatChainNativeClient.entries
            for (k in entries.indices) {
                val e = entries[k]
                if (e.drawn) best = castPoses(e.chainId.value, e.poses, best)
            }
        }
        return best
    }

    private fun castClientBodies(level: Level, maxT: Double): Double {
        if (GreatChainClient.ids.isEmpty()) return maxT
        var best = maxT
        for (id in GreatChainClient.near(level)) {
            val toModel = GreatChainClient.renderToModel(level, id) ?: continue
            // The body-frame ray keeps the world ray's parameter, so t stays a world distance.
            toModel.transformPosition(origin.set(eye))
            toModel.transformDirection(dir.set(look))
            best = take(id, best)
        }
        return best
    }

    private fun castServerBodies(level: ServerLevel, maxT: Double): Double {
        if (GreatChains.hasNone()) return maxT
        val bodies = level.shipObjectWorld.allBodies
        var best = maxT
        for (id in GreatChains.near(level)) {
            val k = bodies.getById(id)?.kinematics ?: continue
            val p = k.position
            q.set(k.rotation).conjugate()
            q.transform(origin.set(eye).sub(p))
            q.transform(dir.set(look))
            best = take(id, best)
        }
        return best
    }

    private fun castPoses(chainId: Long, poses: NativeLinkPoses, maxT: Double): Double {
        var best = maxT
        val n = minOf(poses.count, NATIVE_MAX_LINKS)
        for (i in 0 until n) {
            poses.rotation(i, q).conjugate()
            q.transform(origin.set(eye).sub(poses.centreX(i), poses.centreY(i), poses.centreZ(i)))
            q.transform(dir.set(look))
            val t = rayEnterBoxes(GREAT_CHAIN_LINK.boxes, origin.x, origin.y, origin.z, dir.x, dir.y, dir.z)
            if (t >= 0.0 && t < best) {
                best = t
                key = nativeLinkKey(chainId, i)
            }
        }
        return best
    }

    /** Tests the body-frame ray in [origin] and [dir] against link body [id]. */
    private fun take(id: Long, best: Double): Double {
        val t = rayEnterBoxes(GREAT_CHAIN_LINK.boxes, origin.x, origin.y, origin.z, dir.x, dir.y, dir.z)
        if (t < 0.0 || t >= best) return best
        key = id
        return t
    }

    companion object {
        // Client thread and server thread each own one.
        private val CLIENT = GreatChainRay()
        private val SERVER = GreatChainRay()

        fun forSide(level: Level): GreatChainRay = if (level.isClientSide) CLIENT else SERVER
    }
}
