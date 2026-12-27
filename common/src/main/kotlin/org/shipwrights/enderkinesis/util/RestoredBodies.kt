package org.shipwrights.enderkinesis.util

import it.unimi.dsi.fastutil.longs.LongArrayList
import net.minecraft.server.level.ServerLevel
import org.valkyrienskies.core.api.VsBeta
import org.valkyrienskies.core.api.bodies.LoadedServerVsBody
import org.valkyrienskies.core.api.util.GameTickOnly
import org.valkyrienskies.mod.api.vsApi
import org.valkyrienskies.mod.common.dimensionId
import org.valkyrienskies.mod.common.shipObjectWorld

/**
 * The bodies that VS2 loads from the save with attachment [mark]. A body from createBody is not one of them: it gets
 * its attachments after the load event. VS2 loads all saved bodies of a level in one tick, so each batch is whole.
 */
@OptIn(GameTickOnly::class, VsBeta::class)
class RestoredBodies(private val mark: Class<out Any>) {
    // Server thread only. By VS dimension id.
    private val arrived = HashMap<String, LongArrayList>()

    /** Call one time from mod init: the VS2 event is global, not for one world. */
    fun init() {
        vsApi.bodyLoadEvent.on { event, _ ->
            val body = event.body
            if (body.getAttachment(mark) != null) arrived.getOrPut(body.dimension) { LongArrayList() }.add(body.id)
        }
    }

    /** The bodies that came since the last call. Take them in a tick: VS2 is still in its load loop at the event. */
    fun take(level: ServerLevel): List<LoadedServerVsBody> {
        if (arrived.isEmpty()) return emptyList()
        val ids = arrived.remove(level.dimensionId) ?: return emptyList()
        val bodies = level.shipObjectWorld.loadedBodies
        return ids.mapNotNull { bodies.getById(it) }
    }

    fun clear() = arrived.clear()
}
