package org.shipwrights.enderkinesis.util

import dev.architectury.event.events.common.TickEvent
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ServerLevel
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.core.internal.world.VsiServerShipWorld
import org.valkyrienskies.mod.common.ValkyrienSkiesMod
import org.valkyrienskies.mod.common.shipObjectWorld

internal enum class RetireStep { DONE, WAIT, REQUEST }

/** [liveIn] is the dimension whose physics holds the joint now, [requestedIn] the one that already has our removal. */
internal fun retireStep(stored: Boolean, liveIn: String?, requestedIn: String?): RetireStep = when {
    !stored -> RetireStep.DONE
    liveIn == null || liveIn == requestedIn -> RetireStep.WAIT
    else -> RetireStep.REQUEST
}

/**
 * Removes joint [id], in any dimension; a negative id does nothing. VS takes a joint between two jumping bodies out of
 * physics until both are loaded in the destination, and a plain `removeJoint` in that time is lost. Server thread only.
 */
@OptIn(GameTickOnly::class)
fun ServerLevel.retireJoint(id: Int) = RetiredJoints.retire(shipObjectWorld, id)

@OptIn(GameTickOnly::class)
object RetiredJoints {
    // Server thread only: each joint to remove, with the dimension that has the request now.
    private val requested = HashMap<Int, String?>()

    fun init() = onServerPostTick(TickEvent.Server(::tick))

    fun clearSession() = requested.clear()

    internal fun retire(world: VsiServerShipWorld, id: Int) {
        if (id < 0 || requested.containsKey(id)) return
        requested[id] = null
        if (advance(world, id)) requested.remove(id)
    }

    private fun tick(server: MinecraftServer) {
        if (requested.isEmpty()) return
        val world = server.shipObjectWorld
        requested.keys.removeIf { advance(world, it) }
    }

    /** True when VS no longer has the joint. */
    private fun advance(world: VsiServerShipWorld, id: Int): Boolean {
        val joint = world.persistedJointStore.getJoint(id)
        val dimension = (joint?.shipId0 ?: joint?.shipId1)?.let { world.allBodies.getById(it)?.dimension }
        val liveIn = dimension?.takeIf { ValkyrienSkiesMod.getOrCreateGTPA(it).getJointById(id) != null }
        val step = retireStep(joint != null, liveIn, requested[id])
        if (step == RetireStep.REQUEST) ValkyrienSkiesMod.getOrCreateGTPA(checkNotNull(liveIn)).removeJoint(id)
        requested[id] = liveIn
        return step == RetireStep.DONE
    }
}
