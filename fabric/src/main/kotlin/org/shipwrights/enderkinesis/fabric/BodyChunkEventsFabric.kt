package org.shipwrights.enderkinesis.fabric

import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents
import org.shipwrights.enderkinesis.body.onBodyChunkLoaded
import org.shipwrights.enderkinesis.body.onBodyChunkUnloaded

fun registerBodyChunkEventsFabric() {
    ServerChunkEvents.CHUNK_LOAD.register { level, chunk -> level.onBodyChunkLoaded(chunk.pos) }
    ServerChunkEvents.CHUNK_UNLOAD.register { level, chunk -> level.onBodyChunkUnloaded(chunk.pos) }
}
